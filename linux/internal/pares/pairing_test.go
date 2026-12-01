package pares

import (
	"crypto/ed25519"
	"encoding/base64"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func androidKey(t *testing.T) string {
	t.Helper()
	key, _, err := ed25519.GenerateKey(nil)
	if err != nil {
		t.Fatal(err)
	}
	raw := append([]byte("\x00\x00\x00\x0bssh-ed25519\x00\x00\x00\x20"), key...)
	return "ssh-ed25519 " + base64.StdEncoding.EncodeToString(raw) + " Android"
}

func TestPairingRetainsExistingSettingsAndUnmanagedKeys(t *testing.T) {
	if os.Geteuid() == 0 {
		t.Skip("pairing requires a regular Linux user")
	}
	store, settings, _ := testWorkspace(t)
	folder, err := store.SelectFolder(settings.Root)
	if err != nil || folder != settings.Root || store.SelectedFolder() != folder {
		t.Fatalf("selected folder = %q, %v", folder, err)
	}
	if err := os.Mkdir(filepath.Dir(store.Receiver), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(store.Receiver, nil, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := privateDirectory(filepath.Dir(store.Authorized)); err != nil {
		t.Fatal(err)
	}
	unmanaged := androidKey(t) + "\n"
	writeFile(t, store.Authorized, unmanaged)
	key := androidKey(t)
	_, fingerprint, err := parseKey(key)
	if err != nil {
		t.Fatal(err)
	}
	config := filepath.Join(store.Config, fingerprint+".json")
	// Python emits spaced JSON, which must compare by value during re-enrollment.
	writeFile(t, config, fmt.Sprintf(`{"version": 2, "root": %q, "device": %d, "inode": %d}`,
		settings.Root, settings.Device, settings.Inode))

	for range 2 {
		id, err := store.InstallKey(folder, key)
		if err != nil || id != fingerprint {
			t.Fatalf("install returned %q, %v", id, err)
		}
	}
	keys, err := store.ManagedKeys()
	if err != nil || len(keys) != 1 || keys[0] != fingerprint {
		t.Fatalf("unexpected managed keys: %v, %v", keys, err)
	}
	if _, err := store.InstallKey(folder, unmanaged); err == nil || !strings.Contains(err.Error(), "different settings") {
		t.Fatalf("expected an unmanaged key conflict, got %v", err)
	}
	if _, err := store.InstallKey(folder, androidKey(t)); err != nil {
		t.Fatal(err)
	}
	if _, err := store.InstallKey(folder, androidKey(t)); err == nil || !strings.Contains(err.Error(), "retired") {
		t.Fatalf("expected the managed key limit, got %v", err)
	}
	for _, id := range mustManagedKeys(t, store) {
		if err := store.RemoveKey(id); err != nil {
			t.Fatal(err)
		}
	}
	assertFile(t, store.Authorized, unmanaged)
	if _, err := os.Stat(config); !os.IsNotExist(err) {
		t.Fatalf("removed key settings remain: %v", err)
	}
}

func mustManagedKeys(t *testing.T, store Store) []string {
	t.Helper()
	keys, err := store.ManagedKeys()
	if err != nil {
		t.Fatal(err)
	}
	return keys
}

func TestSSHPortDetection(t *testing.T) {
	if port := portFromSocket("active\n[::]:45 (Stream)\n"); port != 45 {
		t.Fatalf("socket port = %d, want 45", port)
	}
	if port := portFromSocket("inactive\n0.0.0.0:2222 (Stream)\n"); port != 0 {
		t.Fatalf("inactive socket port = %d, want 0", port)
	}
	dir := t.TempDir()
	cfg := filepath.Join(dir, "sshd_config")
	writeFile(t, cfg, "# Port 9999\nMatch User alice\nPort 3333\n")
	if port := portFromConfig(cfg, filepath.Join(dir, "conf.d")); port != 22 {
		t.Fatalf("default port = %d, want 22", port)
	}
	writeFile(t, cfg, "# comment\nPort 2222\nMatch User alice\nPort 3333\n")
	if port := portFromConfig(cfg, filepath.Join(dir, "conf.d")); port != 2222 {
		t.Fatalf("configured port = %d, want 2222", port)
	}
}
