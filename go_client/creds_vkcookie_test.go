package main

import (
	"context"
	"encoding/json"
	"errors"
	neturl "net/url"
	"strings"
	"testing"
)

type fakeVKCookieCall struct {
	endpoint string
	form     neturl.Values
	cookie   string
	bearer   string
}

func withFakeVKCookieTransport(t *testing.T, respond func(call fakeVKCookieCall) map[string]interface{}) *[]fakeVKCookieCall {
	t.Helper()
	calls := []fakeVKCookieCall{}
	previous := vkCookieTransport
	vkCookieTransport = func(_ context.Context, endpoint string, form neturl.Values, cookie, bearer string) (map[string]interface{}, error) {
		call := fakeVKCookieCall{endpoint: endpoint, form: form, cookie: cookie, bearer: bearer}
		calls = append(calls, call)
		return respond(call), nil
	}
	t.Cleanup(func() { vkCookieTransport = previous })
	return &calls
}

func jsonMap(t *testing.T, raw string) map[string]interface{} {
	t.Helper()
	var result map[string]interface{}
	if err := json.Unmarshal([]byte(raw), &result); err != nil {
		t.Fatal(err)
	}
	return result
}

func TestVKCallCookieSanitize(t *testing.T) {
	if got := sanitizeVKCallCookie(" remixsid=abc; p=def "); got != "remixsid=abc; p=def" {
		t.Fatalf("got %q", got)
	}
	for _, bad := range []string{"", "p=only", "remixsid=a\r\nX: y", "remixsid=", "remixsid=а"} {
		if got := sanitizeVKCallCookie(bad); got != "" {
			t.Fatalf("%q accepted as %q", bad, got)
		}
	}
}

func TestVKCallCookieChain(t *testing.T) {
	calls := withFakeVKCookieTransport(t, func(call fakeVKCookieCall) map[string]interface{} {
		switch {
		case strings.Contains(call.endpoint, "act=web_token"):
			return jsonMap(t, `{"type":"okay","data":{"access_token":"web-token","user_id":100}}`)
		case strings.HasSuffix(call.endpoint, "/method/calls.getSettings"):
			return jsonMap(t, `{"response":{"settings":{"public_key":"OKKEY"}}}`)
		case strings.HasSuffix(call.endpoint, "/method/messages.getCallToken"):
			return jsonMap(t, `{"response":{"token":"call-token","api_base_url":"https://api.okcdn.example/"}}`)
		case call.form.Get("method") == "auth.anonymLogin":
			return jsonMap(t, `{"session_key":"sess"}`)
		case call.form.Get("method") == "vchat.joinConversationByLink":
			return jsonMap(t, `{"turn_server":{"username":"1900000000:u","credential":"pw","urls":["turn:155.212.1.1:3478?transport=udp"]}}`)
		}
		t.Fatalf("unexpected call %s", call.endpoint)
		return nil
	})

	user, pass, addrs, _, err := getVKCredsViaCookie(context.Background(), "HASH", 7, "remixsid=s; p=q")
	if err != nil {
		t.Fatal(err)
	}
	if user != "1900000000:u" || pass != "pw" || len(addrs) != 1 {
		t.Fatalf("creds = %q %q %v", user, pass, addrs)
	}
	if len(*calls) != 5 {
		t.Fatalf("calls = %d", len(*calls))
	}
	for _, call := range *calls {
		onVK := strings.HasPrefix(call.endpoint, vkCookieLoginBase) || strings.HasPrefix(call.endpoint, vkCookieAPIBase)
		if onVK && call.cookie == "" {
			t.Fatalf("VK request without cookie: %s", call.endpoint)
		}
		if !onVK && call.cookie != "" {
			t.Fatalf("cookie leaked to %s", call.endpoint)
		}
	}
	login := (*calls)[3]
	if login.endpoint != "https://api.okcdn.example/fb.do" || login.form.Get("application_key") != "OKKEY" ||
		!strings.Contains(login.form.Get("session_data"), `"auth_token":"call-token"`) {
		t.Fatalf("anonymLogin = %+v", login)
	}
	join := (*calls)[4]
	if join.form.Get("joinLink") != "HASH" || join.form.Get("session_key") != "sess" || join.form.Has("anonymToken") {
		t.Fatalf("join = %+v", join.form)
	}
}

func TestVKCallCookieRejected(t *testing.T) {
	withFakeVKCookieTransport(t, func(call fakeVKCookieCall) map[string]interface{} {
		return jsonMap(t, `{"type":"error","error_info":"no session"}`)
	})
	_, _, _, _, err := getVKCredsViaCookie(context.Background(), "HASH", 1, "remixsid=old")
	if !errors.Is(err, errVKCallCookieRejected) {
		t.Fatalf("err = %v", err)
	}

	setVKCallCookie("remixsid=old")
	t.Cleanup(func() { setVKCallCookie("") })
	_, err = fetchVkCredsWithAccount(context.Background(), "HASH", 1)
	if err == nil || !strings.Contains(err.Error(), vkCallLoginRequiredMarker) {
		t.Fatalf("fetch err = %v", err)
	}
}

func TestVKCallCookieJoinBlocked(t *testing.T) {
	withFakeVKCookieTransport(t, func(call fakeVKCookieCall) map[string]interface{} {
		switch {
		case strings.Contains(call.endpoint, "act=web_token"):
			return jsonMap(t, `{"data":{"access_token":"t"}}`)
		case strings.HasSuffix(call.endpoint, "/method/messages.getCallToken"):
			return jsonMap(t, `{"response":{"token":"c","api_base_url":"https://ok.example"}}`)
		case call.form.Get("method") == "auth.anonymLogin":
			return jsonMap(t, `{"session_key":"s"}`)
		case call.form.Get("method") == "vchat.joinConversationByLink":
			return jsonMap(t, `{"error_code":9000,"error_msg":"join link is not valid"}`)
		}
		return jsonMap(t, `{}`)
	})
	_, _, _, _, err := getVKCredsViaCookie(context.Background(), "HASH", 1, "remixsid=s")
	if err == nil || !strings.Contains(err.Error(), "INVALID_JOIN_LINK") {
		t.Fatalf("err = %v", err)
	}
}

func TestVKCookieOKEndpoint(t *testing.T) {
	if got, err := vkCookieOKEndpoint("https://api.ok.ru/"); err != nil || got != "https://api.ok.ru/fb.do" {
		t.Fatalf("%q %v", got, err)
	}
	if _, err := vkCookieOKEndpoint("http://api.ok.ru"); err == nil {
		t.Fatal("http endpoint accepted")
	}
}
