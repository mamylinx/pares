package pares

import (
	"bytes"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"

	"golang.org/x/sys/unix"
)

var (
	publicKey     = regexp.MustCompile(`^ssh-ed25519 ([A-Za-z0-9+/=]+)(?: [^\r\n]*)?$`)
	managedLine   = regexp.MustCompile(`^restrict,command="[^\r\n]+" ssh-ed25519 ([A-Za-z0-9+/=]+) pares-managed-([0-9a-f]{64})$`)
	tempSessionID = regexp.MustCompile(`^[0-9a-f]{32}$`)
)

type TempPairingSession struct {
	SessionID  string
	PrivateKey ed25519.PrivateKey
	ExpiresAt  time.Time
}

type tempPairingRecord struct {
	ExpiresAt int64 `json:"expiresAt"`
}

func parseKey(value string) (token, fingerprint string, err error) {
	match := publicKey.FindStringSubmatch(strings.TrimSpace(value))
	if match == nil {
		return "", "", errors.New("paste one Ed25519 public key from Android")
	}
	token = match[1]
	raw, err := base64.StdEncoding.Strict().DecodeString(token)
	if err != nil || len(raw) != 51 || string(raw[:19]) != "\x00\x00\x00\x0bssh-ed25519\x00\x00\x00\x20" ||
		base64.StdEncoding.EncodeToString(raw) != token {
		return "", "", errors.New("invalid Ed25519 public key")
	}
	return token, fmt.Sprintf("%x", sha256.Sum256(raw)), nil
}

func managedFingerprint(line []byte) string {
	match := managedLine.FindSubmatch(bytes.TrimRight(line, "\r\n"))
	if match != nil {
		_, fingerprint, err := parseKey("ssh-ed25519 " + string(match[1]))
		if err == nil && fingerprint == string(match[2]) {
			return fingerprint
		}
	}
	return ""
}

func (s Store) readAuthorized() ([]byte, *unix.Stat_t, error) {
	data, info, err := readOwned(s.Authorized, false)
	if errors.Is(err, os.ErrNotExist) {
		return nil, nil, nil
	}
	return data, info, err
}

func (s Store) ManagedKeys() ([]string, error) {
	data, _, err := s.readAuthorized()
	if err != nil {
		return nil, err
	}
	var fingerprints []string
	for line := range bytes.SplitSeq(data, []byte("\n")) {
		if fingerprint := managedFingerprint(line); fingerprint != "" {
			fingerprints = append(fingerprints, fingerprint)
		}
	}
	return fingerprints, nil
}

func (s Store) withKeyLock(run func() error) error {
	if os.Geteuid() == 0 {
		return errors.New("run Pares Setup as your regular Linux user")
	}
	path := filepath.Dir(s.Authorized)
	if err := privateDirectory(path); err != nil {
		return err
	}
	return withLock(filepath.Join(path, ".pares.lock"), run)
}

func (s Store) writeAuthorized(old, new []byte, info *unix.Stat_t) error {
	if bytes.Equal(old, new) {
		return nil
	}
	mode := os.FileMode(0o600)
	if info != nil {
		mode = os.FileMode(info.Mode & 0o777)
	}
	return atomicWrite(s.Authorized, new, mode, func() error {
		data, current, err := s.readAuthorized()
		if err != nil {
			return err
		}
		if !sameContents(old, data, info, current) {
			return errors.New("authorized_keys changed during setup; retry the operation")
		}
		return nil
	})
}

func forcedCommandEntry(receiver, args, token, comment string) (string, error) {
	if !filepath.IsAbs(receiver) || strings.ContainsAny(receiver, "\r\n") {
		return "", errors.New("unsupported receiver installation path")
	}
	shellPath := "'" + strings.ReplaceAll(receiver, "'", "'\"'\"'") + "'"
	// Keep the same form as Python's shell quoting for already installed keys.
	if regexp.MustCompile(`^[a-zA-Z0-9_@%+=:,./-]+$`).MatchString(receiver) {
		shellPath = receiver
	}
	command := strings.NewReplacer(`\`, `\\`, `"`, `\"`).Replace(shellPath + " " + args)
	return fmt.Sprintf(`restrict,command="%s" ssh-ed25519 %s %s`, command, token, comment), nil
}

func forcedEntry(receiver, token, fingerprint string) (string, error) {
	return forcedCommandEntry(receiver, fingerprint, token, "pares-managed-"+fingerprint)
}

func addAuthorized(data []byte, entry, token, fingerprint string) ([]byte, error) {
	installed := make(map[string]bool)
	found := false
	for line := range bytes.SplitSeq(data, []byte("\n")) {
		if id := managedFingerprint(line); id != "" {
			installed[id] = true
		}
		if bytes.HasPrefix(bytes.TrimSpace(line), []byte("#")) {
			continue
		}
		for field := range bytes.FieldsSeq(line) {
			if string(field) != token {
				continue
			}
			if strings.TrimSuffix(string(line), "\r") != entry {
				return nil, errors.New("this key already appears in authorized_keys with different settings")
			}
			found = true
		}
	}
	if !installed[fingerprint] && len(installed) >= 2 {
		return nil, errors.New("remove a retired or canceled phone key before adding another")
	}
	if found {
		return data, nil
	}
	updated := bytes.Clone(data)
	if len(updated) > 0 && updated[len(updated)-1] != '\n' {
		updated = append(updated, '\n')
	}
	return append(updated, entry+"\n"...), nil
}

func (s Store) InstallKey(root, value string) (string, error) {
	var fingerprint string
	err := s.withKeyLock(func() error {
		var err error
		fingerprint, err = s.installKeyLocked(root, value)
		return err
	})
	return fingerprint, err
}

func (s Store) installKeyLocked(root, value string) (string, error) {
	token, fingerprint, err := parseKey(value)
	if err != nil {
		return "", err
	}
	entry, err := forcedEntry(s.Receiver, token, fingerprint)
	if err != nil {
		return "", err
	}
	if info, err := os.Stat(s.Receiver); err != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0o111 == 0 {
		return "", errors.New("the Pares receiver executable is missing")
	}
	if err := privateDirectory(s.Config); err != nil {
		return "", err
	}
	settings, err := s.settingsFor(root, fingerprint)
	if err != nil {
		return "", err
	}
	config := filepath.Join(s.Config, fingerprint+".json")
	var existing Settings
	err = readJSON(config, &existing)
	create := errors.Is(err, os.ErrNotExist)
	if err != nil && !create {
		return "", err
	}
	if !create && existing != settings {
		return "", errors.New("generate a new phone key to switch sync folders")
	}
	old, info, err := s.readAuthorized()
	if err != nil {
		return "", err
	}
	updated, err := addAuthorized(old, entry, token, fingerprint)
	if err != nil {
		return "", err
	}
	if create {
		if err := save(config, settings); err != nil {
			return "", err
		}
	}
	if err := s.writeAuthorized(old, updated, info); err != nil {
		if create {
			return "", errors.Join(err, os.Remove(config))
		}
		return "", err
	}
	return fingerprint, nil
}

func tempComment(sessionID string) string {
	return "pares-temp-" + sessionID
}

func hasTempLine(data []byte, sessionID string) bool {
	suffix := []byte(" " + tempComment(sessionID))
	for line := range bytes.SplitSeq(data, []byte("\n")) {
		if bytes.HasSuffix(bytes.TrimRight(line, "\r"), suffix) {
			return true
		}
	}
	return false
}

func stripTempLine(data []byte, sessionID string) []byte {
	suffix := []byte(" " + tempComment(sessionID))
	var updated []byte
	for line := range bytes.SplitAfterSeq(data, []byte("\n")) {
		if !bytes.HasSuffix(bytes.TrimRight(line, "\r\n"), suffix) {
			updated = append(updated, line...)
		}
	}
	return updated
}

func (s Store) tempRecordPath(sessionID string) string {
	return filepath.Join(s.Config, "temp-pairing-"+sessionID+".json")
}

// CreateTempPairingKey generates a single-use Ed25519 keypair restricted to
// `pares-receiver --pair <sessionId>` and writes it to authorized_keys.
func (s Store) CreateTempPairingKey(ttl time.Duration) (TempPairingSession, error) {
	if ttl <= 0 {
		return TempPairingSession{}, errors.New("temporary pairing TTL must be positive")
	}
	if info, err := os.Stat(s.Receiver); err != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0o111 == 0 {
		return TempPairingSession{}, errors.New("the Pares receiver executable is missing")
	}
	var idBytes [16]byte
	if _, err := rand.Read(idBytes[:]); err != nil {
		return TempPairingSession{}, err
	}
	sessionID := hex.EncodeToString(idBytes[:])
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return TempPairingSession{}, err
	}
	wirePub := append([]byte("\x00\x00\x00\x0bssh-ed25519\x00\x00\x00\x20"), pub...)
	token := base64.StdEncoding.EncodeToString(wirePub)
	entry, err := forcedCommandEntry(s.Receiver, "--pair "+sessionID, token, tempComment(sessionID))
	if err != nil {
		return TempPairingSession{}, err
	}
	expiresAt := time.Now().Add(ttl)

	err = s.withKeyLock(func() error {
		if err := privateDirectory(s.Config); err != nil {
			return err
		}
		recordPath := s.tempRecordPath(sessionID)
		if err := save(recordPath, tempPairingRecord{ExpiresAt: expiresAt.Unix()}); err != nil {
			return err
		}
		old, info, err := s.readAuthorized()
		if err != nil {
			return errors.Join(err, os.Remove(recordPath))
		}
		updated := bytes.Clone(old)
		if len(updated) > 0 && updated[len(updated)-1] != '\n' {
			updated = append(updated, '\n')
		}
		updated = append(updated, entry+"\n"...)
		if err := s.writeAuthorized(old, updated, info); err != nil {
			return errors.Join(err, os.Remove(recordPath))
		}
		return nil
	})
	if err != nil {
		return TempPairingSession{}, err
	}
	return TempPairingSession{
		SessionID:  sessionID,
		PrivateKey: priv,
		ExpiresAt:  expiresAt,
	}, nil
}

// HasTempPairingKey reports whether the temporary pairing key for sessionID is still present.
func (s Store) HasTempPairingKey(sessionID string) (bool, error) {
	if !tempSessionID.MatchString(sessionID) {
		return false, errors.New("invalid pairing session")
	}
	var found bool
	err := s.withKeyLock(func() error {
		data, _, err := s.readAuthorized()
		if err != nil {
			return err
		}
		found = hasTempLine(data, sessionID)
		return nil
	})
	return found, err
}

// RemoveTempPairingKey deletes the temporary pairing key and sidecar expiry record.
func (s Store) RemoveTempPairingKey(sessionID string) error {
	if !tempSessionID.MatchString(sessionID) {
		return errors.New("invalid pairing session")
	}
	return s.withKeyLock(func() error {
		old, info, err := s.readAuthorized()
		if err != nil {
			return err
		}
		updated := stripTempLine(old, sessionID)
		if err := s.writeAuthorized(old, updated, info); err != nil {
			return err
		}
		err = os.Remove(s.tempRecordPath(sessionID))
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		return err
	})
}

// CompleteTempPairing validates the temporary session, installs permanentPubKey,
// removes the temporary key atomically, and returns the host public key.
func (s Store) CompleteTempPairing(sessionID, root, permanentPubKey string) (string, error) {
	return s.completeTempPairingWithHostKey(sessionID, root, permanentPubKey, HostKey)
}

func (s Store) completeTempPairingWithHostKey(sessionID, root, permanentPubKey string, hostKeyFn func() (string, error)) (string, error) {
	if !tempSessionID.MatchString(sessionID) {
		return "", errors.New("invalid pairing session")
	}
	var hostKey string
	err := s.withKeyLock(func() error {
		recordPath := s.tempRecordPath(sessionID)
		var record tempPairingRecord
		if err := readJSON(recordPath, &record); err != nil {
			if errors.Is(err, os.ErrNotExist) {
				return errors.New("pairing session expired or already used")
			}
			return err
		}
		old, info, err := s.readAuthorized()
		if err != nil {
			return err
		}
		if !hasTempLine(old, sessionID) {
			_ = os.Remove(recordPath)
			return errors.New("pairing session expired or already used")
		}
		if time.Now().Unix() > record.ExpiresAt {
			updated := stripTempLine(old, sessionID)
			_ = s.writeAuthorized(old, updated, info)
			_ = os.Remove(recordPath)
			return errors.New("pairing session expired")
		}
		hk, err := hostKeyFn()
		if err != nil {
			return err
		}
		if _, err := s.installKeyLocked(root, permanentPubKey); err != nil {
			return err
		}
		afterInstall, afterInfo, err := s.readAuthorized()
		if err != nil {
			return err
		}
		cleaned := stripTempLine(afterInstall, sessionID)
		if err := s.writeAuthorized(afterInstall, cleaned, afterInfo); err != nil {
			return err
		}
		if err := os.Remove(recordPath); err != nil && !errors.Is(err, os.ErrNotExist) {
			return err
		}
		hostKey = hk
		return nil
	})
	return hostKey, err
}

func (s Store) RemoveKey(fingerprint string) error {
	if !keyID.MatchString(fingerprint) {
		return errors.New("select a managed key")
	}
	return s.withKeyLock(func() error {
		old, info, err := s.readAuthorized()
		if err != nil {
			return err
		}
		var updated []byte
		for line := range bytes.SplitAfterSeq(old, []byte("\n")) {
			if managedFingerprint(line) != fingerprint {
				updated = append(updated, line...)
			}
		}
		if err := s.writeAuthorized(old, updated, info); err != nil {
			return err
		}
		err = os.Remove(filepath.Join(s.Config, fingerprint+".json"))
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		return err
	})
}
