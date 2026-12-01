package pares

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func testWorkspace(t *testing.T) (Store, Settings, workspace) {
	t.Helper()
	base := t.TempDir()
	t.Setenv("HOME", filepath.Join(base, "home"))
	store, err := NewStore(filepath.Join(base, "bin", "pares-receiver"))
	if err != nil {
		t.Fatal(err)
	}
	root := filepath.Join(base, "workspace")
	if err := os.Mkdir(root, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := privateDirectory(store.Config); err != nil {
		t.Fatal(err)
	}
	key := strings.Repeat("a", 64)
	settings, err := store.settingsFor(root, key)
	if err != nil {
		t.Fatal(err)
	}
	w, err := newWorkspace(store, settings, key)
	if err != nil {
		t.Fatal(err)
	}
	for _, path := range []string{w.batches, w.recovery} {
		if err := privateDirectory(path); err != nil {
			t.Fatal(err)
		}
	}
	return store, settings, w
}

func fileIdentity(value string) string {
	return fmt.Sprintf("f:%x", sha256.Sum256([]byte(value)))
}

func writeFile(t *testing.T, path, value string) {
	t.Helper()
	if err := os.WriteFile(path, []byte(value), 0o600); err != nil {
		t.Fatal(err)
	}
}

func assertFile(t *testing.T, path, want string) {
	t.Helper()
	value, err := os.ReadFile(path)
	if err != nil || string(value) != want {
		t.Fatalf("read %s = %q, %v; want %q", path, value, err, want)
	}
}

func runControl(t *testing.T, w workspace, data string) response {
	t.Helper()
	var output bytes.Buffer
	if err := w.serveControl(strings.NewReader(data), &output); err != nil {
		t.Fatal(err)
	}
	var result response
	if err := json.Unmarshal(output.Bytes(), &result); err != nil {
		t.Fatalf("invalid response %s: %v", &output, err)
	}
	return result
}

func controlOK(t *testing.T, w workspace, data string) response {
	t.Helper()
	result := runControl(t, w, data)
	if result["ok"] != true {
		t.Fatalf("%s failed: %v", data, result)
	}
	return result
}

func TestWritePublicationAndRecovery(t *testing.T) {
	for _, test := range []struct {
		name                  string
		move, cancel, changed bool
	}{
		{name: "replayed commit"},
		{name: "commit after displacement", move: true},
		{name: "cancel after displacement", move: true, cancel: true},
		{name: "independent edit", changed: true},
	} {
		t.Run(test.name, func(t *testing.T) {
			_, _, w := testWorkspace(t)
			id := strings.Repeat("1", 32)
			target := filepath.Join(w.root, "note")
			stage := filepath.Join(w.batches, id, "transfer", "item")
			backup := filepath.Join(w.recovery, id)
			writeFile(t, target, "before")
			prepare := fmt.Sprintf(`{"action":"write","id":%q,"path":"note","before":%q,"after":%q}`,
				id, fileIdentity("before"), fileIdentity("after"))
			controlOK(t, w, prepare)
			writeFile(t, stage, "after")
			assertFile(t, target, "before")

			if test.move {
				if err := renameNew(target, backup); err != nil {
					t.Fatal(err)
				}
			}
			if test.cancel {
				controlOK(t, w, fmt.Sprintf(`{"action":"cancel","id":%q}`, id))
				assertFile(t, target, "before")
				if _, err := os.Stat(filepath.Dir(filepath.Dir(stage))); !os.IsNotExist(err) {
					t.Fatalf("batch remains: %v", err)
				}
				return
			}

			commit := fmt.Sprintf(`{"action":"commit","id":%q}`, id)
			if test.changed {
				writeFile(t, target, "independent edit")
				result := runControl(t, w, commit)
				if result["ok"] != false || !strings.Contains(fmt.Sprint(result["error"]), "destination changed") {
					t.Fatalf("unexpected commit result: %v", result)
				}
				assertFile(t, target, "independent edit")
				return
			}
			controlOK(t, w, commit)
			controlOK(t, w, commit)
			if result := controlOK(t, w, prepare); result["committed"] != true {
				t.Fatalf("unexpected replay response: %v", result)
			}
			assertFile(t, target, "after")
			assertFile(t, backup, "before")
			controlOK(t, w, fmt.Sprintf(`{"action":"finish","id":%q}`, id))
			assertFile(t, backup, "before")
		})
	}
}

func TestFolderReplacementPreservesSubtree(t *testing.T) {
	_, _, w := testWorkspace(t)
	id := strings.Repeat("4", 32)
	target := filepath.Join(w.root, "note")
	if err := os.MkdirAll(filepath.Join(target, "empty"), 0o700); err != nil {
		t.Fatal(err)
	}
	result := controlOK(t, w, `{"action":"inventory"}`)
	entries := result["entries"].(map[string]any)
	empty := fmt.Sprintf("d:%x", sha256.Sum256(nil))
	folder := fmt.Sprintf("d:%x", sha256.Sum256([]byte("empty\x00"+empty+"\n")))
	if len(entries) != 2 || entries["note"] != folder || entries["note/empty"] != empty {
		t.Fatalf("unexpected inventory: %v", entries)
	}
	controlOK(t, w, fmt.Sprintf(`{"action":"write","id":%q,"path":"note","before":%q,"after":%q}`, id, folder, fileIdentity("file")))
	writeFile(t, filepath.Join(w.batches, id, "transfer", "item"), "file")
	controlOK(t, w, fmt.Sprintf(`{"action":"commit","id":%q}`, id))
	assertFile(t, target, "file")
	info, err := os.Stat(filepath.Join(w.recovery, id, "empty"))
	if err != nil || !info.IsDir() {
		t.Fatalf("missing recovered directory: %v", err)
	}
}

func TestReceiverSupportsPythonRecordsAndScopedStages(t *testing.T) {
	store, settings, w := testWorkspace(t)
	key := strings.Repeat("a", 64)
	if os.Geteuid() == 0 {
		t.Skip("the receiver requires a regular Linux user")
	}
	writeFile(t, filepath.Join(store.Config, key+".json"),
		fmt.Sprintf(`{"version": 2, "root": %q, "device": %d, "inode": %d}`, settings.Root, settings.Device, settings.Inode))

	var output bytes.Buffer
	err := Receive(store, key, controlCommand, strings.NewReader(`{"action":"hello"}`), &output, io.Discard)
	want := fmt.Sprintf("{\"ok\":true,\"root\":%q,\"version\":1}\n", w.identity)
	if err != nil || output.String() != want {
		t.Fatalf("hello = %s, %v; want %s", &output, err, want)
	}
	if err := Receive(store, key, "unknown", strings.NewReader(""), &output, io.Discard); err == nil {
		t.Fatal("accepted an unknown SSH command")
	}

	probe, read, remove := strings.Repeat("1", 32), strings.Repeat("2", 32), strings.Repeat("3", 32)
	controlOK(t, w, fmt.Sprintf(`{"action":"probe","id":%q}`, probe))
	writeFile(t, filepath.Join(w.batches, probe, "operation.json"), `{"kind": "probe"}`)
	writeFile(t, filepath.Join(w.batches, probe, "transfer", "item"), probePayload)

	writeFile(t, filepath.Join(w.root, "take"), "phone")
	controlOK(t, w, fmt.Sprintf(`{"action":"read","id":%q,"path":"take","before":%q}`, read, fileIdentity("phone")))
	assertFile(t, filepath.Join(w.batches, read, "transfer", "item"), "phone")
	controlOK(t, w, fmt.Sprintf(`{"action":"remove","id":%q,"path":"take","before":%q}`, remove, fileIdentity("phone")))

	config, err := w.daemonConfig()
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{
		"[stage" + probe + "]\npath = " + filepath.Join(w.batches, probe, "transfer") + "\nread only = no\nwrite only = yes",
		"[stage" + read + "]\npath = " + filepath.Join(w.batches, read, "transfer") + "\nread only = yes\nwrite only = no",
	} {
		if !strings.Contains(config, want) {
			t.Fatalf("missing scoped module settings: %s", config)
		}
	}
	if strings.Contains(config, "[stage"+remove+"]") {
		t.Fatal("remove batch was exposed to rsync")
	}
	controlOK(t, w, fmt.Sprintf(`{"action":"probe_commit","id":%q}`, probe))
	controlOK(t, w, fmt.Sprintf(`{"action":"commit","id":%q}`, remove))
	assertFile(t, filepath.Join(w.recovery, remove), "phone")
	if result := controlOK(t, w, `{"action":"fingerprint","path":"take"}`); result["value"] != nil {
		t.Fatalf("removed item still exists: %v", result)
	}
	past := time.Now().Add(-48 * time.Hour)
	if err := os.Chtimes(filepath.Join(w.batches, probe, "operation.json"), past, past); err != nil {
		t.Fatal(err)
	}
	controlOK(t, w, `{"action":"hello"}`)
	if _, err := os.Stat(filepath.Join(w.batches, probe)); !os.IsNotExist(err) {
		t.Fatalf("expired verification batch remains: %v", err)
	}
}

func TestRejectsUnsafePathsAndInvalidRequests(t *testing.T) {
	_, _, w := testWorkspace(t)
	for _, input := range []string{
		`{"action":"fingerprint","path":"../outside"}`,
		`{"action":"fingerprint","path":"something/.pares-partials"}`,
		`{"action":"write","id":"bad"}`,
		"null",
		strings.Repeat("[", 2000) + strings.Repeat("]", 2000),
		strings.Repeat(" ", maxRequest+1),
	} {
		if result := runControl(t, w, input); result["ok"] != false {
			t.Errorf("expected a request error, got %v", result)
		}
	}
	link := filepath.Join(w.root, "link")
	if err := os.Symlink(w.work, link); err != nil {
		t.Fatal(err)
	}
	if result := runControl(t, w, `{"action":"inventory"}`); result["ok"] != false {
		t.Fatalf("inventory accepted a symlink: %v", result)
	}
	stage := filepath.Join(w.work, "item")
	if err := copySnapshot(link, stage, fileIdentity("anything"), w.device); err == nil {
		t.Fatal("staging accepted a symlink")
	}
	if _, err := os.Lstat(stage); !os.IsNotExist(err) {
		t.Fatalf("unexpected staged file: %v", err)
	}
}

func TestNoClobberKeepsBothFiles(t *testing.T) {
	path := t.TempDir()
	first, second := filepath.Join(path, "first"), filepath.Join(path, "second")
	writeFile(t, first, "first")
	writeFile(t, second, "second")
	if err := renameNew(first, second); !os.IsExist(err) {
		t.Fatalf("rename returned %v, want an existence error", err)
	}
	assertFile(t, first, "first")
	assertFile(t, second, "second")
}

func TestPrivateStorage(t *testing.T) {
	base := t.TempDir()
	path := filepath.Join(base, "permissive")
	if err := os.Mkdir(path, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(path, 0o777); err != nil {
		t.Fatal(err)
	}
	if err := privateDirectory(path); err == nil {
		t.Fatal("accepted a publicly writable private directory")
	}
	root := filepath.Join(path, "workspace")
	if err := os.Mkdir(root, 0o700); err != nil {
		t.Fatal(err)
	}
	info, err := stat(root)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := statePath(root, strings.Repeat("a", 64), uint64(info.Dev)); err == nil {
		t.Fatal("accepted a publicly writable workspace parent without the sticky bit")
	}
	secret := filepath.Join(base, "secret")
	link := filepath.Join(base, "link")
	writeFile(t, secret, "{}")
	if data, _, err := readOwned(secret, true); string(data) != "{}" || err != nil {
		t.Fatalf("private read = %q, %v", data, err)
	}
	if err := os.Symlink(secret, link); err != nil {
		t.Fatal(err)
	}
	if _, _, err := readOwned(link, true); err == nil {
		t.Fatal("followed a symlink")
	}
	if err := os.Chmod(secret, 0o644); err != nil {
		t.Fatal(err)
	}
	if _, _, err := readOwned(secret, true); err == nil {
		t.Fatal("accepted a publicly readable private file")
	}
}

func TestPairStdinStdoutAndValidation(t *testing.T) {
	if os.Geteuid() == 0 {
		t.Skip("pairing requires a regular Linux user")
	}
	store, settings, _ := testWorkspace(t)
	if _, err := store.SelectFolder(settings.Root); err != nil {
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

	session, err := store.CreateTempPairingKey(3 * time.Minute)
	if err != nil {
		t.Fatal(err)
	}
	phoneKey := androidKey(t)
	wantHostKey := androidKey(t)
	reqBytes, _ := json.Marshal(map[string]string{"publicKey": phoneKey})
	var out bytes.Buffer
	if err := pairWithHostKey(store, session.SessionID, bytes.NewReader(reqBytes), &out, func() (string, error) {
		return wantHostKey, nil
	}); err != nil {
		t.Fatalf("pairWithHostKey failed: %v", err)
	}
	var resp struct {
		OK         bool   `json:"ok"`
		HostPubKey string `json:"hostPubKey"`
	}
	if err := json.Unmarshal(out.Bytes(), &resp); err != nil {
		t.Fatalf("invalid stdout JSON: %v", err)
	}
	if !resp.OK || resp.HostPubKey != wantHostKey {
		t.Fatalf("unexpected response: %+v", resp)
	}

	// Unknown or invalid session must fail with identifying error.
	if err := pairWithHostKey(store, "bad-session", strings.NewReader(`{}`), &out, func() (string, error) {
		return wantHostKey, nil
	}); err == nil || !strings.Contains(err.Error(), "bad-session") {
		t.Fatalf("expected invalid session error, got %v", err)
	}
	if err := pairWithHostKey(store, session.SessionID, bytes.NewReader(reqBytes), &out, func() (string, error) {
		return wantHostKey, nil
	}); err == nil || !strings.Contains(err.Error(), session.SessionID) {
		t.Fatalf("expected session error on replay, got %v", err)
	}
}
