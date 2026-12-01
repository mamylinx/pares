package pares

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"

	"golang.org/x/sys/unix"
)

var (
	publicKey   = regexp.MustCompile(`^ssh-ed25519 ([A-Za-z0-9+/=]+)(?: [^\r\n]*)?$`)
	managedLine = regexp.MustCompile(`^restrict,command="[^\r\n]+" ssh-ed25519 ([A-Za-z0-9+/=]+) pares-managed-([0-9a-f]{64})$`)
)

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

func forcedEntry(receiver, token, fingerprint string) (string, error) {
	if !filepath.IsAbs(receiver) || strings.ContainsAny(receiver, "\r\n") {
		return "", errors.New("unsupported receiver installation path")
	}
	shellPath := "'" + strings.ReplaceAll(receiver, "'", "'\"'\"'") + "'"
	// Keep the same form as Python's shell quoting for already installed keys.
	if regexp.MustCompile(`^[a-zA-Z0-9_@%+=:,./-]+$`).MatchString(receiver) {
		shellPath = receiver
	}
	command := strings.NewReplacer(`\`, `\\`, `"`, `\"`).Replace(shellPath + " " + fingerprint)
	return fmt.Sprintf(`restrict,command="%s" ssh-ed25519 %s pares-managed-%s`, command, token, fingerprint), nil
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
	err = s.withKeyLock(func() error {
		if err := privateDirectory(s.Config); err != nil {
			return err
		}
		settings, err := s.settingsFor(root, fingerprint)
		if err != nil {
			return err
		}
		config := filepath.Join(s.Config, fingerprint+".json")
		var existing Settings
		err = readJSON(config, &existing)
		create := errors.Is(err, os.ErrNotExist)
		if err != nil && !create {
			return err
		}
		if !create && existing != settings {
			return errors.New("generate a new phone key to switch sync folders")
		}
		old, info, err := s.readAuthorized()
		if err != nil {
			return err
		}
		updated, err := addAuthorized(old, entry, token, fingerprint)
		if err != nil {
			return err
		}
		if create {
			if err := save(config, settings); err != nil {
				return err
			}
		}
		if err := s.writeAuthorized(old, updated, info); err != nil {
			if create {
				return errors.Join(err, os.Remove(config))
			}
			return err
		}
		return nil
	})
	return fingerprint, err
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
