package main

import (
	"strconv"
	"strings"
)

const renewalNoticeConfigPrefix = "# WDTT_RENEWAL="

// renewalNoticeFromConfig достаёт из ответа GETCONF строку «дата,дни».
// "0,0" означает, что уведомление для клиента выключено.
func renewalNoticeFromConfig(config string) (string, bool) {
	for _, line := range strings.Split(config, "\n") {
		value, ok := strings.CutPrefix(strings.TrimSpace(line), renewalNoticeConfigPrefix)
		if !ok {
			continue
		}
		parts := strings.Split(strings.TrimSpace(value), ",")
		if len(parts) != 2 {
			return "", false
		}
		at, errAt := strconv.ParseInt(parts[0], 10, 64)
		days, errDays := strconv.Atoi(parts[1])
		if errAt != nil || errDays != nil || at < 0 || days < 0 || days > 60 {
			return "", false
		}
		return strconv.FormatInt(at, 10) + "|" + strconv.Itoa(days), true
	}
	return "", false
}
