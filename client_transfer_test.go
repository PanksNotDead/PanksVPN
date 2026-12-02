package main

import (
	"strings"
	"testing"
)

func TestClientTransferRoundTripOmitsServerState(t *testing.T) {
	encoded, err := encodeClientTransfer("ABCDEFGHJKLMNPQR", &PasswordEntry{
		Label:         "Телефон",
		VkHash:        "abcdefghijklmnop",
		ExpiresAt:     1900000000,
		DeviceID:      "device-secret",
		DownBytes:     123,
		Ports:         "56010,56011,9010",
		IsDeactivated: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	for _, forbidden := range []string{"device-secret", "down_bytes", "ports", "host"} {
		if strings.Contains(encoded, forbidden) {
			t.Fatalf("transfer leaked server-specific field %q: %s", forbidden, encoded)
		}
	}
	payload, err := decodeClientTransfer(encoded)
	if err != nil {
		t.Fatal(err)
	}
	if payload.Password != "ABCDEFGHJKLMNPQR" || payload.Label != "Телефон" || !payload.Deactivated {
		t.Fatalf("payload changed after round trip: %#v", payload)
	}
}

func TestClientTransferRejectsInvalidPassword(t *testing.T) {
	_, err := decodeClientTransfer(`{"format":"wdtt-plus-client","version":1,"password":"bad password","expires_at":0}`)
	if err == nil {
		t.Fatal("invalid transfer password was accepted")
	}
}
