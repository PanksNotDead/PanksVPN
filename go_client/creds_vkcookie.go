package main

// Вход в VK-звонок от аккаунта пользователя (не анонимно).
//
// С конца 2026 года VK отвечает на анонимный вход ошибкой 9005 «Call requires
// auth: anonymous calls are disabled». Рабочий путь — сессия пользователя,
// вошедшего в VK в приложении. Android передаёт cookies этой сессии
// (remixsid + p) в закрытой стартовой строке, и TURN-реквизиты получаются так:
//
//   cookies → login.vk.ru/?act=web_token           → access_token веб-клиента VK
//           → api.vk.ru/method/calls.getSettings   → public_key приложения OK (необязательно)
//           → api.vk.ru/method/messages.getCallToken → токен звонка + адрес OK API
//           → OK auth.anonymLogin (session_data с auth_token) → session_key
//           → OK vchat.joinConversationByLink (session_key, без anonymToken) → turn_server
//
// Цепочка повторяет creds_vkcookie.go из anton48/vk-turn-proxy-ios (GPL-3.0),
// который основан на коммите 550a6cc ildarmaga/pwdtt-client.
//
// Cookies уходят только на login.vk.ru и api.vk.ru — не на OK API, не в журнал
// и не в текст ошибок. Аккаунт виден в звонке как участник.

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	neturl "net/url"
	"strings"
	"sync"
	"time"

	fhttp "github.com/bogdanfinn/fhttp"
	tlsclient "github.com/bogdanfinn/tls-client"
	"github.com/bogdanfinn/tls-client/profiles"
	"github.com/google/uuid"
)

const (
	vkCookieAppID        = "6287487" // веб-клиент VK
	vkCookieAPIVersion   = "5.280"
	vkCookieOKAppVersion = "1.1"
	vkCookieOKAppKey     = "CGMMEJLGDIHBABABA"
	vkCookieMaxHeaderLen = 8192

	// Маркер для Android: показать кнопку «Войти в VK для звонков».
	vkCallLoginRequiredMarker = "VK_CALL_LOGIN_REQUIRED"
)

var (
	vkCookieLoginBase = "https://login.vk.ru"
	vkCookieAPIBase   = "https://api.vk.ru"
	vkCookieWebOrigin = "https://vk.ru"

	// errVKCallCookieRejected: сессия устарела или cookies неполные.
	errVKCallCookieRejected = errors.New("сессия VK для звонков недействительна")

	vkCallCookieState struct {
		mu     sync.RWMutex
		header string
	}
	vkCallLoginNoticeOnce sync.Once
)

// vkCookieTransport выполняет POST формы и разбирает JSON-ответ. cookieHeader
// и bearer передаются только когда они не пустые. Подменяется в тестах.
var vkCookieTransport = vkCookieTLSClientTransport

// setVKCallCookie задаёт cookies сессии VK на весь запуск. Значение
// проверяется: одна строка видимых ASCII-символов вида name=value; ...
func setVKCallCookie(header string) {
	header = sanitizeVKCallCookie(header)
	vkCallCookieState.mu.Lock()
	vkCallCookieState.header = header
	vkCallCookieState.mu.Unlock()
}

func currentVKCallCookie() string {
	vkCallCookieState.mu.RLock()
	defer vkCallCookieState.mu.RUnlock()
	return vkCallCookieState.header
}

func sanitizeVKCallCookie(header string) string {
	header = strings.TrimSpace(header)
	if header == "" || len(header) > vkCookieMaxHeaderLen {
		return ""
	}
	for _, r := range header {
		if r < 0x20 || r > 0x7e {
			return ""
		}
	}
	hasSession := false
	for _, part := range strings.Split(header, ";") {
		name, value, ok := strings.Cut(strings.TrimSpace(part), "=")
		if !ok || name == "" || value == "" {
			return ""
		}
		if name == "remixsid" {
			hasSession = true
		}
	}
	if !hasSession {
		return ""
	}
	return header
}

// isVKCallCookieHost: cookies отправляются только на хосты VK, которым они
// принадлежат.
func isVKCallCookieHost(endpoint string) bool {
	parsed, err := neturl.Parse(endpoint)
	if err != nil {
		return false
	}
	for _, base := range []string{vkCookieLoginBase, vkCookieAPIBase} {
		allowed, err := neturl.Parse(base)
		if err == nil && parsed.Scheme == allowed.Scheme && parsed.Host == allowed.Host {
			return true
		}
	}
	return false
}

func vkCookieTLSClientTransport(
	ctx context.Context,
	endpoint string,
	form neturl.Values,
	cookieHeader string,
	bearer string,
) (map[string]interface{}, error) {
	client, err := tlsclient.NewHttpClient(
		tlsclient.NewNoopLogger(),
		tlsclient.WithTimeoutSeconds(10),
		tlsclient.WithClientProfile(profiles.Chrome_146),
		tlsclient.WithNotFollowRedirects(),
	)
	if err != nil {
		return nil, fmt.Errorf("setup: %w", err)
	}
	request, err := fhttp.NewRequestWithContext(ctx, "POST", endpoint, bytes.NewReader([]byte(form.Encode())))
	if err != nil {
		return nil, err
	}
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	request.Header.Set("User-Agent", vkCallsUserAgent)
	request.Header.Set("Accept", "*/*")
	request.Header.Set("Accept-Language", "ru-RU,ru;q=0.9,en;q=0.8")
	request.Header.Set("Origin", vkCookieWebOrigin)
	request.Header.Set("Referer", vkCookieWebOrigin+"/")
	if cookieHeader != "" {
		request.Header.Set("Cookie", cookieHeader)
	}
	if bearer != "" {
		request.Header.Set("Authorization", "Bearer "+bearer)
	}
	response, err := client.Do(request)
	if err != nil {
		parsed, _ := neturl.Parse(endpoint)
		host := ""
		if parsed != nil {
			host = parsed.Hostname()
		}
		return nil, fmt.Errorf("VK HTTPS %s: %w", host, err)
	}
	defer response.Body.Close()
	body, err := io.ReadAll(io.LimitReader(response.Body, 1<<20))
	if err != nil {
		return nil, err
	}
	var result map[string]interface{}
	if err := json.Unmarshal(body, &result); err != nil {
		return nil, fmt.Errorf("ответ status=%d не JSON", response.StatusCode)
	}
	return result, nil
}

// vkCookieOKEndpoint проверяет адрес OK API из ответа VK.
func vkCookieOKEndpoint(apiBaseURL string) (string, error) {
	apiBaseURL = strings.TrimRight(strings.TrimSpace(apiBaseURL), "/")
	if !strings.HasSuffix(apiBaseURL, "/fb.do") {
		apiBaseURL += "/fb.do"
	}
	parsed, err := neturl.Parse(apiBaseURL)
	if err != nil || parsed.Scheme != "https" || parsed.Host == "" || parsed.User != nil {
		return "", fmt.Errorf("messages.getCallToken: некорректный api_base_url")
	}
	return apiBaseURL, nil
}

func vkCookieSessionData(authToken string) (string, error) {
	encoded, err := json.Marshal(map[string]interface{}{
		"version":        3,
		"device_id":      uuid.NewString(),
		"client_version": vkCookieOKAppVersion,
		"client_type":    "SDK_JS",
		"auth_token":     authToken,
	})
	return string(encoded), err
}

// getVKCredsViaCookie получает TURN-реквизиты от имени вошедшего пользователя.
func getVKCredsViaCookie(
	ctx context.Context,
	link string,
	streamID int,
	cookieHeader string,
) (string, string, []string, time.Duration, error) {
	if cookieHeader == "" {
		return "", "", nil, 0, errVKCallCookieRejected
	}
	link = strings.TrimSpace(link)
	if link == "" {
		return "", "", nil, 0, fmt.Errorf("INVALID_JOIN_LINK")
	}
	vkForm := func(endpoint string, form neturl.Values, bearer string) (map[string]interface{}, error) {
		cookie := ""
		if isVKCallCookieHost(endpoint) {
			cookie = cookieHeader
		}
		return vkCookieTransport(ctx, endpoint, form, cookie, bearer)
	}

	// 1. Веб-токен по cookies сессии.
	webResp, err := vkForm(vkCookieLoginBase+"/?act=web_token", neturl.Values{
		"version": {"1"},
		"app_id":  {vkCookieAppID},
	}, "")
	if err != nil {
		return "", "", nil, 0, fmt.Errorf("web_token: %w", err)
	}
	vkToken, _ := extractVKCallsString(webResp, "data", "access_token")
	if vkToken == "" {
		return "", "", nil, 0, fmt.Errorf("web_token: %w", errVKCallCookieRejected)
	}

	// 2. Ключ приложения OK (если VK его сообщает).
	appKey := vkCookieOKAppKey
	if settings, err := vkForm(vkCookieAPIBase+"/method/calls.getSettings", neturl.Values{
		"v": {vkCookieAPIVersion},
	}, vkToken); err == nil && parseVKCallsAPIError(settings) == nil {
		if key, _ := extractVKCallsString(settings, "response", "settings", "public_key"); key != "" {
			appKey = key
		} else if key, _ := extractVKCallsString(settings, "response", "public_key"); key != "" {
			appKey = key
		}
	}

	// 3. Токен звонка пользователя.
	callResp, err := vkForm(vkCookieAPIBase+"/method/messages.getCallToken", neturl.Values{
		"v":   {vkCookieAPIVersion},
		"env": {"production"},
	}, vkToken)
	if err != nil {
		return "", "", nil, 0, fmt.Errorf("messages.getCallToken: %w", err)
	}
	if err := parseVKCallsAPIError(callResp); err != nil {
		var apiErr map[string]interface{}
		apiErr, _ = callResp["error"].(map[string]interface{})
		if code, _ := apiErr["error_code"].(float64); code == 5 {
			return "", "", nil, 0, fmt.Errorf("messages.getCallToken: %w", errVKCallCookieRejected)
		}
		return "", "", nil, 0, fmt.Errorf("messages.getCallToken: %w", err)
	}
	authToken, err := extractVKCallsString(callResp, "response", "token")
	if err != nil {
		return "", "", nil, 0, fmt.Errorf("messages.getCallToken: нет token")
	}
	apiBaseURL, err := extractVKCallsString(callResp, "response", "api_base_url")
	if err != nil {
		return "", "", nil, 0, fmt.Errorf("messages.getCallToken: нет api_base_url")
	}
	okEndpoint, err := vkCookieOKEndpoint(apiBaseURL)
	if err != nil {
		return "", "", nil, 0, err
	}

	// 4. Сессия OK от имени пользователя.
	sessionData, err := vkCookieSessionData(authToken)
	if err != nil {
		return "", "", nil, 0, err
	}
	loginResp, err := vkForm(okEndpoint, neturl.Values{
		"method":          {"auth.anonymLogin"},
		"application_key": {appKey},
		"format":          {"JSON"},
		"session_data":    {sessionData},
	}, "")
	if err != nil {
		return "", "", nil, 0, fmt.Errorf("auth.anonymLogin: %w", err)
	}
	if err := parseVKCallsOKError(loginResp); err != nil {
		return "", "", nil, 0, fmt.Errorf("auth.anonymLogin: %w", err)
	}
	sessionKey, err := extractVKCallsString(loginResp, "session_key")
	if err != nil {
		return "", "", nil, 0, fmt.Errorf("auth.anonymLogin: нет session_key")
	}

	// 5. Вход в звонок по ссылке — TURN-реквизиты.
	joinResp, err := vkForm(okEndpoint, neturl.Values{
		"method":          {"vchat.joinConversationByLink"},
		"session_key":     {sessionKey},
		"application_key": {appKey},
		"format":          {"JSON"},
		"joinLink":        {link},
		"isVideo":         {"false"},
		"isAudio":         {"false"},
		"protocolVersion": {"5"},
		"capabilities":    {"2F7F"},
	}, "")
	if err != nil {
		return "", "", nil, 0, fmt.Errorf("vchat.joinConversationByLink: %w", err)
	}
	if terminal := classifyTerminalVKJoinError(joinResp); terminal != nil {
		return "", "", nil, 0, terminal
	}
	if err := parseVKCallsOKError(joinResp); err != nil {
		return "", "", nil, 0, fmt.Errorf("vchat.joinConversationByLink: %w", err)
	}
	user, err := extractVKCallsString(joinResp, "turn_server", "username")
	if err != nil {
		return "", "", nil, 0, err
	}
	pass, err := extractVKCallsString(joinResp, "turn_server", "credential")
	if err != nil {
		return "", "", nil, 0, err
	}
	addrs := parseVKCallsTURNAddresses(joinResp)
	if len(addrs) == 0 {
		return "", "", nil, 0, fmt.Errorf("turn_server.urls empty")
	}
	lifetime := parseVKCallsTURNLifetime(joinResp, user, time.Now())
	log.Printf("[STREAM %d] [VK-аккаунт] TURN-реквизиты получены от аккаунта VK, адресов=%d", streamID, len(addrs))
	return user, pass, addrs, lifetime, nil
}

// fetchVkCredsWithAccount: при сохранённом входе в VK звонок открывается от
// аккаунта; иначе остаётся прежняя анонимная цепочка. Если VK запретил
// анонимный вход, в журнал пишется маркер для кнопки входа в Android.
func fetchVkCredsWithAccount(ctx context.Context, link string, streamID int) (fetchedTurnCredentials, error) {
	if cookie := currentVKCallCookie(); cookie != "" {
		user, pass, addrs, lifetime, err := getVKCredsViaCookie(ctx, link, streamID, cookie)
		if err == nil {
			return fetchedTurnCredentials{
				Username:    user,
				Password:    pass,
				ServerAddrs: addrs,
				Lifetime:    lifetime,
				Provider:    "vk-account",
			}, nil
		}
		if errors.Is(err, errVKCallCookieRejected) {
			log.Printf("[STREAM %d] [VK-аккаунт] %s: вход в VK для звонков устарел — войдите в VK заново", streamID, vkCallLoginRequiredMarker)
			return fetchedTurnCredentials{}, fmt.Errorf("%s: вход в VK для звонков устарел", vkCallLoginRequiredMarker)
		}
		if isHashFallbackCredentialError(err) && !strings.Contains(strings.ToUpper(err.Error()), "ANON_BLOCKED") {
			return fetchedTurnCredentials{}, err
		}
		log.Printf("[STREAM %d] [VK-аккаунт] вход в звонок от аккаунта не удался: %v", streamID, err)
		return fetchedTurnCredentials{}, err
	}

	creds, err := fetchVkCreds(ctx, link, streamID)
	if err != nil && strings.Contains(strings.ToUpper(err.Error()), "ANON_BLOCKED") {
		vkCallLoginNoticeOnce.Do(func() {
			log.Printf("[VK] %s: VK запретил анонимный вход в звонки — войдите в VK в приложении, чтобы входить в звонок от аккаунта", vkCallLoginRequiredMarker)
		})
	}
	return creds, err
}
