package service

import (
	"encoding/json"
	"net"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"
)

func TestWdttPlan(t *testing.T) {
	now := time.Unix(1_000_000, 0)
	future := int64(2_000_000)
	for name, tc := range map[string]struct {
		enable bool
		expiry int64
		access wdttAccess
		want   []string
	}{
		"nothing to do":         {true, future * 1000, wdttAccess{Status: "active", ExpiresAt: future}, nil},
		"renewed after expiry":  {true, future * 1000, wdttAccess{Status: "deactivated", ExpiresAt: 900_000}, []string{"set-expiry", "activate"}},
		"expired":               {true, 900_000_000, wdttAccess{Status: "active", ExpiresAt: 900_000}, []string{"deactivate"}},
		"switched off":          {false, 0, wdttAccess{Status: "active"}, []string{"deactivate"}},
		"starts with first use": {true, -86_400_000, wdttAccess{Status: "active"}, nil},
	} {
		var got []string
		for _, args := range wdttPlan(tc.enable, tc.expiry, &tc.access, now) {
			got = append(got, args[0])
		}
		if !slices.Equal(got, tc.want) {
			t.Errorf("%s: got %v, want %v", name, got, tc.want)
		}
	}
}

func TestWdttCallAndLink(t *testing.T) {
	dir, err := os.MkdirTemp("", "wdtt")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(dir) })
	oldSocket, oldDB := wdttSocket, wdttDB
	t.Cleanup(func() { wdttSocket, wdttDB = oldSocket, oldDB })
	wdttSocket, wdttDB = filepath.Join(dir, "a.sock"), filepath.Join(dir, "p.json")
	if _, err := wdttCall("list"); err != ErrWdttMissing {
		t.Fatalf("missing server: %v", err)
	}
	if err := os.WriteFile(wdttDB, []byte(`{"main_password":"secret"}`), 0o600); err != nil {
		t.Fatal(err)
	}
	listener, err := net.Listen("unix", wdttSocket)
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	go func() {
		conn, err := listener.Accept()
		if err != nil {
			return
		}
		defer conn.Close()
		var request struct {
			MainPassword string   `json:"main_password"`
			Args         []string `json:"args"`
		}
		_ = json.NewDecoder(conn).Decode(&request)
		ok := request.MainPassword == "secret" && slices.Equal(request.Args, []string{"list"})
		_ = json.NewEncoder(conn).Encode(map[string]any{"ok": ok, "server": map[string]any{"effective_public_ip": "a.example.com", "default_ports": "56000,56001,9000"}, "passwords": []map[string]any{{"password": "p&w", "label": wdttLabel("U_1")}, {"password": "x", "label": "manual"}}})
	}()
	list, err := wdttCall("list")
	if err != nil {
		t.Fatal(err)
	}
	managed := wdttManaged(list.Accesses)
	if len(managed) != 1 || managed[wdttLabel("u_1")] == nil {
		t.Fatalf("managed = %v", managed)
	}
	link, err := wdttLink(list.Server.Host, list.Server.Ports, managed[wdttLabel("u_1")])
	if err != nil || wdttHost(link) != "a.example.com" || !strings.Contains(link, "password=p%26w&") || !strings.Contains(link, "dtls=56000&wg=56001&local=9000") {
		t.Fatalf("link %q, %v", link, err)
	}
	rows, err := normalizeExternalLinks([]ExternalLinkInput{{Value: link}})
	if err != nil || len(rows) != 1 {
		t.Fatalf("the panel must accept WDTT links: %v", err)
	}
}

func TestNormalizeMirrors(t *testing.T) {
	got, err := normalizeMirrors([]string{" https://b.com:2096/s ", "https://b.com:2096/s/", ""})
	if err != nil || !slices.Equal(got, []string{"https://b.com:2096/s/"}) {
		t.Fatalf("got %v, %v", got, err)
	}
	for _, bad := range []string{"http://b.com/s/", "https://u@b.com/", "https://b.com/a,b/", "https://b.com/?x=1", "https://b.com/\r\nX: 1"} {
		if _, err := normalizeMirrors([]string{bad}); err == nil {
			t.Errorf("accepted %q", bad)
		}
	}
}
