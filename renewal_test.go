package main

import (
	"path/filepath"
	"strings"
	"testing"
)

func TestRenewalNoticeLine(t *testing.T) {
	loaded := testDatabase("owner-secret", 0)
	if got := renewalNoticeLine(loaded, nil); got != "# WDTT_RENEWAL=0,0\n" {
		t.Fatalf("owner line = %q", got)
	}
	if got := renewalNoticeLine(loaded, &PasswordEntry{RenewalNotify: true}); got != "# WDTT_RENEWAL=0,0\n" {
		t.Fatalf("no date line = %q", got)
	}
	entry := &PasswordEntry{RenewalAt: 1800000000}
	if got := renewalNoticeLine(loaded, entry); got != "# WDTT_RENEWAL=1800000000,0\n" {
		t.Fatalf("notify off line = %q", got)
	}
	entry.RenewalNotify = true
	if got := renewalNoticeLine(loaded, entry); got != "# WDTT_RENEWAL=1800000000,3\n" {
		t.Fatalf("default days line = %q", got)
	}
	loaded.RenewalNotifyDays = 5
	if got := renewalNoticeLine(loaded, entry); got != "# WDTT_RENEWAL=1800000000,5\n" {
		t.Fatalf("custom days line = %q", got)
	}
}

func TestAdminSetRenewalAndDays(t *testing.T) {
	dir := t.TempDir()
	loaded := testDatabase("owner-secret", 1)
	password := "a"
	if err := persistDatabaseFile(filepath.Join(dir, "passwords.json"), loaded); err != nil {
		t.Fatal(err)
	}
	response, err := adminSetRenewal(dir, loaded, []string{"--password", password, "--at", "1800000000", "--notify", "true"})
	if err != nil || !response.OK {
		t.Fatalf("set-renewal: %v %+v", err, response)
	}
	if response.Password == nil || response.Password.RenewalAt != 1800000000 || !response.Password.RenewalNotify {
		t.Fatalf("password info = %+v", response.Password)
	}
	if _, err := adminSetRenewalDays(dir, loaded, []string{"--days", "0"}); err == nil {
		t.Fatal("zero days accepted")
	}
	response, err = adminSetRenewalDays(dir, loaded, []string{"--days", "7"})
	if err != nil || response.Server == nil || response.Server.RenewalNotifyDays != 7 {
		t.Fatalf("set-renewal-days: %v %+v", err, response.Server)
	}
	if !strings.Contains(renewalNoticeLine(loaded, loaded.Passwords[password]), ",7") {
		t.Fatal("days not applied to notice")
	}
}
