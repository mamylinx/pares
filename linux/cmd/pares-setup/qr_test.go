package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"strings"
	"testing"

	"github.com/mamylinx/pares/linux/internal/pares"
)

func TestPairingPayload(t *testing.T) {
	privateKey := bytes.Repeat([]byte{0x42}, 64)
	session := pares.TempPairingSession{
		SessionID:  strings.Repeat("a", 32),
		PrivateKey: privateKey,
	}
	payload := newPairingPayload("192.168.1.20", 2222, "alice", "host-fingerprint", session)
	if payload.V != 1 {
		t.Fatalf("payload version = %d, want 1", payload.V)
	}
	wantKey := base64.RawURLEncoding.EncodeToString(privateKey)
	if payload.K != wantKey {
		t.Fatalf("payload key = %q, want %q", payload.K, wantKey)
	}
	data, err := json.Marshal(payload)
	if err != nil {
		t.Fatal(err)
	}
	var decoded map[string]any
	if err := json.Unmarshal(data, &decoded); err != nil {
		t.Fatal(err)
	}
	for field, want := range map[string]any{
		"v":  float64(1),
		"h":  "192.168.1.20",
		"p":  float64(2222),
		"u":  "alice",
		"fp": "host-fingerprint",
		"k":  wantKey,
	} {
		if decoded[field] != want {
			t.Fatalf("payload[%q] = %v, want %v", field, decoded[field], want)
		}
	}
	if strings.Contains(payload.K, "=") {
		t.Fatal("pairing key must use unpadded base64")
	}
}
