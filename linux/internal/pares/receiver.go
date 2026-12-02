package pares

import (
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"time"

	"golang.org/x/sys/unix"
)

const (
	controlCommand = "pares-workspace-v1"
	rsyncCommand   = "rsync --server --daemon ."
	probePayload   = "pares workspace probe v1"
	maxRequest     = 64 * 1024
	maxBatches     = 32
)

var (
	keyID   = regexp.MustCompile(`^[0-9a-f]{64}$`)
	batchID = regexp.MustCompile(`^[0-9a-f]{32}$`)
	itemID  = regexp.MustCompile(`^[fd]:[0-9a-f]{64}$`)
)

type request struct {
	Action string          `json:"action"`
	ID     string          `json:"id"`
	Path   string          `json:"path"`
	Before json.RawMessage `json:"before"`
	After  *string         `json:"after"`
}

type operation struct {
	Kind      string  `json:"kind"`
	Path      string  `json:"path,omitempty"`
	Before    *string `json:"before"`
	After     *string `json:"after"`
	Committed bool    `json:"committed,omitempty"`
}

type workspace struct {
	root, identity, work, batches, recovery string
	device                                  uint64
}

func newWorkspace(store Store, settings Settings, fingerprint string) (workspace, error) {
	info, err := store.validateRoot(settings.Root)
	if err != nil {
		return workspace{}, err
	}
	if uint64(info.Dev) != settings.Device || info.Ino != settings.Inode {
		return workspace{}, errors.New("workspace folder identity changed")
	}
	work, err := statePath(settings.Root, fingerprint, settings.Device)
	if err != nil {
		return workspace{}, err
	}
	return workspace{
		root: settings.Root, identity: fmt.Sprintf("%d:%d", info.Dev, info.Ino),
		device: settings.Device, work: work, batches: filepath.Join(work, "batches"),
		recovery: filepath.Join(work, "recovery"),
	}, nil
}

func Pair(store Store, sessionID string, in io.Reader, out io.Writer) error {
	return pairWithHostKey(store, sessionID, in, out, HostKey)
}

func pairWithHostKey(store Store, sessionID string, in io.Reader, out io.Writer, hostKeyFn func() (string, error)) error {
	if !tempSessionID.MatchString(sessionID) {
		return fmt.Errorf("invalid pairing session %q", sessionID)
	}
	data, err := io.ReadAll(io.LimitReader(in, maxRequest+1))
	if err != nil {
		return err
	}
	if len(data) > maxRequest {
		return errors.New("pairing request is too large")
	}
	var req struct {
		PublicKey string `json:"publicKey"`
	}
	if err := json.Unmarshal(data, &req); err != nil {
		return fmt.Errorf("invalid pairing request: %w", err)
	}
	root := store.SelectedFolder()
	if root == "" {
		return errors.New("no sync folder selected on Linux")
	}
	hostPubKey, err := store.completeTempPairingWithHostKey(sessionID, root, req.PublicKey, hostKeyFn)
	if err != nil {
		return fmt.Errorf("pairing session %s: %w", sessionID, err)
	}
	return json.NewEncoder(out).Encode(response{
		"ok":         true,
		"hostPubKey": hostPubKey,
	})
}

func Receive(store Store, fingerprint, command string, stdin io.Reader, stdout, stderr io.Writer) error {
	if !keyID.MatchString(fingerprint) || (command != controlCommand && command != rsyncCommand) {
		return errors.New("invalid workspace session")
	}
	var settings Settings
	if err := readJSON(filepath.Join(store.Config, fingerprint+".json"), &settings); err != nil {
		return err
	}
	if settings.Version != 2 {
		return errors.New("unsupported workspace settings version")
	}
	w, err := newWorkspace(store, settings, fingerprint)
	if err != nil {
		return err
	}
	return withLock(filepath.Join(w.work, "transfer.lock"), func() error {
		for _, path := range []string{w.batches, w.recovery} {
			if err := privateDirectory(path); err != nil {
				return err
			}
		}
		if command == rsyncCommand {
			return w.daemon(stdin, stdout, stderr)
		}
		return w.serveControl(stdin, stdout)
	})
}

type response map[string]any

func (w workspace) serveControl(stdin io.Reader, stdout io.Writer) error {
	result, err := w.readControl(stdin)
	if err != nil {
		result = response{"ok": false, "error": err.Error()}
	} else {
		if result == nil {
			result = make(response)
		}
		result["ok"] = true
	}
	return json.NewEncoder(stdout).Encode(result)
}

func (w workspace) readControl(stdin io.Reader) (response, error) {
	data, err := io.ReadAll(io.LimitReader(stdin, maxRequest+1))
	if err != nil {
		return nil, err
	}
	if len(data) > maxRequest {
		return nil, errors.New("workspace command exceeds the request limit")
	}
	var req request
	if err := json.Unmarshal(data, &req); err != nil {
		return nil, err
	}
	return w.control(req)
}

// batch holds the paths that belong to one transfer staged under the workspace.
type batch struct {
	path    string
	details string
	stage   string
	backup  string
}

func (w workspace) newBatch(id string) (batch, error) {
	if !batchID.MatchString(id) {
		return batch{}, errors.New("invalid operation ID")
	}
	path := filepath.Join(w.batches, id)
	return batch{
		path:    path,
		details: filepath.Join(path, "operation.json"),
		stage:   filepath.Join(path, "transfer", "item"),
		backup:  filepath.Join(w.recovery, id),
	}, nil
}

func (w workspace) control(req request) (response, error) {
	switch req.Action {
	case "hello":
		if err := w.prune(); err != nil {
			return nil, err
		}
		if err := checkPublication(w.work); err != nil {
			return nil, err
		}
		return response{"version": 1, "root": w.identity}, nil
	case "inventory":
		items, err := inventory(w.root, w.device)
		delete(items, "")
		return response{"root": w.identity, "entries": items}, err
	case "fingerprint":
		path, err := pathUnder(w.root, req.Path, w.device)
		if err != nil {
			return nil, err
		}
		value, err := observed(path, w.device)
		return response{"root": w.identity, "value": nullable(value)}, err
	}

	b, err := w.newBatch(req.ID)
	if err != nil {
		return nil, err
	}

	switch req.Action {
	case "probe":
		if err := w.checkCapacity(b.path, false); err != nil {
			return nil, err
		}
		if err := privateDirectory(filepath.Dir(b.stage)); err != nil {
			return nil, err
		}
		return nil, save(b.details, operation{Kind: "probe"})
	case "read", "write", "remove":
		return w.prepare(req, b)
	case "finish", "cancel":
		return nil, w.finishBatch(req.Action, b)
	case "probe_commit", "commit":
		var record operation
		if err := readJSON(b.details, &record); err != nil {
			return nil, err
		}
		if req.Action == "commit" {
			return w.commit(record, b)
		}

		isProbe := record.Kind == "probe" && record.Path == ""
		hasFingerprints := record.Before != nil || record.After != nil
		if !isProbe || hasFingerprints || record.Committed {
			return nil, errors.New("invalid verification batch")
		}
		expected := fmt.Sprintf("f:%x", sha256.Sum256([]byte(probePayload)))
		if err := expect(b.stage, expected, w.device, "workspace probe payload did not verify"); err != nil {
			return nil, err
		}
		return nil, save(b.details, operation{Kind: "read"})
	default:
		return nil, errors.New("unsupported workspace operation")
	}
}

func (w workspace) finishBatch(action string, b batch) error {
	var record operation
	err := readJSON(b.details, &record)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}

	canFinish := record.Committed || record.Kind == "read" || record.Kind == "probe"
	if action == "finish" && !canFinish {
		return errors.New("operation still needs recovery")
	}
	mutatesWorkspace := record.Kind == "write" || record.Kind == "remove"
	needsRecovery := mutatesWorkspace && !record.Committed
	if action == "cancel" && needsRecovery {
		target, err := pathUnder(w.root, record.Path, w.device)
		if err != nil {
			return err
		}
		_, err = stat(b.backup)
		switch {
		case err == nil:
			if err := restoreBackup(b.backup, target, w.device); err != nil {
				return err
			}
		case !errors.Is(err, os.ErrNotExist):
			return err
		}
	}
	return w.removeBatch(b.path)
}

func nullable(value string) *string {
	if value == "" {
		return nil
	}
	return &value
}

func fingerprint(value *string) string {
	if value == nil {
		return ""
	}
	return *value
}

func validIdentity(value *string, optional bool) bool {
	if value == nil {
		return optional
	}
	return itemID.MatchString(*value)
}

func (w workspace) removeBatch(path string) error {
	if err := os.RemoveAll(path); err != nil {
		return err
	}
	return syncDirectory(w.batches)
}

// validatePrepare checks the item fingerprints shared by read, write, and
// remove requests before any filesystem work happens.
func validatePrepare(req request) (*string, error) {
	var before *string
	if err := json.Unmarshal(req.Before, &before); err != nil {
		return nil, errors.New("invalid item fingerprint")
	}
	isWrite := req.Action == "write"
	beforeValid := validIdentity(before, isWrite)
	afterValid := validIdentity(req.After, !isWrite)
	if !beforeValid || !afterValid {
		return nil, errors.New("invalid item fingerprint")
	}
	if !isWrite && req.After != nil {
		return nil, errors.New("this operation does not accept a replacement")
	}
	return before, nil
}

func (w workspace) prepare(req request, b batch) (response, error) {
	before, err := validatePrepare(req)
	if err != nil {
		return nil, err
	}
	target, err := pathUnder(w.root, req.Path, w.device)
	if err != nil {
		return nil, err
	}
	record := operation{Kind: req.Action, Path: req.Path, Before: before, After: req.After}
	var saved operation
	if err := readJSON(b.details, &saved); err == nil {
		if saved.Kind != record.Kind || saved.Path != record.Path ||
			fingerprint(saved.Before) != fingerprint(before) || fingerprint(saved.After) != fingerprint(req.After) {
			return nil, errors.New("operation parameters changed")
		}
		return response{"committed": saved.Committed}, nil
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	if err := w.checkCapacity(b.path, true); err != nil {
		return nil, err
	}
	if err := expect(target, fingerprint(before), w.device, "workspace item changed; review it again"); err != nil {
		return nil, err
	}
	var fs unix.Statfs_t
	if err := unix.Statfs(w.work, &fs); err != nil {
		return nil, err
	}
	if uint64(fs.Bavail)*uint64(fs.Bsize) < 50*1024*1024 {
		return nil, errors.New("insufficient workspace storage")
	}
	if err := privateDirectory(filepath.Dir(b.stage)); err != nil {
		return nil, err
	}
	if req.Action == "read" {
		staged, err := observed(b.stage, w.device)
		if err != nil {
			return nil, err
		}
		if staged != fingerprint(before) {
			if err := os.RemoveAll(b.stage); err != nil {
				return nil, err
			}
			if err := copySnapshot(target, b.stage, fingerprint(before), w.device); err != nil {
				return nil, err
			}
		}
	}
	return nil, save(b.details, record)
}

func (w workspace) checkCapacity(path string, allowExisting bool) error {
	if _, err := stat(path); err == nil {
		if allowExisting {
			return nil
		}
		return errors.New("could not prepare verification")
	} else if !errors.Is(err, os.ErrNotExist) {
		return err
	}
	entries, err := os.ReadDir(w.batches)
	if err != nil {
		return err
	}
	if len(entries) >= maxBatches {
		return errors.New("too many pending transfers")
	}
	return nil
}

func (w workspace) commit(record operation, b batch) (response, error) {
	if record.Kind != "write" && record.Kind != "remove" {
		return nil, errors.New("read stages cannot publish")
	}
	target, err := pathUnder(w.root, record.Path, w.device)
	if err != nil {
		return nil, err
	}
	before, after := fingerprint(record.Before), fingerprint(record.After)
	if !record.Committed {
		if before != "" {
			if err := save(b.backup+".json", record); err != nil {
				return nil, err
			}
		}
		plan := publicationPlan{
			target:      target,
			stage:       b.stage,
			backup:      b.backup,
			before:      before,
			replacement: after,
			device:      w.device,
		}
		if err := plan.publish(); err != nil {
			return nil, err
		}
		record.Committed = true
		if err := save(b.details, record); err != nil {
			return nil, err
		}
	}
	return response{"committed": true}, expect(target, after, w.device, "the published path changed")
}

func (w workspace) prune() error {
	batches, err := os.ReadDir(w.batches)
	if err != nil {
		return err
	}
	for _, batch := range batches {
		if !batchID.MatchString(batch.Name()) || !batch.IsDir() {
			continue
		}
		path := filepath.Join(w.batches, batch.Name())
		details := filepath.Join(path, "operation.json")
		info, err := os.Lstat(details)
		if errors.Is(err, os.ErrNotExist) {
			continue
		}
		if err != nil {
			return err
		}
		if time.Since(info.ModTime()) <= 24*time.Hour {
			continue
		}
		var record operation
		if err := readJSON(details, &record); err != nil {
			return err
		}
		if record.Kind == "read" || record.Kind == "probe" || record.Committed {
			if err := w.removeBatch(path); err != nil {
				return err
			}
		}
	}
	return nil
}

func (w workspace) daemonConfig() (string, error) {
	var config strings.Builder
	config.WriteString("use chroot = no\nlist = no\nmunge symlinks = yes\ntimeout = 120\n")
	batches, err := os.ReadDir(w.batches)
	if err != nil {
		return "", err
	}
	for _, batch := range batches {
		if !batchID.MatchString(batch.Name()) || !batch.IsDir() {
			continue
		}
		path := filepath.Join(w.batches, batch.Name())
		var record operation
		err := readJSON(filepath.Join(path, "operation.json"), &record)
		if errors.Is(err, os.ErrNotExist) {
			continue
		}
		if err != nil {
			return "", err
		}
		if record.Committed || (record.Kind != "read" && record.Kind != "write" && record.Kind != "probe") {
			continue
		}
		transfer := filepath.Join(path, "transfer")
		if err := privateDirectory(transfer); err != nil {
			return "", err
		}
		readOnly, writeOnly := "no", "yes"
		if record.Kind == "read" {
			readOnly, writeOnly = "yes", "no"
		}
		fmt.Fprintf(&config, "[stage%s]\npath = %s\nread only = %s\nwrite only = %s\n", batch.Name(), transfer, readOnly, writeOnly)
		config.WriteString("refuse options = delete* remove* inplace append* links hard-links devices specials " +
			"copy-links copy-dirlinks keep-dirlinks perms owner group acls xattrs chmod backup* " +
			"temp-dir *-dest delay-updates delay-symlinks write-devices copy-devices log-file files-from early-input\n")
	}
	return config.String(), nil
}

func (w workspace) daemon(stdin io.Reader, stdout, stderr io.Writer) error {
	config, err := w.daemonConfig()
	if err != nil {
		return err
	}
	file, err := os.CreateTemp(w.work, "rsync-*.conf")
	if err != nil {
		return err
	}
	// Preserve the rsync exit status if removing its temporary config fails.
	defer func() { _ = os.Remove(file.Name()) }()
	_, err = io.WriteString(file, config)
	if err := errors.Join(err, file.Close()); err != nil {
		return err
	}
	rsync, err := exec.LookPath("rsync")
	if err != nil {
		return errors.New("rsync is not installed")
	}
	cmd := exec.Command(rsync, "--server", "--daemon", "--config="+file.Name(), ".")
	cmd.Env = []string{"PATH=/usr/bin:/bin", "LANG=C.UTF-8"}
	cmd.Stdin, cmd.Stdout, cmd.Stderr = stdin, stdout, stderr
	return cmd.Run()
}
