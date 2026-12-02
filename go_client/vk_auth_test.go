package main

import (
	"encoding/json"
	"strings"
	"testing"
)

func TestVKAuthDeviceInfoMerge(t *testing.T) {
	setVKAuthToken("")
	t.Cleanup(func() { setVKAuthToken("") })
	if got := withVKAuthDeviceInfo(`{"name":"Phone"}`); got != `{"name":"Phone"}` {
		t.Fatalf("without token device info changed: %s", got)
	}

	setVKAuthToken("vk1.a.token")
	var decoded struct {
		Name   string            `json:"name"`
		VKAuth map[string]string `json:"vk_auth"`
	}
	if err := json.Unmarshal([]byte(withVKAuthDeviceInfo(`{"name":"Phone"}`)), &decoded); err != nil {
		t.Fatal(err)
	}
	if decoded.Name != "Phone" || decoded.VKAuth["token"] != "vk1.a.token" || decoded.VKAuth["ticket"] != "" {
		t.Fatalf("decoded = %+v", decoded)
	}
	if got := withVKAuthDeviceInfo(""); !strings.Contains(got, `"vk_auth"`) {
		t.Fatalf("empty device info: %s", got)
	}
}

func TestVKTicketIsConsumedAndStripped(t *testing.T) {
	setVKAuthToken("vk1.a.token")
	t.Cleanup(func() { setVKAuthToken("") })
	conf := "# WDTT_TRANSPORTS=uplink2\n# WDTT_VK_TICKET=v1.100.1900000000.c2ln\n[Interface]\nPrivateKey = x\n"
	cleaned := consumeVKTicket(conf)
	if strings.Contains(cleaned, "WDTT_VK_TICKET") || !strings.Contains(cleaned, "[Interface]") ||
		!strings.Contains(cleaned, "# WDTT_TRANSPORTS=uplink2") {
		t.Fatalf("cleaned = %q", cleaned)
	}
	if _, ticket := currentVKAuth(); ticket != "v1.100.1900000000.c2ln" {
		t.Fatalf("ticket = %q", ticket)
	}
	var decoded struct {
		VKAuth map[string]string `json:"vk_auth"`
	}
	_ = json.Unmarshal([]byte(withVKAuthDeviceInfo(`{}`)), &decoded)
	if decoded.VKAuth["ticket"] != "v1.100.1900000000.c2ln" || decoded.VKAuth["token"] != "vk1.a.token" {
		t.Fatalf("next GETCONF auth = %+v", decoded.VKAuth)
	}
	// Новый запуск с новым токеном не должен переиспользовать старый билет.
	setVKAuthToken("vk1.a.other")
	if _, ticket := currentVKAuth(); ticket != "" {
		t.Fatalf("stale ticket kept: %q", ticket)
	}
}

func TestVKAuthTokenRejectsUnsafeText(t *testing.T) {
	setVKAuthToken("bad|token")
	t.Cleanup(func() { setVKAuthToken("") })
	if token, _ := currentVKAuth(); token != "" {
		t.Fatalf("unsafe token accepted: %q", token)
	}
}

func TestVKAuthDenialMessages(t *testing.T) {
	cases := map[string]struct {
		marker string
		fatal  bool
	}{
		"vk_auth_required:51234567":              {"FATAL_AUTH: VK_AUTH_REQUIRED app_id=51234567:", true},
		"vk_auth_required:51234567:vkid":         {"FATAL_AUTH: VK_AUTH_REQUIRED app_id=51234567 flow=vkid:", true},
		"vk_auth_required:51234567:vkid:dmsx":    {"FATAL_AUTH: VK_AUTH_REQUIRED app_id=51234567 flow=vkid redirect=dmsx:", true},
		"vk_auth_required:51234567:legacy":       {"FATAL_AUTH: VK_AUTH_REQUIRED app_id=51234567 flow=legacy:", true},
		"vk_auth_invalid:51234567:vkid":          {"FATAL_AUTH: VK_AUTH_INVALID app_id=51234567 flow=vkid:", true},
		"vk_auth_required:51234567:vkid:bad/b64": {"FATAL_AUTH: VK_AUTH_REQUIRED app_id=51234567 flow=vkid:", true},
		"vk_not_allowed":                         {"FATAL_AUTH: VK_NOT_ALLOWED", true},
		"vk_session_mismatch":                    {"FATAL_AUTH: VK_SESSION_MISMATCH", true},
		"vk_server_misconfigured":                {"FATAL_AUTH: VK_SERVER_MISCONFIGURED", true},
		"vk_unavailable":                         {"VK_AUTH_UNAVAILABLE", false},
	}
	for reason, want := range cases {
		message, fatal, ok := vkAuthDenial(reason)
		if !ok || fatal != want.fatal || !strings.HasPrefix(message, want.marker) {
			t.Fatalf("%s -> %q fatal=%v ok=%v", reason, message, fatal, ok)
		}
	}
	if _, _, ok := vkAuthDenial("wrong_password"); ok {
		t.Fatal("non-VK denial claimed")
	}
	if message, _, _ := vkAuthDenial("vk_auth_required:12;rm"); strings.Contains(message, "app_id") {
		t.Fatalf("unsafe app id passed through: %q", message)
	}
}
