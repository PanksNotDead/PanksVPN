package main

import (
	"errors"
	"flag"
	"fmt"
	"io"
	"strconv"
	"strings"
	"time"
)

// PanksVPN: уведомления клиентов о продлении подписки.
//
// Админ задаёт для клиента дату продления и включает уведомление, а также
// общее число дней до продления. Клиент получает их в ответе GETCONF строкой-
// комментарием WireGuard-конфига и сам показывает уведомление на телефоне.

const (
	defaultRenewalNotifyDays = 3
	maxRenewalNotifyDays     = 60
	renewalNoticePrefix      = "# WDTT_RENEWAL="
)

func effectiveRenewalNotifyDays(loaded *Database) int {
	if loaded == nil || loaded.RenewalNotifyDays <= 0 {
		return defaultRenewalNotifyDays
	}
	return min(loaded.RenewalNotifyDays, maxRenewalNotifyDays)
}

// renewalNoticeLine возвращает строку для GETCONF: «дата,дни». Дата уходит
// клиенту при каждом подключении, чтобы он видел её в приложении. Дни = 0
// значат, что напоминание выключено; "0,0" — дата не задана.
func renewalNoticeLine(loaded *Database, entry *PasswordEntry) string {
	if entry == nil || entry.RenewalAt <= 0 {
		return renewalNoticePrefix + "0,0\n"
	}
	days := 0
	if entry.RenewalNotify {
		days = effectiveRenewalNotifyDays(loaded)
	}
	return fmt.Sprintf("%s%d,%d\n", renewalNoticePrefix, entry.RenewalAt, days)
}

func parseAdminBool(value string) (bool, error) {
	switch strings.ToLower(strings.TrimSpace(value)) {
	case "1", "true", "yes", "on":
		return true, nil
	case "0", "false", "no", "off", "":
		return false, nil
	}
	return false, fmt.Errorf("некорректное значение: %s", value)
}

func adminSetRenewal(configDir string, loaded *Database, args []string) (adminResponse, error) {
	fs := flag.NewFlagSet("set-renewal", flag.ContinueOnError)
	fs.SetOutput(io.Discard)
	password := fs.String("password", "", "пароль клиента")
	at := fs.String("at", "", "дата продления, unix-время; 0 удаляет дату")
	notify := fs.String("notify", "", "присылать уведомление: true/false")
	if err := fs.Parse(args); err != nil {
		return adminResponse{}, err
	}
	entry, err := requireAdminPassword(loaded, *password)
	if err != nil {
		return adminResponse{}, err
	}
	if strings.TrimSpace(*at) != "" {
		value, err := strconv.ParseInt(strings.TrimSpace(*at), 10, 64)
		if err != nil || value < 0 {
			return adminResponse{}, errors.New("некорректная дата продления")
		}
		if value > 0 && value > time.Now().AddDate(20, 0, 0).Unix() {
			return adminResponse{}, errors.New("дата продления слишком далеко")
		}
		entry.RenewalAt = value
	}
	if strings.TrimSpace(*notify) != "" {
		enabled, err := parseAdminBool(*notify)
		if err != nil {
			return adminResponse{}, err
		}
		entry.RenewalNotify = enabled
	}
	if err := saveAdminDB(configDir, loaded); err != nil {
		return adminResponse{}, err
	}
	return adminResponse{
		OK:       true,
		Message:  "Продление и уведомление сохранены",
		Server:   buildAdminServerInfo(configDir, loaded),
		Password: ptrAdminPasswordInfo(buildAdminPasswordInfo(loaded, *password, entry)),
	}, nil
}

func adminSetRenewalDays(configDir string, loaded *Database, args []string) (adminResponse, error) {
	fs := flag.NewFlagSet("set-renewal-days", flag.ContinueOnError)
	fs.SetOutput(io.Discard)
	days := fs.Int("days", defaultRenewalNotifyDays, "за сколько дней до продления уведомлять")
	if err := fs.Parse(args); err != nil {
		return adminResponse{}, err
	}
	if *days < 1 || *days > maxRenewalNotifyDays {
		return adminResponse{}, fmt.Errorf("число дней должно быть от 1 до %d", maxRenewalNotifyDays)
	}
	loaded.RenewalNotifyDays = *days
	if err := saveAdminDB(configDir, loaded); err != nil {
		return adminResponse{}, err
	}
	return adminResponse{
		OK:        true,
		Message:   fmt.Sprintf("Уведомления приходят за %d дн. до продления", *days),
		Server:    buildAdminServerInfo(configDir, loaded),
		Passwords: buildAdminPasswordList(loaded),
	}, nil
}
