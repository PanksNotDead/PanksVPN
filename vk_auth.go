package main

// VK-авторизация доступа к туннелю.
//
// Схема «пароль + VK»:
//   - пароль подключения по-прежнему выводит WRAP-ключ и выбирает доступ;
//   - дополнительно клиент передаёт в GETCONF пользовательский VK access_token,
//     полученный через VK ID-приложение администратора;
//   - сервер проверяет, что токен выдан именно этому приложению:
//     flow=vkid   — OAuth 2.1 + PKCE, проверка через id.vk.ru/oauth2/user_info
//                   с client_id приложения (секрет на сервере не нужен);
//     flow=legacy — implicit OAuth 2.0, проверка secure.checkToken с сервисным
//                   ключом приложения;
//   - главный пароль владельца принимается только вместе с VK ID владельца;
//   - после проверки сервер выдаёт подписанный HMAC билет сессии, привязанный к
//     VK ID, устройству, доступу и поколению транспорта. Каждый воркер этой
//     сессии предъявляет билет, а сервер не даёт сменить VK-аккаунт внутри уже
//     авторизованной сессии.

import (
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	vkAuthAPIVersion           = "5.199"
	vkAuthDefaultTicketTTL     = 12 * 60 * 60
	vkAuthMinTicketTTL         = 5 * 60
	vkAuthMaxTicketTTL         = 7 * 24 * 60 * 60
	vkAuthPositiveCacheTTL     = 10 * time.Minute
	vkAuthNegativeCacheTTL     = 30 * time.Second
	vkAuthCacheLimit           = 4096
	vkAuthSessionLimit         = 16384
	vkAuthVerifyTimeout        = 8 * time.Second
	vkAuthMaxTokenLength       = 1024
	vkAuthMaxTicketLength      = 256
	vkAuthTicketVersion        = "v1"
	vkAuthTicketContext        = "wdtt-vk-ticket-v1"
	vkAuthMaxOwnerIDs          = 16
	vkAuthConfigResponsePrefix = "# WDTT_VK_TICKET="
	vkAuthFlowVKID             = "vkid"
	vkAuthFlowLegacy           = "legacy"
	vkAuthMaxRedirectLength    = 256
)

// vkAuthDenials считает отказы VK-авторизации для панели администратора.
var vkAuthDenials int64

// Коды отказа GETCONF. Клиент разбирает их в go_client/protocol.go.
const (
	vkDenyRequired      = "vk_auth_required"
	vkDenyInvalid       = "vk_auth_invalid"
	vkDenyNotAllowed    = "vk_not_allowed"
	vkDenyUnavailable   = "vk_unavailable"
	vkDenyMisconfigured = "vk_server_misconfigured"
	vkDenySession       = "vk_session_mismatch"
)

// VKAuthConfig хранится в базе сервера (поле vk_auth).
type VKAuthConfig struct {
	Enabled          bool    `json:"enabled"`
	AppID            int64   `json:"app_id,omitempty"`
	Flow             string  `json:"flow,omitempty"` // vkid (по умолчанию) или legacy
	RedirectURI      string  `json:"redirect_uri,omitempty"`
	ServiceToken     string  `json:"service_token,omitempty"`
	OwnerVKIDs       []int64 `json:"owner_vk_ids,omitempty"`
	TicketSecret     string  `json:"ticket_secret,omitempty"`
	TicketTTLSeconds int64   `json:"ticket_ttl_seconds,omitempty"`
	UpdatedAt        int64   `json:"updated_at,omitempty"`
}

func (cfg *VKAuthConfig) clone() *VKAuthConfig {
	if cfg == nil {
		return nil
	}
	copyCfg := *cfg
	copyCfg.OwnerVKIDs = append([]int64(nil), cfg.OwnerVKIDs...)
	return &copyCfg
}

func (cfg *VKAuthConfig) active() bool {
	return cfg != nil && cfg.Enabled
}

func (cfg *VKAuthConfig) flow() string {
	if cfg != nil && cfg.Flow == vkAuthFlowLegacy {
		return vkAuthFlowLegacy
	}
	return vkAuthFlowVKID
}

func normalizeVKAuthFlow(value string) (string, error) {
	switch strings.ToLower(strings.TrimSpace(value)) {
	case "", vkAuthFlowVKID, "vk-id", "oauth2.1":
		return vkAuthFlowVKID, nil
	case vkAuthFlowLegacy, "implicit", "oauth2.0":
		return vkAuthFlowLegacy, nil
	}
	return "", fmt.Errorf("неизвестный способ входа VK: %q (vkid или legacy)", value)
}

// normalizeVKRedirectURI принимает https-адрес или собственную схему вида
// vk<app_id>://... Пустое значение означает адрес по умолчанию.
func normalizeVKRedirectURI(value string) (string, error) {
	value = strings.TrimSpace(value)
	if value == "" {
		return "", nil
	}
	parsed, err := url.Parse(value)
	if err != nil || len(value) > vkAuthMaxRedirectLength || parsed.Host == "" ||
		parsed.User != nil || parsed.RawQuery != "" || parsed.Fragment != "" {
		return "", errors.New("адрес возврата VK должен быть вида https://host/path или vk<app_id>://vk.ru/blank.html")
	}
	customScheme := len(parsed.Scheme) > 2 && strings.HasPrefix(parsed.Scheme, "vk") &&
		strings.Trim(parsed.Scheme[2:], "0123456789") == ""
	if parsed.Scheme != "https" && !customScheme {
		return "", errors.New("адрес возврата VK должен использовать https или схему vk<app_id>")
	}
	return value, nil
}

func (cfg *VKAuthConfig) ticketTTL() time.Duration {
	ttl := cfg.TicketTTLSeconds
	if ttl <= 0 {
		ttl = vkAuthDefaultTicketTTL
	}
	if ttl < vkAuthMinTicketTTL {
		ttl = vkAuthMinTicketTTL
	}
	if ttl > vkAuthMaxTicketTTL {
		ttl = vkAuthMaxTicketTTL
	}
	return time.Duration(ttl) * time.Second
}

func (cfg *VKAuthConfig) isOwner(vkUserID int64) bool {
	if cfg == nil || vkUserID <= 0 {
		return false
	}
	for _, owner := range cfg.OwnerVKIDs {
		if owner == vkUserID {
			return true
		}
	}
	return false
}

// fingerprint меняется при смене приложения или сервисного ключа, поэтому
// кеш проверок токенов автоматически перестаёт действовать.
func (cfg *VKAuthConfig) fingerprint() string {
	sum := sha256.Sum256([]byte(strconv.FormatInt(cfg.AppID, 10) + "\x00" + cfg.flow() + "\x00" + cfg.ServiceToken))
	return hex.EncodeToString(sum[:8])
}

func (cfg *VKAuthConfig) validateForEnable() error {
	if cfg.AppID <= 0 {
		return errors.New("укажите ID VK-приложения (app_id)")
	}
	if cfg.flow() == vkAuthFlowLegacy && strings.TrimSpace(cfg.ServiceToken) == "" {
		return errors.New("для способа legacy укажите сервисный ключ доступа VK-приложения")
	}
	if len(cfg.OwnerVKIDs) == 0 {
		return errors.New("укажите VK ID владельца сервера")
	}
	if _, err := cfg.ticketKey(); err != nil {
		return err
	}
	return nil
}

func (cfg *VKAuthConfig) ticketKey() ([]byte, error) {
	key, err := hex.DecodeString(cfg.TicketSecret)
	if err != nil || len(key) < 32 {
		return nil, errors.New("секрет билетов VK-сессий повреждён")
	}
	return key, nil
}

func newVKTicketSecret() (string, error) {
	var buf [32]byte
	if _, err := rand.Read(buf[:]); err != nil {
		return "", err
	}
	return hex.EncodeToString(buf[:]), nil
}

func normalizeVKServiceToken(value string) (string, error) {
	value = strings.TrimSpace(value)
	if value == "" {
		return "", nil
	}
	if len(value) > vkAuthMaxTokenLength || !isVKTokenText(value) {
		return "", errors.New("сервисный ключ VK содержит недопустимые символы")
	}
	return value, nil
}

func parseVKOwnerIDs(value string) ([]int64, error) {
	value = strings.TrimSpace(value)
	if value == "" {
		return nil, nil
	}
	seen := make(map[int64]struct{})
	result := make([]int64, 0, 2)
	for _, part := range strings.FieldsFunc(value, func(r rune) bool {
		return r == ',' || r == ';' || r == ' ' || r == '\n' || r == '\t'
	}) {
		part = strings.TrimSpace(part)
		part = strings.TrimPrefix(part, "id")
		id, err := strconv.ParseInt(part, 10, 64)
		if err != nil || id <= 0 {
			return nil, fmt.Errorf("некорректный VK ID: %q (нужен числовой ID пользователя)", part)
		}
		if _, dup := seen[id]; dup {
			continue
		}
		seen[id] = struct{}{}
		result = append(result, id)
	}
	if len(result) > vkAuthMaxOwnerIDs {
		return nil, fmt.Errorf("можно указать не больше %d VK ID владельца", vkAuthMaxOwnerIDs)
	}
	sort.Slice(result, func(i, j int) bool { return result[i] < result[j] })
	return result, nil
}

func isVKTokenText(value string) bool {
	for _, r := range value {
		switch {
		case r >= 'a' && r <= 'z', r >= 'A' && r <= 'Z', r >= '0' && r <= '9':
		case strings.ContainsRune("._~+/=-", r):
		default:
			return false
		}
	}
	return value != ""
}

// ==================== Полезная нагрузка клиента ====================

type vkAuthPayload struct {
	Token  string `json:"token,omitempty"`
	Ticket string `json:"ticket,omitempty"`
}

func (p vkAuthPayload) empty() bool { return p.Token == "" && p.Ticket == "" }

// parseVKAuthPayload достаёт поле vk_auth из JSON device-info. Старые клиенты
// его не передают, поэтому отсутствие поля не является ошибкой разбора.
func parseVKAuthPayload(rawDeviceInfo string) vkAuthPayload {
	rawDeviceInfo = strings.TrimSpace(rawDeviceInfo)
	if rawDeviceInfo == "" || len(rawDeviceInfo) > 4096 {
		return vkAuthPayload{}
	}
	var envelope struct {
		VKAuth *vkAuthPayload `json:"vk_auth"`
	}
	if err := json.Unmarshal([]byte(rawDeviceInfo), &envelope); err != nil || envelope.VKAuth == nil {
		return vkAuthPayload{}
	}
	payload := *envelope.VKAuth
	payload.Token = strings.TrimSpace(payload.Token)
	payload.Ticket = strings.TrimSpace(payload.Ticket)
	if len(payload.Token) > vkAuthMaxTokenLength || !isVKTokenText(payload.Token) {
		payload.Token = ""
	}
	if len(payload.Ticket) > vkAuthMaxTicketLength || !isVKTokenText(payload.Ticket) {
		payload.Ticket = ""
	}
	return payload
}

// ==================== Билет сессии ====================

type vkTicketBinding struct {
	DeviceID         string
	AccessKeyID      string
	TransportSession string
}

func vkTicketMAC(key []byte, vkUserID, expiresAt int64, binding vkTicketBinding) []byte {
	mac := hmac.New(sha256.New, key)
	_, _ = io.WriteString(mac, strings.Join([]string{
		vkAuthTicketContext,
		strconv.FormatInt(vkUserID, 10),
		strconv.FormatInt(expiresAt, 10),
		binding.DeviceID,
		binding.AccessKeyID,
		binding.TransportSession,
	}, "\x00"))
	return mac.Sum(nil)[:24]
}

func issueVKTicket(cfg *VKAuthConfig, vkUserID int64, binding vkTicketBinding, now time.Time) (string, error) {
	key, err := cfg.ticketKey()
	if err != nil {
		return "", err
	}
	expiresAt := now.Add(cfg.ticketTTL()).Unix()
	sig := base64.RawURLEncoding.EncodeToString(vkTicketMAC(key, vkUserID, expiresAt, binding))
	return fmt.Sprintf("%s.%d.%d.%s", vkAuthTicketVersion, vkUserID, expiresAt, sig), nil
}

var errVKTicketInvalid = errors.New("билет VK-сессии недействителен")

func verifyVKTicket(cfg *VKAuthConfig, ticket string, binding vkTicketBinding, now time.Time) (int64, error) {
	parts := strings.Split(ticket, ".")
	if len(parts) != 4 || parts[0] != vkAuthTicketVersion {
		return 0, errVKTicketInvalid
	}
	vkUserID, err := strconv.ParseInt(parts[1], 10, 64)
	if err != nil || vkUserID <= 0 {
		return 0, errVKTicketInvalid
	}
	expiresAt, err := strconv.ParseInt(parts[2], 10, 64)
	if err != nil || expiresAt <= now.Unix() {
		return 0, errVKTicketInvalid
	}
	sig, err := base64.RawURLEncoding.DecodeString(parts[3])
	if err != nil {
		return 0, errVKTicketInvalid
	}
	key, err := cfg.ticketKey()
	if err != nil {
		return 0, err
	}
	if !hmac.Equal(sig, vkTicketMAC(key, vkUserID, expiresAt, binding)) {
		return 0, errVKTicketInvalid
	}
	return vkUserID, nil
}

// ==================== Проверка токена через VK API ====================

type vkTokenInfo struct {
	UserID int64
	Expire int64
}

type vkAPIError struct {
	Code    int
	Message string
}

func (e *vkAPIError) Error() string {
	return fmt.Sprintf("VK API error %d: %s", e.Code, e.Message)
}

var errVKTokenRejected = errors.New("VK отклонил токен пользователя")

// vkTokenVerifier можно подменить в тестах.
type vkTokenVerifier func(ctx context.Context, cfg *VKAuthConfig, token string) (vkTokenInfo, error)

var (
	vkAPIBaseURL                   = "https://api.vk.ru"
	vkIDBaseURL                    = "https://id.vk.ru"
	vkHTTPClient                   = &http.Client{Timeout: vkAuthVerifyTimeout}
	verifyVKToken  vkTokenVerifier = checkVKToken
	vkAuthNow                      = time.Now
	vkAuthCacheMu  sync.Mutex
	vkAuthCache    = make(map[string]vkAuthCacheEntry)
	vkAuthInflight = make(map[string]*vkAuthCall)
	vkSessionMu    sync.Mutex
	vkSessionOwner = make(map[string]vkSessionEntry)
)

type vkAuthCacheEntry struct {
	userID int64
	err    error
	until  time.Time
}

type vkAuthCall struct {
	done chan struct{}
	info vkTokenInfo
	err  error
}

type vkSessionEntry struct {
	vkUserID int64
	until    time.Time
}

func checkVKToken(ctx context.Context, cfg *VKAuthConfig, token string) (vkTokenInfo, error) {
	if cfg.flow() == vkAuthFlowLegacy {
		return checkVKTokenWithAPI(ctx, cfg, token)
	}
	return checkVKIDToken(ctx, cfg, token)
}

// checkVKIDToken: VK ID отдаёт данные пользователя только для токена,
// выпущенного указанному client_id, поэтому это и есть проверка привязки к
// приложению администратора.
func checkVKIDToken(ctx context.Context, cfg *VKAuthConfig, token string) (vkTokenInfo, error) {
	form := url.Values{}
	form.Set("client_id", strconv.FormatInt(cfg.AppID, 10))
	form.Set("access_token", token)
	request, err := http.NewRequestWithContext(
		ctx,
		http.MethodPost,
		strings.TrimRight(vkIDBaseURL, "/")+"/oauth2/user_info",
		strings.NewReader(form.Encode()),
	)
	if err != nil {
		return vkTokenInfo{}, err
	}
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	response, err := vkHTTPClient.Do(request)
	if err != nil {
		return vkTokenInfo{}, err
	}
	defer response.Body.Close()
	body, err := io.ReadAll(io.LimitReader(response.Body, 64<<10))
	if err != nil {
		return vkTokenInfo{}, err
	}
	if response.StatusCode >= 500 {
		return vkTokenInfo{}, fmt.Errorf("VK ID HTTP %d", response.StatusCode)
	}
	return parseVKIDUserInfoResponse(body)
}

type vkIDError struct {
	Code        string
	Description string
}

func (e *vkIDError) Error() string {
	return fmt.Sprintf("VK ID error %s: %s", e.Code, e.Description)
}

func parseVKIDUserInfoResponse(body []byte) (vkTokenInfo, error) {
	var decoded struct {
		User *struct {
			UserID json.RawMessage `json:"user_id"`
		} `json:"user"`
		Error            string `json:"error"`
		ErrorDescription string `json:"error_description"`
	}
	if err := json.Unmarshal(body, &decoded); err != nil {
		return vkTokenInfo{}, fmt.Errorf("ответ VK ID не разобран: %w", err)
	}
	if decoded.Error != "" {
		return vkTokenInfo{}, &vkIDError{Code: decoded.Error, Description: decoded.ErrorDescription}
	}
	if decoded.User == nil {
		return vkTokenInfo{}, errVKTokenRejected
	}
	raw := strings.Trim(strings.TrimSpace(string(decoded.User.UserID)), `"`)
	userID, err := strconv.ParseInt(raw, 10, 64)
	if err != nil || userID <= 0 {
		return vkTokenInfo{}, errVKTokenRejected
	}
	return vkTokenInfo{UserID: userID}, nil
}

func checkVKTokenWithAPI(ctx context.Context, cfg *VKAuthConfig, token string) (vkTokenInfo, error) {
	form := url.Values{}
	form.Set("token", token)
	form.Set("access_token", cfg.ServiceToken)
	form.Set("v", vkAuthAPIVersion)
	request, err := http.NewRequestWithContext(
		ctx,
		http.MethodPost,
		strings.TrimRight(vkAPIBaseURL, "/")+"/method/secure.checkToken",
		strings.NewReader(form.Encode()),
	)
	if err != nil {
		return vkTokenInfo{}, err
	}
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	response, err := vkHTTPClient.Do(request)
	if err != nil {
		return vkTokenInfo{}, err
	}
	defer response.Body.Close()
	body, err := io.ReadAll(io.LimitReader(response.Body, 64<<10))
	if err != nil {
		return vkTokenInfo{}, err
	}
	if response.StatusCode != http.StatusOK {
		return vkTokenInfo{}, fmt.Errorf("VK API HTTP %d", response.StatusCode)
	}
	return parseVKCheckTokenResponse(body)
}

func parseVKCheckTokenResponse(body []byte) (vkTokenInfo, error) {
	var decoded struct {
		Response *struct {
			Success int   `json:"success"`
			UserID  int64 `json:"user_id"`
			Date    int64 `json:"date"`
			Expire  int64 `json:"expire"`
		} `json:"response"`
		Error *struct {
			Code    int    `json:"error_code"`
			Message string `json:"error_msg"`
		} `json:"error"`
	}
	if err := json.Unmarshal(body, &decoded); err != nil {
		return vkTokenInfo{}, fmt.Errorf("ответ VK API не разобран: %w", err)
	}
	if decoded.Error != nil {
		return vkTokenInfo{}, &vkAPIError{Code: decoded.Error.Code, Message: decoded.Error.Message}
	}
	if decoded.Response == nil || decoded.Response.Success != 1 || decoded.Response.UserID <= 0 {
		return vkTokenInfo{}, errVKTokenRejected
	}
	return vkTokenInfo{UserID: decoded.Response.UserID, Expire: decoded.Response.Expire}, nil
}

// classifyVKVerifyError переводит ошибку проверки в код отказа GETCONF.
func classifyVKVerifyError(err error) string {
	var apiErr *vkAPIError
	var idErr *vkIDError
	switch {
	case errors.Is(err, errVKTokenRejected):
		return vkDenyInvalid
	case errors.As(err, &idErr):
		switch idErr.Code {
		case "invalid_client", "unauthorized_client":
			return vkDenyMisconfigured
		case "server_error", "temporarily_unavailable", "slow_down":
			return vkDenyUnavailable
		default:
			return vkDenyInvalid
		}
	case errors.As(err, &apiErr):
		switch apiErr.Code {
		case 5, 27, 28:
			// Сервисный ключ приложения неверен или отозван.
			return vkDenyMisconfigured
		case 1, 6, 9, 10, 29:
			// Временные ограничения или внутренняя ошибка VK.
			return vkDenyUnavailable
		default:
			return vkDenyInvalid
		}
	default:
		return vkDenyUnavailable
	}
}

func vkTokenCacheKey(cfg *VKAuthConfig, token string) string {
	sum := sha256.Sum256([]byte(cfg.fingerprint() + "\x00" + token))
	return hex.EncodeToString(sum[:])
}

// verifyVKTokenCached проверяет токен с кешем и объединением одновременных
// запросов: все воркеры одного запуска присылают один и тот же токен.
func verifyVKTokenCached(ctx context.Context, cfg *VKAuthConfig, token string) (int64, error) {
	key := vkTokenCacheKey(cfg, token)
	now := vkAuthNow()

	vkAuthCacheMu.Lock()
	if cached, ok := vkAuthCache[key]; ok && now.Before(cached.until) {
		vkAuthCacheMu.Unlock()
		return cached.userID, cached.err
	}
	if call, ok := vkAuthInflight[key]; ok {
		vkAuthCacheMu.Unlock()
		select {
		case <-call.done:
			return call.info.UserID, call.err
		case <-ctx.Done():
			return 0, ctx.Err()
		}
	}
	call := &vkAuthCall{done: make(chan struct{})}
	vkAuthInflight[key] = call
	vkAuthCacheMu.Unlock()

	verifyCtx, cancel := context.WithTimeout(context.Background(), vkAuthVerifyTimeout)
	info, err := verifyVKToken(verifyCtx, cfg, token)
	cancel()

	call.info, call.err = info, err
	now = vkAuthNow()
	vkAuthCacheMu.Lock()
	delete(vkAuthInflight, key)
	switch {
	case err == nil:
		until := now.Add(vkAuthPositiveCacheTTL)
		if info.Expire > 0 {
			if expire := time.Unix(info.Expire, 0); expire.Before(until) {
				until = expire
			}
		}
		storeVKAuthCacheLocked(key, vkAuthCacheEntry{userID: info.UserID, until: until}, now)
	case classifyVKVerifyError(err) == vkDenyInvalid:
		storeVKAuthCacheLocked(key, vkAuthCacheEntry{err: err, until: now.Add(vkAuthNegativeCacheTTL)}, now)
	}
	vkAuthCacheMu.Unlock()
	close(call.done)
	return info.UserID, err
}

func storeVKAuthCacheLocked(key string, entry vkAuthCacheEntry, now time.Time) {
	if len(vkAuthCache) >= vkAuthCacheLimit {
		for cacheKey, cached := range vkAuthCache {
			if !now.Before(cached.until) {
				delete(vkAuthCache, cacheKey)
			}
		}
		if len(vkAuthCache) >= vkAuthCacheLimit {
			vkAuthCache = make(map[string]vkAuthCacheEntry)
		}
	}
	vkAuthCache[key] = entry
}

func resetVKAuthRuntimeState() {
	vkAuthCacheMu.Lock()
	vkAuthCache = make(map[string]vkAuthCacheEntry)
	vkAuthCacheMu.Unlock()
	vkSessionMu.Lock()
	vkSessionOwner = make(map[string]vkSessionEntry)
	vkSessionMu.Unlock()
}

// bindVKSession закрепляет поколение транспорта за одним VK-аккаунтом.
// Повторная привязка того же аккаунта продлевает запись.
func bindVKSession(binding vkTicketBinding, vkUserID int64, ttl time.Duration, now time.Time) bool {
	if binding.TransportSession == "" {
		return true
	}
	key := binding.DeviceID + "\x00" + binding.AccessKeyID + "\x00" + binding.TransportSession
	vkSessionMu.Lock()
	defer vkSessionMu.Unlock()
	if existing, ok := vkSessionOwner[key]; ok && now.Before(existing.until) && existing.vkUserID != vkUserID {
		return false
	}
	if len(vkSessionOwner) >= vkAuthSessionLimit {
		for sessionKey, entry := range vkSessionOwner {
			if !now.Before(entry.until) {
				delete(vkSessionOwner, sessionKey)
			}
		}
		if len(vkSessionOwner) >= vkAuthSessionLimit {
			vkSessionOwner = make(map[string]vkSessionEntry)
		}
	}
	vkSessionOwner[key] = vkSessionEntry{vkUserID: vkUserID, until: now.Add(ttl)}
	return true
}

// ==================== Решение для GETCONF ====================

type vkAuthDecision struct {
	// Required=false: VK-авторизация на сервере выключена.
	Required bool
	VKUserID int64
	// Ticket выдаётся клиенту в ответе на GETCONF.
	Ticket string
	// Deny — код для ответа DENIED:<code>. Пусто, если доступ разрешён.
	Deny string
	// Reason — короткое пояснение для журнала сервера.
	Reason string
}

// vkDenyWithApp сообщает клиенту, через какое VK-приложение и каким способом
// входить: code:app_id:flow[:base64url(redirect_uri)].
func vkDenyWithApp(code string, cfg *VKAuthConfig) string {
	if code != vkDenyRequired && code != vkDenyInvalid {
		return code
	}
	result := fmt.Sprintf("%s:%d:%s", code, cfg.AppID, cfg.flow())
	if cfg.flow() == vkAuthFlowVKID && cfg.RedirectURI != "" {
		result += ":" + base64.RawURLEncoding.EncodeToString([]byte(cfg.RedirectURI))
	}
	return result
}

// authorizeVKAccess выполняется БЕЗ dbMutex: проверка может идти в сеть.
// cfg — снимок настроек, сделанный под dbMutex.
func authorizeVKAccess(
	ctx context.Context,
	cfg *VKAuthConfig,
	isMainPassword bool,
	binding vkTicketBinding,
	payload vkAuthPayload,
) vkAuthDecision {
	if !cfg.active() {
		return vkAuthDecision{}
	}
	decision := vkAuthDecision{Required: true}
	if err := cfg.validateForEnable(); err != nil {
		decision.Deny = vkDenyMisconfigured
		decision.Reason = err.Error()
		return decision
	}
	now := vkAuthNow()

	vkUserID := int64(0)
	if payload.Ticket != "" {
		if id, err := verifyVKTicket(cfg, payload.Ticket, binding, now); err == nil {
			vkUserID = id
		}
	}
	if vkUserID == 0 {
		if payload.Token == "" {
			decision.Deny = vkDenyWithApp(vkDenyRequired, cfg)
			decision.Reason = "клиент не передал VK-токен"
			return decision
		}
		id, err := verifyVKTokenCached(ctx, cfg, payload.Token)
		if err != nil {
			code := classifyVKVerifyError(err)
			decision.Deny = vkDenyWithApp(code, cfg)
			decision.Reason = err.Error()
			return decision
		}
		vkUserID = id
	}

	if isMainPassword && !cfg.isOwner(vkUserID) {
		decision.Deny = vkDenyNotAllowed
		decision.Reason = fmt.Sprintf("VK ID %d не является владельцем сервера", vkUserID)
		decision.VKUserID = vkUserID
		return decision
	}
	if !bindVKSession(binding, vkUserID, cfg.ticketTTL(), now) {
		decision.Deny = vkDenySession
		decision.Reason = "сессия транспорта уже авторизована другим VK-аккаунтом"
		decision.VKUserID = vkUserID
		return decision
	}
	ticket, err := issueVKTicket(cfg, vkUserID, binding, now)
	if err != nil {
		decision.Deny = vkDenyMisconfigured
		decision.Reason = err.Error()
		return decision
	}
	decision.VKUserID = vkUserID
	decision.Ticket = ticket
	return decision
}

func vkTicketConfigLine(ticket string) string {
	if ticket == "" {
		return ""
	}
	return vkAuthConfigResponsePrefix + ticket + "\n"
}

// ==================== Admin ====================

type adminVKAuthInfo struct {
	Enabled          bool    `json:"enabled"`
	AppID            int64   `json:"app_id,omitempty"`
	Flow             string  `json:"flow"`
	RedirectURI      string  `json:"redirect_uri,omitempty"`
	HasServiceToken  bool    `json:"has_service_token"`
	OwnerVKIDs       []int64 `json:"owner_vk_ids,omitempty"`
	TicketTTLSeconds int64   `json:"ticket_ttl_seconds"`
	UpdatedAt        int64   `json:"updated_at,omitempty"`
}

func buildAdminVKAuthInfo(loaded *Database) *adminVKAuthInfo {
	cfg := loaded.VKAuth
	if cfg == nil {
		return &adminVKAuthInfo{Flow: vkAuthFlowVKID, TicketTTLSeconds: vkAuthDefaultTicketTTL}
	}
	return &adminVKAuthInfo{
		Enabled:          cfg.Enabled,
		AppID:            cfg.AppID,
		Flow:             cfg.flow(),
		RedirectURI:      cfg.RedirectURI,
		HasServiceToken:  cfg.ServiceToken != "",
		OwnerVKIDs:       append([]int64(nil), cfg.OwnerVKIDs...),
		TicketTTLSeconds: int64(cfg.ticketTTL() / time.Second),
		UpdatedAt:        cfg.UpdatedAt,
	}
}

func snapshotVKAuthConfigLocked() *VKAuthConfig {
	if db == nil {
		return nil
	}
	return db.VKAuth.clone()
}

// adminVKAuthSet: vk-auth-set [--enabled=true|false] [--app-id=N] [--flow=vkid|legacy]
// [--redirect-uri=URI] [--service-token=KEY] [--clear-service-token]
// [--owner-ids=1,2] [--ticket-ttl=SECONDS] [--rotate-ticket-secret]
// Неуказанные параметры сохраняют прежние значения; пустой --service-token
// не стирает сохранённый ключ.
func adminVKAuthSet(configDir string, loaded *Database, args []string) (adminResponse, error) {
	fs := flag.NewFlagSet("vk-auth-set", flag.ContinueOnError)
	fs.SetOutput(io.Discard)
	enabled := fs.Bool("enabled", false, "требовать вход через VK")
	appID := fs.Int64("app-id", 0, "ID VK-приложения")
	flowValue := fs.String("flow", "", "способ входа: vkid (OAuth 2.1) или legacy (implicit + secure.checkToken)")
	redirectURI := fs.String("redirect-uri", "", "адрес возврата VK ID; пусто — vk<app_id>://vk.ru/blank.html")
	serviceToken := fs.String("service-token", "", "сервисный ключ доступа VK-приложения (для legacy)")
	clearServiceToken := fs.Bool("clear-service-token", false, "удалить сохранённый сервисный ключ")
	ownerIDs := fs.String("owner-ids", "", "VK ID владельца через запятую")
	ticketTTL := fs.Int64("ticket-ttl", 0, "срок билета VK-сессии, секунды")
	rotate := fs.Bool("rotate-ticket-secret", false, "сменить секрет билетов (все VK-сессии переавторизуются)")
	if err := fs.Parse(args); err != nil {
		return adminResponse{}, err
	}
	if len(fs.Args()) != 0 {
		return adminResponse{}, fmt.Errorf("лишние аргументы: %s", strings.Join(fs.Args(), " "))
	}
	provided := make(map[string]bool)
	fs.Visit(func(value *flag.Flag) { provided[value.Name] = true })

	next := loaded.VKAuth.clone()
	if next == nil {
		next = &VKAuthConfig{}
	}
	if provided["enabled"] {
		next.Enabled = *enabled
	}
	if provided["app-id"] {
		if *appID < 0 {
			return adminResponse{}, errors.New("ID VK-приложения должен быть положительным")
		}
		next.AppID = *appID
	}
	if provided["flow"] {
		flowName, err := normalizeVKAuthFlow(*flowValue)
		if err != nil {
			return adminResponse{}, err
		}
		next.Flow = flowName
	}
	if provided["redirect-uri"] {
		redirect, err := normalizeVKRedirectURI(*redirectURI)
		if err != nil {
			return adminResponse{}, err
		}
		next.RedirectURI = redirect
	}
	if *clearServiceToken {
		next.ServiceToken = ""
	}
	if provided["service-token"] {
		token, err := normalizeVKServiceToken(*serviceToken)
		if err != nil {
			return adminResponse{}, err
		}
		if token != "" {
			next.ServiceToken = token
		}
	}
	if provided["owner-ids"] {
		ids, err := parseVKOwnerIDs(*ownerIDs)
		if err != nil {
			return adminResponse{}, err
		}
		next.OwnerVKIDs = ids
	}
	if provided["ticket-ttl"] {
		if *ticketTTL != 0 && (*ticketTTL < vkAuthMinTicketTTL || *ticketTTL > vkAuthMaxTicketTTL) {
			return adminResponse{}, fmt.Errorf("срок билета должен быть %d..%d секунд", vkAuthMinTicketTTL, vkAuthMaxTicketTTL)
		}
		next.TicketTTLSeconds = *ticketTTL
	}
	if next.TicketSecret == "" || *rotate {
		secret, err := newVKTicketSecret()
		if err != nil {
			return adminResponse{}, fmt.Errorf("не удалось создать секрет билетов: %w", err)
		}
		next.TicketSecret = secret
	}
	if next.Enabled {
		if err := next.validateForEnable(); err != nil {
			return adminResponse{}, newAdminCommandError("vk_auth_invalid_config", err.Error())
		}
	}
	next.UpdatedAt = time.Now().Unix()

	previous := loaded.VKAuth
	loaded.VKAuth = next
	if err := saveAdminDB(configDir, loaded); err != nil {
		loaded.VKAuth = previous
		return adminResponse{}, err
	}
	resetVKAuthRuntimeState()
	message := "VK-авторизация выключена"
	if next.Enabled {
		message = "VK-авторизация включена"
	}
	return adminResponse{OK: true, Message: message, Server: buildAdminServerInfo(configDir, loaded)}, nil
}
