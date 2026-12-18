package main

import "testing"

func TestHandshakeRoundTrip(t *testing.T) {
	init := make([]byte, 148)
	init[0] = 1
	resp := make([]byte, 92)
	resp[0] = 2
	data := make([]byte, 148)
	data[0] = 4
	handshakeSentAt.Store(0)
	noteHandshakeSent(data)
	if handshakeSentAt.Load() != 0 {
		t.Fatal("data packet started the clock")
	}
	noteHandshakeSent(init)
	if handshakeSentAt.Load() == 0 {
		t.Fatal("initiation did not start the clock")
	}
	noteHandshakeAnswered(resp)
	if handshakeSentAt.Load() != 0 {
		t.Fatal("response did not stop the clock")
	}
}
