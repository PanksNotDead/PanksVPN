package main

import (
	"fmt"
	"sync/atomic"
	"time"
)

// WireGuard handshake messages travel in the clear: a 148-byte initiation
// (type 1) and a 92-byte response (type 2). The time between them is the real
// round trip through VK and the server, which the app cannot measure itself
// because its own traffic bypasses the tunnel.
var handshakeSentAt atomic.Int64

func isWireGuardMessage(pkt []byte, kind byte, size int) bool {
	return len(pkt) == size && pkt[0] == kind && pkt[1] == 0 && pkt[2] == 0 && pkt[3] == 0
}

func noteHandshakeSent(pkt []byte) {
	if isWireGuardMessage(pkt, 1, 148) {
		// A retry restarts the clock, so a lost first try is not counted as delay.
		handshakeSentAt.Store(time.Now().UnixNano())
	}
}

func noteHandshakeAnswered(pkt []byte) {
	if !isWireGuardMessage(pkt, 2, 92) {
		return
	}
	sent := handshakeSentAt.Swap(0)
	if sent == 0 {
		return
	}
	rtt := time.Since(time.Unix(0, sent))
	if rtt > 0 && rtt < 30*time.Second {
		fmt.Printf("WG_RTT|%d\n", rtt.Milliseconds())
	}
}
