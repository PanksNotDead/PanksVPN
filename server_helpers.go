package main

// Общие функции проверки ввода и учёта трафика. Раньше жили в bot.go вместе с
// Telegram-ботом; бот удалён, а эти функции используют admin.go и server.go.

import (
	"errors"
	"fmt"
	"net"
	"strconv"
	"strings"
	"time"
)

func defaultPortsSpec() string {
	return getServerDefaultPorts()
}

func parsePortsSpec(value string) (string, error) {
	parts := strings.Split(value, ",")
	if len(parts) != 3 {
		return "", errors.New("укажите 3 порта через запятую")
	}
	cleaned := make([]string, 3)
	for i, part := range parts {
		portText := strings.TrimSpace(part)
		port, err := strconv.Atoi(portText)
		if err != nil || port < 1 || port > 65535 {
			return "", fmt.Errorf("порт #%d должен быть числом 1..65535", i+1)
		}
		cleaned[i] = strconv.Itoa(port)
	}
	return strings.Join(cleaned, ","), nil
}

func normalizeDNSInput(input string) (string, error) {
	parts := strings.Split(input, ",")
	cleaned := make([]string, 0, len(parts))
	for _, part := range parts {
		value := strings.TrimSpace(part)
		if value == "" {
			continue
		}
		if len(value) > 64 {
			return "", fmt.Errorf("DNS %q слишком длинный", value)
		}
		for _, r := range value {
			if !(r == '.' || r == ':' || r == '-' || r == '_' || r >= '0' && r <= '9' || r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z') {
				return "", fmt.Errorf("DNS %q содержит недопустимые символы", value)
			}
		}
		cleaned = append(cleaned, value)
	}
	if len(cleaned) == 0 {
		return "", errors.New("DNS не должен быть пустым")
	}
	if len(cleaned) > 4 {
		return "", errors.New("укажите не больше 4 DNS через запятую")
	}
	return strings.Join(cleaned, ","), nil
}

func isValidPublicHost(value string) bool {
	if value == "" || len(value) > 253 || strings.ContainsAny(value, "/\\:@") {
		return false
	}
	if ip := net.ParseIP(value); ip != nil {
		return true
	}
	if strings.HasPrefix(value, ".") || strings.HasSuffix(value, ".") || strings.Contains(value, "..") {
		return false
	}
	labels := strings.Split(value, ".")
	if len(labels) < 2 {
		return false
	}
	for _, label := range labels {
		if label == "" || len(label) > 63 || strings.HasPrefix(label, "-") || strings.HasSuffix(label, "-") {
			return false
		}
		for _, r := range label {
			if !(r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '-') {
				return false
			}
		}
	}
	return true
}

func normalizePublicAddressInput(input string) (string, error) {
	value := strings.TrimSpace(input)
	if value == "" || value == "-" || strings.EqualFold(value, "auto") {
		return "", nil
	}
	if !isValidPublicHost(value) {
		return "", errors.New("укажите домен или IPv4 без `http://` и без порта либо выберите автоматическое определение")
	}
	return value, nil
}

func normalizeVKHashesInput(input string) (string, error) {
	raw := strings.FieldsFunc(input, func(r rune) bool {
		return r == ',' || r == '\n' || r == '\r' || r == '\t' || r == ' '
	})
	hashes := make([]string, 0, len(raw))
	for _, item := range raw {
		hash := stripVkUrl(item)
		if hash == "" {
			continue
		}
		if strings.Contains(hash, "/") || strings.Contains(hash, "\\") {
			return "", fmt.Errorf("не удалось выделить хеш из %q", item)
		}
		hashes = append(hashes, hash)
	}
	if len(hashes) == 0 {
		return "", errors.New("хеш не должен быть пустым")
	}
	return strings.Join(hashes, ","), nil
}

func normalizePasswordLabel(input string) string {
	label := strings.Join(strings.Fields(strings.TrimSpace(input)), " ")
	label = strings.Map(func(r rune) rune {
		switch r {
		case '`', '*', '_', '[', ']', '(', ')', '~', '>', '#', '+', '=', '|', '{', '}', '!':
			return -1
		default:
			return r
		}
	}, label)
	runes := []rune(label)
	if len(runes) > 40 {
		label = string(runes[:40])
	}
	return label
}

type trafficTotals struct {
	Down int64
	Up   int64
}

func trafficSince(buckets []TrafficBucket, days int) trafficTotals {
	if days <= 0 {
		total := trafficTotals{}
		for _, bucket := range buckets {
			total.Down += bucket.DownBytes
			total.Up += bucket.UpBytes
		}
		return total
	}
	cutoff := time.Now().AddDate(0, 0, -(days - 1)).Format("2006-01-02")
	total := trafficTotals{}
	for _, bucket := range buckets {
		if bucket.Date >= cutoff {
			total.Down += bucket.DownBytes
			total.Up += bucket.UpBytes
		}
	}
	return total
}

func maskPassword(pass string) string {
	if len(pass) <= 3 {
		return pass
	}
	return pass[:3] + "****"
}
