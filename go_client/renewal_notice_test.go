package main

import "testing"

func TestRenewalNoticeFromConfig(t *testing.T) {
	config := "# WDTT_TRANSPORTS=uplink2\n# WDTT_RENEWAL=1800000000,3\n[Interface]\nPrivateKey = x\n"
	if got, ok := renewalNoticeFromConfig(config); !ok || got != "1800000000|3" {
		t.Fatalf("notice = %q, %v", got, ok)
	}
	if got, ok := renewalNoticeFromConfig("# WDTT_RENEWAL=0,0\n"); !ok || got != "0|0" {
		t.Fatalf("disabled notice = %q, %v", got, ok)
	}
	if _, ok := renewalNoticeFromConfig("[Interface]\n"); ok {
		t.Fatal("notice from config without line")
	}
	if _, ok := renewalNoticeFromConfig("# WDTT_RENEWAL=abc,3\n"); ok {
		t.Fatal("bad notice accepted")
	}
}
