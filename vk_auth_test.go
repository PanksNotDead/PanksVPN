package main

import (
	"context"
	"encoding/base64"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func testVKAuthConfig(t *testing.T) *VKAuthConfig {
	t.Helper()
	secret, err := newVKTicketSecret()
	if err != nil {
		t.Fatal(err)
	}
	return &VKAuthConfig{
		Enabled:      true,
		AppID:        51234567,
		ServiceToken: "service-key",
		OwnerVKIDs:   []int64{100},
		TicketSecret: secret,
	}
}

func withVKVerifier(t *testing.T, verifier vkTokenVerifier) *int64 {
	t.Helper()
	var calls int64
	previous := verifyVKToken
	verifyVKToken = func(ctx context.Context, cfg *VKAuthConfig, token string) (vkTokenInfo, error) {
		atomic.AddInt64(&calls, 1)
		return verifier(ctx, cfg, token)
	}
	resetVKAuthRuntimeState()
	t.Cleanup(func() {
		verifyVKToken = previous
		resetVKAuthRuntimeState()
	})
	return &calls
}

func tokenTable(tokens map[string]int64) vkTokenVerifier {
	return func(_ context.Context, _ *VKAuthConfig, token string) (vkTokenInfo, error) {
		if id, ok := tokens[token]; ok {
			return vkTokenInfo{UserID: id}, nil
		}
		return vkTokenInfo{}, &vkAPIError{Code: 15, Message: "token invalid"}
	}
}

var testVKBinding = vkTicketBinding{DeviceID: "dev-1", AccessKeyID: "key-1", TransportSession: "session-0001"}

func TestVKAuthDisabledAllowsEverything(t *testing.T) {
	decision := authorizeVKAccess(context.Background(), nil, true, testVKBinding, vkAuthPayload{})
	if decision.Required || decision.Deny != "" || decision.Ticket != "" {
		t.Fatalf("disabled VK auth must not interfere: %+v", decision)
	}
	cfg := testVKAuthConfig(t)
	cfg.Enabled = false
	decision = authorizeVKAccess(context.Background(), cfg, true, testVKBinding, vkAuthPayload{})
	if decision.Required || decision.Deny != "" {
		t.Fatalf("disabled VK auth must not interfere: %+v", decision)
	}
}

func TestVKAuthRequiresTokenAndAnnouncesApp(t *testing.T) {
	withVKVerifier(t, tokenTable(nil))
	cfg := testVKAuthConfig(t)
	decision := authorizeVKAccess(context.Background(), cfg, false, testVKBinding, vkAuthPayload{})
	if decision.Deny != "vk_auth_required:51234567:vkid" {
		t.Fatalf("deny = %q", decision.Deny)
	}
}

func TestVKAuthOwnerOnlyForMainPassword(t *testing.T) {
	withVKVerifier(t, tokenTable(map[string]int64{"owner": 100, "guest": 200}))
	cfg := testVKAuthConfig(t)

	decision := authorizeVKAccess(context.Background(), cfg, true, testVKBinding, vkAuthPayload{Token: "guest"})
	if decision.Deny != vkDenyNotAllowed {
		t.Fatalf("guest with main password: %+v", decision)
	}
	other := testVKBinding
	other.TransportSession = "session-0002"
	decision = authorizeVKAccess(context.Background(), cfg, true, other, vkAuthPayload{Token: "owner"})
	if decision.Deny != "" || decision.VKUserID != 100 || decision.Ticket == "" {
		t.Fatalf("owner with main password: %+v", decision)
	}
	// Выданный доступ клиента пускает любой подтверждённый VK-аккаунт.
	clientBinding := testVKBinding
	clientBinding.TransportSession = "session-0003"
	decision = authorizeVKAccess(context.Background(), cfg, false, clientBinding, vkAuthPayload{Token: "guest"})
	if decision.Deny != "" || decision.VKUserID != 200 {
		t.Fatalf("guest with client password: %+v", decision)
	}
}

func TestVKAuthInvalidTokenIsRejectedAndCached(t *testing.T) {
	calls := withVKVerifier(t, tokenTable(nil))
	cfg := testVKAuthConfig(t)
	for i := 0; i < 3; i++ {
		decision := authorizeVKAccess(context.Background(), cfg, false, testVKBinding, vkAuthPayload{Token: "bad"})
		if decision.Deny != "vk_auth_invalid:51234567:vkid" {
			t.Fatalf("deny = %q", decision.Deny)
		}
	}
	if got := atomic.LoadInt64(calls); got != 1 {
		t.Fatalf("invalid token must be negatively cached, VK calls = %d", got)
	}
}

func TestVKAuthTicketAuthorizesWorkersWithoutVKCalls(t *testing.T) {
	calls := withVKVerifier(t, tokenTable(map[string]int64{"owner": 100}))
	cfg := testVKAuthConfig(t)
	first := authorizeVKAccess(context.Background(), cfg, true, testVKBinding, vkAuthPayload{Token: "owner"})
	if first.Deny != "" || first.Ticket == "" {
		t.Fatalf("first worker: %+v", first)
	}
	resetVKAuthRuntimeState() // кеш пуст: следующий воркер должен пройти только по билету
	for i := 0; i < 5; i++ {
		decision := authorizeVKAccess(context.Background(), cfg, true, testVKBinding, vkAuthPayload{Ticket: first.Ticket})
		if decision.Deny != "" || decision.VKUserID != 100 {
			t.Fatalf("worker %d with ticket: %+v", i, decision)
		}
	}
	if got := atomic.LoadInt64(calls); got != 1 {
		t.Fatalf("ticket must avoid VK API calls, calls = %d", got)
	}
}

func TestVKTicketIsBoundToSessionDeviceAndAccess(t *testing.T) {
	cfg := testVKAuthConfig(t)
	now := time.Unix(1_800_000_000, 0)
	ticket, err := issueVKTicket(cfg, 100, testVKBinding, now)
	if err != nil {
		t.Fatal(err)
	}
	if id, err := verifyVKTicket(cfg, ticket, testVKBinding, now); err != nil || id != 100 {
		t.Fatalf("valid ticket rejected: %d %v", id, err)
	}
	for name, binding := range map[string]vkTicketBinding{
		"device":  {DeviceID: "dev-2", AccessKeyID: "key-1", TransportSession: "session-0001"},
		"access":  {DeviceID: "dev-1", AccessKeyID: "key-2", TransportSession: "session-0001"},
		"session": {DeviceID: "dev-1", AccessKeyID: "key-1", TransportSession: "session-0002"},
	} {
		if _, err := verifyVKTicket(cfg, ticket, binding, now); !errors.Is(err, errVKTicketInvalid) {
			t.Fatalf("ticket accepted with another %s: %v", name, err)
		}
	}
	if _, err := verifyVKTicket(cfg, ticket, testVKBinding, now.Add(cfg.ticketTTL()+time.Second)); err == nil {
		t.Fatal("expired ticket accepted")
	}
	tampered := strings.Replace(ticket, ".100.", ".200.", 1)
	if _, err := verifyVKTicket(cfg, tampered, testVKBinding, now); err == nil {
		t.Fatal("ticket with changed VK ID accepted")
	}
	rotated := cfg.clone()
	rotated.TicketSecret, _ = newVKTicketSecret()
	if _, err := verifyVKTicket(rotated, ticket, testVKBinding, now); err == nil {
		t.Fatal("ticket accepted after secret rotation")
	}
}

func TestVKAuthSessionCannotSwitchAccount(t *testing.T) {
	withVKVerifier(t, tokenTable(map[string]int64{"a": 300, "b": 400}))
	cfg := testVKAuthConfig(t)
	if d := authorizeVKAccess(context.Background(), cfg, false, testVKBinding, vkAuthPayload{Token: "a"}); d.Deny != "" {
		t.Fatalf("first account: %+v", d)
	}
	if d := authorizeVKAccess(context.Background(), cfg, false, testVKBinding, vkAuthPayload{Token: "b"}); d.Deny != vkDenySession {
		t.Fatalf("second account in the same session: %+v", d)
	}
	next := testVKBinding
	next.TransportSession = "session-new"
	if d := authorizeVKAccess(context.Background(), cfg, false, next, vkAuthPayload{Token: "b"}); d.Deny != "" {
		t.Fatalf("new session must accept another account: %+v", d)
	}
}

func TestVKAuthFallsBackToTokenWhenTicketIsStale(t *testing.T) {
	withVKVerifier(t, tokenTable(map[string]int64{"owner": 100}))
	cfg := testVKAuthConfig(t)
	decision := authorizeVKAccess(context.Background(), cfg, true, testVKBinding, vkAuthPayload{Token: "owner", Ticket: "v1.100.1.AAAA"})
	if decision.Deny != "" || decision.Ticket == "" {
		t.Fatalf("stale ticket with valid token: %+v", decision)
	}
}

func TestVKAuthUnavailableIsNotCached(t *testing.T) {
	var fail atomic.Bool
	fail.Store(true)
	calls := withVKVerifier(t, func(context.Context, *VKAuthConfig, string) (vkTokenInfo, error) {
		if fail.Load() {
			return vkTokenInfo{}, errors.New("dial tcp: timeout")
		}
		return vkTokenInfo{UserID: 100}, nil
	})
	cfg := testVKAuthConfig(t)
	if d := authorizeVKAccess(context.Background(), cfg, true, testVKBinding, vkAuthPayload{Token: "owner"}); d.Deny != vkDenyUnavailable {
		t.Fatalf("network failure: %+v", d)
	}
	fail.Store(false)
	if d := authorizeVKAccess(context.Background(), cfg, true, testVKBinding, vkAuthPayload{Token: "owner"}); d.Deny != "" {
		t.Fatalf("recovered VK API: %+v", d)
	}
	if got := atomic.LoadInt64(calls); got != 2 {
		t.Fatalf("calls = %d", got)
	}
}

func TestVKAuthMisconfiguredServer(t *testing.T) {
	withVKVerifier(t, func(context.Context, *VKAuthConfig, string) (vkTokenInfo, error) {
		return vkTokenInfo{}, &vkAPIError{Code: 5, Message: "User authorization failed"}
	})
	cfg := testVKAuthConfig(t)
	if d := authorizeVKAccess(context.Background(), cfg, false, testVKBinding, vkAuthPayload{Token: "x"}); d.Deny != vkDenyMisconfigured {
		t.Fatalf("bad service key: %+v", d)
	}
	broken := testVKAuthConfig(t)
	broken.OwnerVKIDs = nil
	if d := authorizeVKAccess(context.Background(), broken, false, testVKBinding, vkAuthPayload{Token: "x"}); d.Deny != vkDenyMisconfigured {
		t.Fatalf("enabled without owner: %+v", d)
	}
}

func TestCheckVKTokenWithAPI(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/method/secure.checkToken" || r.Method != http.MethodPost {
			http.NotFound(w, r)
			return
		}
		_ = r.ParseForm()
		if r.Form.Get("access_token") != "service-key" || r.Form.Get("v") != vkAuthAPIVersion {
			_, _ = w.Write([]byte(`{"error":{"error_code":5,"error_msg":"User authorization failed"}}`))
			return
		}
		switch r.Form.Get("token") {
		case "good":
			_, _ = w.Write([]byte(`{"response":{"success":1,"user_id":777,"date":1,"expire":0}}`))
		default:
			_, _ = w.Write([]byte(`{"error":{"error_code":15,"error_msg":"Access denied: invalid token"}}`))
		}
	}))
	defer server.Close()
	previous := vkAPIBaseURL
	vkAPIBaseURL = server.URL
	defer func() { vkAPIBaseURL = previous }()

	cfg := testVKAuthConfig(t)
	cfg.Flow = vkAuthFlowLegacy
	info, err := checkVKToken(context.Background(), cfg, "good")
	if err != nil || info.UserID != 777 {
		t.Fatalf("good token: %+v %v", info, err)
	}
	_, err = checkVKTokenWithAPI(context.Background(), cfg, "bad")
	if classifyVKVerifyError(err) != vkDenyInvalid {
		t.Fatalf("bad token: %v", err)
	}
	cfg.ServiceToken = "wrong"
	_, err = checkVKTokenWithAPI(context.Background(), cfg, "good")
	if classifyVKVerifyError(err) != vkDenyMisconfigured {
		t.Fatalf("wrong service key: %v", err)
	}
}

func TestParseVKAuthPayload(t *testing.T) {
	payload := parseVKAuthPayload(`{"name":"Phone","vk_auth":{"token":"vk1.a.abc-DEF_1","ticket":"v1.1.2.sig"}}`)
	if payload.Token != "vk1.a.abc-DEF_1" || payload.Ticket != "v1.1.2.sig" {
		t.Fatalf("payload = %+v", payload)
	}
	if p := parseVKAuthPayload(`{"name":"Phone"}`); !p.empty() {
		t.Fatalf("old client payload = %+v", p)
	}
	if p := parseVKAuthPayload(`{"vk_auth":{"token":"bad token|x"}}`); p.Token != "" {
		t.Fatalf("unsafe token accepted: %+v", p)
	}
	// device-info с vk_auth по-прежнему разбирается как сведения об устройстве.
	if info := parseDeviceInfoPayload(`{"name":"Phone","vk_auth":{"token":"t"}}`); info.Name != "Phone" {
		t.Fatalf("device info = %+v", info)
	}
}

func TestParseVKOwnerIDs(t *testing.T) {
	ids, err := parseVKOwnerIDs("id200, 100;100")
	if err != nil || len(ids) != 2 || ids[0] != 100 || ids[1] != 200 {
		t.Fatalf("ids = %v %v", ids, err)
	}
	if _, err := parseVKOwnerIDs("durov"); err == nil {
		t.Fatal("screen name accepted as numeric VK ID")
	}
}

func TestAdminVKAuthSet(t *testing.T) {
	dir := t.TempDir()
	loaded := &Database{
		MainPassword: "main",
		Passwords:    map[string]*PasswordEntry{},
		Devices:      map[string]*ClientDevice{},
	}
	if _, err := adminVKAuthSet(dir, loaded, []string{"--enabled=true", "--app-id=123"}); err == nil {
		t.Fatal("enabled without owner")
	}
	if _, err := adminVKAuthSet(dir, loaded, []string{"--enabled=true", "--app-id=123", "--owner-ids=1", "--flow=legacy"}); err == nil {
		t.Fatal("legacy flow enabled without service key")
	}
	if loaded.VKAuth != nil && loaded.VKAuth.Enabled {
		t.Fatal("failed command changed the database")
	}
	response, err := adminVKAuthSet(dir, loaded, []string{
		"--enabled=true", "--app-id=123", "--service-token=key", "--owner-ids=100",
	})
	if err != nil || !response.OK {
		t.Fatalf("enable: %+v %v", response, err)
	}
	if !loaded.VKAuth.Enabled || loaded.VKAuth.TicketSecret == "" {
		t.Fatalf("config = %+v", loaded.VKAuth)
	}
	if info := buildAdminVKAuthInfo(loaded); !info.HasServiceToken || info.AppID != 123 {
		t.Fatalf("admin info = %+v", info)
	}
	secret := loaded.VKAuth.TicketSecret
	// Пустой --service-token и отсутствие флагов сохраняют прежние значения.
	if _, err := adminVKAuthSet(dir, loaded, []string{"--service-token=", "--owner-ids=100,200"}); err != nil {
		t.Fatal(err)
	}
	if loaded.VKAuth.ServiceToken != "key" || loaded.VKAuth.TicketSecret != secret || len(loaded.VKAuth.OwnerVKIDs) != 2 {
		t.Fatalf("config = %+v", loaded.VKAuth)
	}
	if _, err := adminVKAuthSet(dir, loaded, []string{"--rotate-ticket-secret"}); err != nil {
		t.Fatal(err)
	}
	if loaded.VKAuth.TicketSecret == secret {
		t.Fatal("ticket secret was not rotated")
	}
	if _, err := adminVKAuthSet(dir, loaded, []string{"--enabled=false"}); err != nil || loaded.VKAuth.Enabled {
		t.Fatalf("disable: %v", err)
	}
}

func TestVKAuthDenialAnnouncesFlowAndRedirect(t *testing.T) {
	withVKVerifier(t, tokenTable(nil))
	cfg := testVKAuthConfig(t)
	cfg.RedirectURI = "vk51234567://vk.ru/blank.html"
	decision := authorizeVKAccess(context.Background(), cfg, false, testVKBinding, vkAuthPayload{})
	want := "vk_auth_required:51234567:vkid:" + base64.RawURLEncoding.EncodeToString([]byte(cfg.RedirectURI))
	if decision.Deny != want {
		t.Fatalf("deny = %q, want %q", decision.Deny, want)
	}
	cfg.Flow = vkAuthFlowLegacy
	decision = authorizeVKAccess(context.Background(), cfg, false, testVKBinding, vkAuthPayload{})
	if decision.Deny != "vk_auth_required:51234567:legacy" {
		t.Fatalf("legacy deny = %q", decision.Deny)
	}
}

func TestCheckVKIDToken(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/oauth2/user_info" || r.Method != http.MethodPost {
			http.NotFound(w, r)
			return
		}
		_ = r.ParseForm()
		switch {
		case r.Form.Get("client_id") != "51234567":
			w.WriteHeader(http.StatusBadRequest)
			_, _ = w.Write([]byte(`{"error":"invalid_client","error_description":"client not found"}`))
		case r.Form.Get("access_token") == "good":
			_, _ = w.Write([]byte(`{"user":{"user_id":"777","first_name":"Ivan"}}`))
		case r.Form.Get("access_token") == "numeric":
			_, _ = w.Write([]byte(`{"user":{"user_id":778}}`))
		case r.Form.Get("access_token") == "down":
			w.WriteHeader(http.StatusBadGateway)
		default:
			w.WriteHeader(http.StatusUnauthorized)
			_, _ = w.Write([]byte(`{"error":"invalid_token","error_description":"access_token is invalid"}`))
		}
	}))
	defer server.Close()
	previous := vkIDBaseURL
	vkIDBaseURL = server.URL
	defer func() { vkIDBaseURL = previous }()

	cfg := testVKAuthConfig(t)
	cfg.ServiceToken = ""
	if info, err := checkVKToken(context.Background(), cfg, "good"); err != nil || info.UserID != 777 {
		t.Fatalf("good token: %+v %v", info, err)
	}
	if info, err := checkVKToken(context.Background(), cfg, "numeric"); err != nil || info.UserID != 778 {
		t.Fatalf("numeric user id: %+v %v", info, err)
	}
	if _, err := checkVKToken(context.Background(), cfg, "bad"); classifyVKVerifyError(err) != vkDenyInvalid {
		t.Fatalf("bad token: %v", err)
	}
	if _, err := checkVKToken(context.Background(), cfg, "down"); classifyVKVerifyError(err) != vkDenyUnavailable {
		t.Fatalf("VK ID outage: %v", err)
	}
	cfg.AppID = 1
	if _, err := checkVKToken(context.Background(), cfg, "good"); classifyVKVerifyError(err) != vkDenyMisconfigured {
		t.Fatalf("wrong client id: %v", err)
	}
}

func TestNormalizeVKRedirectURI(t *testing.T) {
	for _, ok := range []string{"", "vk51234567://vk.ru/blank.html", "https://example.org/vk/callback"} {
		if _, err := normalizeVKRedirectURI(ok); err != nil {
			t.Fatalf("%q rejected: %v", ok, err)
		}
	}
	for _, bad := range []string{"http://example.org/cb", "javascript://x", "https://example.org/cb?x=1", "vkabc://vk.ru/blank.html", "https:///nohost"} {
		if _, err := normalizeVKRedirectURI(bad); err == nil {
			t.Fatalf("%q accepted", bad)
		}
	}
}

func TestVKAuthConcurrentWorkersShareOneVerification(t *testing.T) {
	release := make(chan struct{})
	calls := withVKVerifier(t, func(context.Context, *VKAuthConfig, string) (vkTokenInfo, error) {
		<-release
		return vkTokenInfo{UserID: 100}, nil
	})
	cfg := testVKAuthConfig(t)
	const workers = 24
	results := make(chan vkAuthDecision, workers)
	for i := 0; i < workers; i++ {
		go func() {
			results <- authorizeVKAccess(context.Background(), cfg, true, testVKBinding, vkAuthPayload{Token: "owner"})
		}()
	}
	time.Sleep(50 * time.Millisecond)
	close(release)
	for i := 0; i < workers; i++ {
		if d := <-results; d.Deny != "" || d.VKUserID != 100 {
			t.Fatalf("worker decision: %+v", d)
		}
	}
	if got := atomic.LoadInt64(calls); got != 1 {
		t.Fatalf("concurrent workers made %d VK calls", got)
	}
}
