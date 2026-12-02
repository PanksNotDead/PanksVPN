package main

// VK-авторизация на стороне Go-клиента.
//
// Android передаёт пользовательский VK access_token в закрытой стартовой
// строке (START_CONFIG). Клиент добавляет его в device-info каждого GETCONF как
// {"vk_auth":{"token":...,"ticket":...}}. После первой успешной проверки сервер
// возвращает строку "# WDTT_VK_TICKET=..." — подписанный билет, привязанный к
// VK ID, устройству, доступу и поколению транспорта. Остальные воркеры этого
// запуска предъявляют билет, а сервер проверяет его без обращения к VK API.

import (
	"encoding/json"
	"strings"
	"sync"
)

const (
	vkTicketConfigPrefix = "# WDTT_VK_TICKET="
	vkAuthMaxTokenLength = 1024
	vkAuthMaxTicketLen   = 256
)

var vkAuthState struct {
	mu     sync.RWMutex
	token  string
	ticket string
}

func isVKAuthText(value string) bool {
	if value == "" {
		return false
	}
	for _, r := range value {
		switch {
		case r >= 'a' && r <= 'z', r >= 'A' && r <= 'Z', r >= '0' && r <= '9':
		case strings.ContainsRune("._~+/=-", r):
		default:
			return false
		}
	}
	return true
}

// setVKAuthToken задаёт токен на весь запуск и сбрасывает старый билет.
func setVKAuthToken(token string) {
	token = strings.TrimSpace(token)
	if len(token) > vkAuthMaxTokenLength || !isVKAuthText(token) {
		token = ""
	}
	vkAuthState.mu.Lock()
	vkAuthState.token = token
	vkAuthState.ticket = ""
	vkAuthState.mu.Unlock()
}

func currentVKAuth() (token, ticket string) {
	vkAuthState.mu.RLock()
	defer vkAuthState.mu.RUnlock()
	return vkAuthState.token, vkAuthState.ticket
}

func clearVKTicket() {
	vkAuthState.mu.Lock()
	vkAuthState.ticket = ""
	vkAuthState.mu.Unlock()
}

// withVKAuthDeviceInfo добавляет vk_auth в JSON device-info. Без токена строка
// возвращается без изменений, поэтому серверы без VK-авторизации и старые
// сценарии не замечают разницы.
func withVKAuthDeviceInfo(deviceInfo string) string {
	token, ticket := currentVKAuth()
	if token == "" && ticket == "" {
		return deviceInfo
	}
	fields := map[string]json.RawMessage{}
	trimmed := strings.TrimSpace(deviceInfo)
	if trimmed != "" {
		if err := json.Unmarshal([]byte(trimmed), &fields); err != nil {
			// Неизвестный формат device-info не теряем: сервер его всё равно не
			// разберёт, а VK-данные передадим отдельным корректным объектом.
			fields = map[string]json.RawMessage{}
		}
	}
	auth := map[string]string{}
	if token != "" {
		auth["token"] = token
	}
	if ticket != "" {
		auth["ticket"] = ticket
	}
	encodedAuth, err := json.Marshal(auth)
	if err != nil {
		return deviceInfo
	}
	fields["vk_auth"] = encodedAuth
	encoded, err := json.Marshal(fields)
	if err != nil {
		return deviceInfo
	}
	return string(encoded)
}

// consumeVKTicket запоминает билет из ответа GETCONF и убирает служебную
// строку, чтобы она не попала в WireGuard-конфиг Android.
func consumeVKTicket(conf string) string {
	if !strings.Contains(conf, vkTicketConfigPrefix) {
		return conf
	}
	lines := strings.Split(conf, "\n")
	kept := lines[:0]
	for _, line := range lines {
		value, ok := strings.CutPrefix(strings.TrimSpace(line), vkTicketConfigPrefix)
		if !ok {
			kept = append(kept, line)
			continue
		}
		value = strings.TrimSpace(value)
		if len(value) <= vkAuthMaxTicketLen && isVKAuthText(value) {
			vkAuthState.mu.Lock()
			vkAuthState.ticket = value
			vkAuthState.mu.Unlock()
		}
	}
	return strings.Join(kept, "\n")
}

// vkAuthDenial переводит отказ сервера в сообщение. Android ищет маркеры
// VK_AUTH_REQUIRED / VK_AUTH_INVALID и параметры app_id=, flow=, redirect=,
// чтобы открыть вход через нужное VK-приложение.
// Формат отказа: code[:app_id[:flow[:base64url(redirect_uri)]]].
func vkAuthDenial(reason string) (message string, fatal bool, ok bool) {
	parts := strings.Split(reason, ":")
	code := parts[0]
	params := ""
	if len(parts) > 1 && parts[1] != "" && strings.Trim(parts[1], "0123456789") == "" && len(parts[1]) <= 12 {
		params += " app_id=" + parts[1]
		if len(parts) > 2 && (parts[2] == "vkid" || parts[2] == "legacy") {
			params += " flow=" + parts[2]
			if len(parts) > 3 && len(parts[3]) <= 512 && isBase64URLText(parts[3]) {
				params += " redirect=" + parts[3]
			}
		}
	}
	switch code {
	case "vk_auth_required":
		return "FATAL_AUTH: VK_AUTH_REQUIRED" + params + ": сервер требует вход через VK", true, true
	case "vk_auth_invalid":
		clearVKTicket()
		return "FATAL_AUTH: VK_AUTH_INVALID" + params + ": вход через VK недействителен или истёк, войдите заново", true, true
	case "vk_not_allowed":
		return "FATAL_AUTH: VK_NOT_ALLOWED: этот VK-аккаунт не является владельцем сервера", true, true
	case "vk_session_mismatch":
		clearVKTicket()
		return "FATAL_AUTH: VK_SESSION_MISMATCH: сессия туннеля авторизована другим VK-аккаунтом, переподключитесь", true, true
	case "vk_server_misconfigured":
		return "FATAL_AUTH: VK_SERVER_MISCONFIGURED: VK-авторизация на сервере настроена с ошибкой", true, true
	case "vk_unavailable":
		return "VK_AUTH_UNAVAILABLE: сервер временно не может проверить вход через VK", false, true
	}
	return "", false, false
}

func isBase64URLText(value string) bool {
	if value == "" {
		return false
	}
	for _, r := range value {
		switch {
		case r >= 'a' && r <= 'z', r >= 'A' && r <= 'Z', r >= '0' && r <= '9', r == '-', r == '_':
		default:
			return false
		}
	}
	return true
}
