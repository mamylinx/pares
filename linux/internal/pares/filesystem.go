package pares

import (
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"unicode/utf8"

	"golang.org/x/sys/unix"
)

// Inventory limits are part of the workspace protocol, so the Android client
// enforces the same values in WorkspaceFilesystem.kt.
const (
	maxInventoryDepth   = 64
	maxInventoryEntries = 10_000
)

type Settings struct {
	Version int    `json:"version"`
	Root    string `json:"root"`
	Device  uint64 `json:"device"`
	Inode   uint64 `json:"inode"`
}

func within(path, parent string) bool {
	rel, err := filepath.Rel(parent, path)
	return err == nil && rel != ".." && !strings.HasPrefix(rel, "../")
}

// resolveExisting also handles protected paths that have not been created yet.
func resolveExisting(path string) string {
	resolved, err := filepath.EvalSymlinks(path)
	if err == nil {
		return resolved
	}
	parent := filepath.Dir(path)
	if parent == path {
		return path
	}
	return filepath.Join(resolveExisting(parent), filepath.Base(path))
}

func (s Store) validateRoot(root string) (unix.Stat_t, error) {
	canonical, err := filepath.EvalSymlinks(root)
	if err != nil {
		return unix.Stat_t{}, err
	}
	if !filepath.IsAbs(root) || canonical != root {
		return unix.Stat_t{}, errors.New("choose the actual sync directory")
	}
	if root == "/" || root == resolveExisting(s.Home) {
		return unix.Stat_t{}, errors.New("choose a dedicated sync directory")
	}
	if !utf8.ValidString(root) || strings.TrimSpace(root) != root ||
		strings.ContainsAny(root, "%\\") || strings.ContainsFunc(root, func(r rune) bool { return r < 32 }) {
		return unix.Stat_t{}, errors.New("unsupported sync directory name")
	}
	for _, path := range []string{filepath.Dir(s.Authorized), s.Config, filepath.Dir(s.Receiver)} {
		if within(root, resolveExisting(path)) {
			return unix.Stat_t{}, errors.New("choose a folder outside the Pares installation and SSH settings")
		}
	}
	info, err := stat(root)
	if err != nil {
		return info, err
	}
	return info, validateDirectory(root, info)
}

func (s Store) settingsFor(root, fingerprint string) (Settings, error) {
	canonical, err := filepath.EvalSymlinks(root)
	if err != nil {
		return Settings{}, err
	}
	info, err := s.validateRoot(canonical)
	if err != nil {
		return Settings{}, err
	}
	files, err := os.ReadDir(s.Config)
	if err != nil {
		return Settings{}, err
	}
	for _, file := range files {
		name := file.Name()
		if filepath.Ext(name) != ".json" || name == fingerprint+".json" {
			continue
		}
		var other Settings
		if err := readJSON(filepath.Join(s.Config, name), &other); err != nil {
			return Settings{}, err
		}
		if other.Root != "" && other.Root != canonical && (within(canonical, other.Root) || within(other.Root, canonical)) {
			return Settings{}, errors.New("choose a folder outside other managed sync roots")
		}
	}
	return Settings{Version: 2, Root: canonical, Device: uint64(info.Dev), Inode: info.Ino}, nil
}

func validComponent(name string) bool {
	if name == "" || name == "." || name == ".." || name == ".pares-partials" || len(name) > 255 || !utf8.ValidString(name) {
		return false
	}
	return !strings.HasSuffix(name, " ") && !strings.HasSuffix(name, ".") &&
		!strings.ContainsAny(name, `/\:*?"<>|`) && !strings.ContainsFunc(name, func(r rune) bool { return r < 32 })
}

func pathUnder(root, path string, device uint64) (string, error) {
	parts := strings.Split(path, "/")
	if len(path) > 4096 {
		return "", errors.New("invalid relative path")
	}
	for i, part := range parts {
		if !validComponent(part) {
			return "", errors.New("a file has a name unsupported by shared-folder sync")
		}
		root = filepath.Join(root, part)
		if i == len(parts)-1 {
			break
		}
		info, err := stat(root)
		if err != nil {
			return "", err
		}
		if err := validateDirectory(root, info); err != nil {
			return "", err
		}
		if uint64(info.Dev) != device {
			return "", errors.New("the path crosses a filesystem boundary")
		}
	}
	return root, nil
}

func statePath(root, fingerprint string, device uint64) (string, error) {
	parent, err := stat(filepath.Dir(root))
	if err != nil {
		return "", err
	}
	if parent.Mode&unix.S_IFMT != unix.S_IFDIR || (parent.Mode&0o002 != 0 && parent.Mode&unix.S_ISVTX == 0) {
		return "", errors.New("workspace parent must be a directory without public write access or have the sticky bit set")
	}
	path := filepath.Join(filepath.Dir(root), ".pares-"+fingerprint)
	if err := privateDirectory(path); err != nil {
		return "", err
	}
	info, err := stat(path)
	if err != nil {
		return "", err
	}
	if uint64(info.Dev) != device {
		return "", errors.New("recovery must be on the workspace filesystem")
	}
	return path, nil
}

func openRegular(path string, before unix.Stat_t) (*os.File, error) {
	file, err := openFile(path, unix.O_RDONLY|unix.O_NONBLOCK, 0)
	if err != nil {
		return nil, err
	}
	var current unix.Stat_t
	if err := unix.Fstat(int(file.Fd()), &current); err != nil {
		_ = file.Close()
		return nil, err
	}
	if current.Mode&unix.S_IFMT != unix.S_IFREG || current.Nlink != 1 || !sameFile(&current, &before) {
		_ = file.Close()
		return nil, errors.New("a file changed while it was being read")
	}
	return file, nil
}

func hashFile(path string, before unix.Stat_t) (string, error) {
	file, err := openRegular(path, before)
	if err != nil {
		return "", err
	}
	defer func() { _ = file.Close() }()
	digest := sha256.New()
	if _, err := io.Copy(digest, file); err != nil {
		return "", err
	}
	var after unix.Stat_t
	if err := unix.Fstat(int(file.Fd()), &after); err != nil {
		return "", err
	}
	if !sameFile(&before, &after) || after.Nlink != 1 {
		return "", errors.New("a file changed during inventory")
	}
	return fmt.Sprintf("f:%x", digest.Sum(nil)), nil
}

func inventory(root string, device uint64) (map[string]string, error) {
	results := make(map[string]string)
	count := 0
	var visit func(string, string, int) (string, error)
	visit = func(path, name string, depth int) (string, error) {
		count++
		if depth > maxInventoryDepth || count > maxInventoryEntries {
			return "", errors.New("the sync tree exceeds the inventory limit")
		}
		info, err := stat(path)
		if err != nil {
			return "", err
		}
		if uint64(info.Dev) != device {
			return "", errors.New("the sync tree crosses a filesystem boundary")
		}
		var identity string
		switch {
		case info.Mode&unix.S_IFMT == unix.S_IFREG && info.Nlink == 1:
			identity, err = hashFile(path, info)
			if err != nil {
				return "", err
			}
		case info.Mode&unix.S_IFMT == unix.S_IFDIR:
			if err := validateDirectory(path, info); err != nil {
				return "", err
			}
			children, err := os.ReadDir(path)
			if err != nil {
				return "", err
			}
			digest := sha256.New()
			for _, child := range children {
				label := child.Name()
				if !validComponent(label) {
					return "", errors.New("a file has a name unsupported by shared-folder sync")
				}
				childID, err := visit(filepath.Join(path, label), filepath.Join(name, label), depth+1)
				if err != nil {
					return "", err
				}
				// hash.Hash.Write never returns an error.
				_, _ = fmt.Fprintf(digest, "%s\x00%s\n", label, childID)
			}
			after, err := stat(path)
			if err != nil {
				return "", err
			}
			if !sameFile(&info, &after) {
				return "", errors.New("a directory changed during inventory")
			}
			identity = fmt.Sprintf("d:%x", digest.Sum(nil))
		default:
			return "", errors.New("only ordinary files and directories can be synchronized")
		}
		results[name] = identity
		return identity, nil
	}
	_, err := visit(root, "", 0)
	return results, err
}

// The empty string represents an absent path. Real fingerprints always have a prefix.
func observed(path string, device uint64) (string, error) {
	if _, err := stat(path); errors.Is(err, os.ErrNotExist) {
		return "", nil
	} else if err != nil {
		return "", err
	}
	entries, err := inventory(path, device)
	return entries[""], err
}

func renameNew(source, destination string) error {
	if err := unix.Renameat2(unix.AT_FDCWD, source, unix.AT_FDCWD, destination, unix.RENAME_NOREPLACE); err != nil {
		return &os.LinkError{Op: "rename", Old: source, New: destination, Err: err}
	}
	if err := syncDirectory(filepath.Dir(source)); err != nil {
		return err
	}
	if filepath.Dir(source) != filepath.Dir(destination) {
		return syncDirectory(filepath.Dir(destination))
	}
	return nil
}

func checkPublication(work string) error {
	path, err := os.MkdirTemp(work, "check-")
	if err != nil {
		return err
	}
	defer func() { _ = os.RemoveAll(path) }()
	first := filepath.Join(path, "first")
	second := filepath.Join(path, "second")
	if err := os.WriteFile(first, []byte("first"), 0o600); err != nil {
		return err
	}
	if err := os.WriteFile(second, []byte("second"), 0o600); err != nil {
		return err
	}
	if err := renameNew(first, second); !errors.Is(err, os.ErrExist) {
		if err != nil {
			return err
		}
		return errors.New("filesystem cannot prevent replacement of an occupied path")
	}
	for name, expected := range map[string]string{first: "first", second: "second"} {
		data, err := os.ReadFile(name)
		if err != nil {
			return err
		}
		if string(data) != expected {
			return errors.New("filesystem changed the publication probe unexpectedly")
		}
	}
	if err := renameNew(first, filepath.Join(path, "new")); err != nil {
		return err
	}
	if err := os.Mkdir(first, 0o700); err != nil {
		return err
	}
	return renameNew(first, filepath.Join(path, "folder"))
}

type publicationPlan struct {
	target      string
	stage       string
	backup      string
	before      string
	replacement string
	device      uint64
}

func (p publicationPlan) publish() error {
	current, err := observed(p.target, p.device)
	if err != nil {
		return err
	}
	recovered, err := observed(p.backup, p.device)
	if err != nil {
		return err
	}
	if current == p.replacement && (p.before == "" || recovered == p.before) {
		return nil
	}
	if (current != "" && current != p.before) || (p.before == "" && recovered != "") {
		return errors.New("destination changed; review this item again")
	}
	if p.replacement != "" {
		if err := expect(p.stage, p.replacement, p.device, "staged item did not verify"); err != nil {
			return err
		}
	}
	if p.before != "" {
		if current == p.before && recovered == "" {
			if err := renameNew(p.target, p.backup); err != nil {
				return err
			}
			if err := expect(p.backup, p.before, p.device, "destination changed during publication"); err != nil {
				return errors.Join(err, restoreBackup(p.backup, p.target, p.device))
			}
		} else if current != "" || recovered != p.before {
			return errors.New("destination changed; recovery copy was kept")
		}
	}
	if p.replacement != "" {
		if err := renameNew(p.stage, p.target); err != nil {
			if p.before != "" && expect(p.backup, p.before, p.device, "recovery copy changed") == nil {
				return errors.Join(err, restoreBackup(p.backup, p.target, p.device))
			}
			return err
		}
	}
	return expect(p.target, p.replacement, p.device, "published item changed; recovery copy was kept")
}

func restoreBackup(backup, target string, device uint64) error {
	value, err := observed(target, device)
	if err != nil || value != "" {
		return err
	}
	return renameNew(backup, target)
}

func expect(path, expected string, device uint64, message string) error {
	actual, err := observed(path, device)
	if err != nil {
		return err
	}
	if actual != expected {
		return errors.New(message)
	}
	return nil
}

func copySnapshot(source, stage, expected string, device uint64) error {
	if err := expect(source, expected, device, "source changed before staging"); err != nil {
		return err
	}
	err := copyItem(source, stage, device, 0)
	if err == nil {
		err = expect(stage, expected, device, "source changed while staging")
	}
	if err != nil {
		return errors.Join(err, os.RemoveAll(stage))
	}
	return nil
}

func copyItem(source, destination string, device uint64, depth int) error {
	info, err := stat(source)
	if err != nil {
		return err
	}
	if uint64(info.Dev) != device || depth > maxInventoryDepth {
		return errors.New("source tree changed while staging")
	}
	if info.Mode&unix.S_IFMT == unix.S_IFDIR {
		if err := validateDirectory(source, info); err != nil {
			return err
		}
		if err := os.Mkdir(destination, 0o700); err != nil {
			return err
		}
		children, err := os.ReadDir(source)
		if err != nil {
			return err
		}
		for _, child := range children {
			name := child.Name()
			if !validComponent(name) {
				return errors.New("a file has a name unsupported by shared-folder sync")
			}
			if err := copyItem(filepath.Join(source, name), filepath.Join(destination, name), device, depth+1); err != nil {
				return err
			}
		}
		return nil
	}
	in, err := openRegular(source, info)
	if err != nil {
		return err
	}
	defer func() { _ = in.Close() }()
	out, err := os.OpenFile(destination, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return err
	}
	_, err = io.Copy(out, in)
	return errors.Join(err, out.Close())
}
