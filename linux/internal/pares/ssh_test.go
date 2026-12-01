package pares

import (
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/base64"
	"net"
	"testing"
)

func TestHostKeyFingerprintFrom(t *testing.T) {
	pub, _, err := ed25519.GenerateKey(nil)
	if err != nil {
		t.Fatal(err)
	}
	wire := append([]byte("\x00\x00\x00\x0bssh-ed25519\x00\x00\x00\x20"), pub...)
	line := "ssh-ed25519 " + base64.StdEncoding.EncodeToString(wire) + " host@linux"

	got, err := HostKeyFingerprintFrom(line)
	if err != nil {
		t.Fatalf("HostKeyFingerprintFrom failed: %v", err)
	}
	sum := sha256.Sum256(wire)
	want := base64.RawURLEncoding.EncodeToString(sum[:])
	if got != want {
		t.Fatalf("fingerprint = %q, want %q", got, want)
	}

	if _, err := HostKeyFingerprintFrom("ssh-rsa AAAAB3NzaC1yc2EA"); err == nil {
		t.Fatal("expected error for non-ed25519 key")
	}
	if _, err := HostKeyFingerprintFrom(""); err == nil {
		t.Fatal("expected error for empty key")
	}
}

func TestPrimaryAddressFilteringAndPreference(t *testing.T) {
	ifaces := []net.Interface{
		{Index: 1, Name: "lo", Flags: net.FlagUp | net.FlagLoopback},
		{Index: 2, Name: "docker0", Flags: net.FlagUp},
		{Index: 3, Name: "virbr0", Flags: net.FlagUp},
		{Index: 4, Name: "tun0", Flags: net.FlagUp},
		{Index: 5, Name: "wlan0", Flags: net.FlagUp},
		{Index: 6, Name: "eth0", Flags: net.FlagUp},
	}
	addrs := map[string][]net.Addr{
		"lo":      {&net.IPNet{IP: net.ParseIP("127.0.0.1"), Mask: net.CIDRMask(8, 32)}},
		"docker0": {&net.IPNet{IP: net.ParseIP("172.17.0.1"), Mask: net.CIDRMask(16, 32)}},
		"virbr0":  {&net.IPNet{IP: net.ParseIP("192.168.122.1"), Mask: net.CIDRMask(24, 32)}},
		"tun0":    {&net.IPNet{IP: net.ParseIP("10.8.0.2"), Mask: net.CIDRMask(24, 32)}},
		"wlan0": {
			&net.IPNet{IP: net.ParseIP("fe80::1"), Mask: net.CIDRMask(64, 128)},
			&net.IPNet{IP: net.ParseIP("2001:db8::10"), Mask: net.CIDRMask(64, 128)},
		},
		"eth0": {&net.IPNet{IP: net.ParseIP("192.168.1.42"), Mask: net.CIDRMask(24, 32)}},
	}

	got, err := primaryAddressFrom(ifaces, func(iface net.Interface) ([]net.Addr, error) {
		return addrs[iface.Name], nil
	})
	if err != nil {
		t.Fatalf("primaryAddressFrom failed: %v", err)
	}
	if got != "192.168.1.42" {
		t.Fatalf("address = %q, want 192.168.1.42 (IPv4 preferred over IPv6)", got)
	}

	// Falls back to global IPv6 when no IPv4 interface is available.
	gotV6, err := primaryAddressFrom(ifaces[:5], func(iface net.Interface) ([]net.Addr, error) {
		return addrs[iface.Name], nil
	})
	if err != nil {
		t.Fatalf("primaryAddressFrom IPv6 fallback failed: %v", err)
	}
	if gotV6 != "2001:db8::10" {
		t.Fatalf("IPv6 fallback = %q, want 2001:db8::10", gotV6)
	}

	// Returns error when only ignored/loopback interfaces exist.
	if _, err := primaryAddressFrom(ifaces[:4], func(iface net.Interface) ([]net.Addr, error) {
		return addrs[iface.Name], nil
	}); err == nil {
		t.Fatal("expected error when no LAN interface is available")
	}
}
