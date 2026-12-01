package pares

import (
	"crypto/ed25519"
	"encoding/base64"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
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

func TestTempPairingLifecycleAndLimitIndependence(t *testing.T) {
	if os.Geteuid() == 0 {
		t.Skip("pairing requires a regular Linux user")
	}
	store, settings, _ := testWorkspace(t)
	folder, err := store.SelectFolder(settings.Root)
	if err != nil {
		t.Fatal(err)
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

	// Install 1 permanent key and create a temporary key; temp key must not count toward 2-key limit.
	if _, err := store.InstallKey(folder, androidKey(t)); err != nil {
		t.Fatal(err)
	}
	session, err := store.CreateTempPairingKey(3 * time.Minute)
	if err != nil {
		t.Fatalf("CreateTempPairingKey failed: %v", err)
	}
	if len(session.PrivateKey) != ed25519.PrivateKeySize {
		t.Fatalf("temp key len = %d, want %d", len(session.PrivateKey), ed25519.PrivateKeySize)
	}
	present, err := store.HasTempPairingKey(session.SessionID)
	if err != nil || !present {
		t.Fatalf("HasTempPairingKey = %v, %v", present, err)
	}

	secondPhone := androidKey(t)
	wantHostKey := androidKey(t)
	hostKey, err := store.completeTempPairingWithHostKey(session.SessionID, folder, secondPhone, func() (string, error) {
		return wantHostKey, nil
	})
	if err != nil {
		t.Fatalf("completeTempPairingWithHostKey failed: %v", err)
	}
	if hostKey != wantHostKey {
		t.Fatalf("hostKey = %q, want %q", hostKey, wantHostKey)
	}
	present, err = store.HasTempPairingKey(session.SessionID)
	if err != nil || present {
		t.Fatalf("expected temp key removed after completion, got %v, %v", present, err)
	}
	if keys := mustManagedKeys(t, store); len(keys) != 2 {
		t.Fatalf("managed keys = %d, want 2", len(keys))
	}

	// Replaying the completed session must fail.
	if _, err := store.completeTempPairingWithHostKey(session.SessionID, folder, androidKey(t), func() (string, error) {
		return wantHostKey, nil
	}); err == nil {
		t.Fatal("expected replay of completed session to fail")
	}

	// Expired session must be rejected and cleaned up.
	expired, err := store.CreateTempPairingKey(time.Second)
	if err != nil {
		t.Fatal(err)
	}
	if err := save(store.tempRecordPath(expired.SessionID), tempPairingRecord{ExpiresAt: time.Now().Add(-time.Minute).Unix()}); err != nil {
		t.Fatal(err)
	}
	if _, err := store.completeTempPairingWithHostKey(expired.SessionID, folder, androidKey(t), func() (string, error) {
		return wantHostKey, nil
	}); err == nil || !strings.Contains(err.Error(), "expired") {
		t.Fatalf("expected expired error, got %v", err)
	}
	if present, _ := store.HasTempPairingKey(expired.SessionID); present {
		t.Fatal("expected expired temp key to be removed")
	}

	// Manual removal of an unused temp key.
	unused, err := store.CreateTempPairingKey(time.Minute)
	if err != nil {
		t.Fatal(err)
	}
	if err := store.RemoveTempPairingKey(unused.SessionID); err != nil {
		t.Fatalf("RemoveTempPairingKey failed: %v", err)
	}
	if present, _ := store.HasTempPairingKey(unused.SessionID); present {
		t.Fatal("expected unused temp key to be removed")
	}
}
