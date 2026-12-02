package pares

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"os/user"
	"path/filepath"
	"strconv"
	"strings"
	"sync"

	"golang.org/x/sys/unix"
)

type Store struct {
	Home, Config, Authorized, Receiver string
}

func NewStore(receiver string) (Store, error) {
	home, err := os.UserHomeDir()
	if err != nil {
		return Store{}, err
	}
	return Store{
		Home: home, Config: filepath.Join(home, ".config", "pares"),
		Authorized: filepath.Join(home, ".ssh", "authorized_keys"), Receiver: receiver,
	}, nil
}

func stat(path string) (unix.Stat_t, error) {
	var info unix.Stat_t
	err := unix.Lstat(path, &info)
	return info, err
}

func ownedDirectory(info unix.Stat_t) bool {
	return info.Mode&unix.S_IFMT == unix.S_IFDIR && info.Uid == uint32(os.Getuid())
}

func privateDirectory(path string) error {
	if err := os.MkdirAll(path, 0o700); err != nil {
		return err
	}
	info, err := stat(path)
	if err != nil {
		return err
	}
	if !ownedDirectory(info) || info.Mode&0o077 != 0 {
		return fmt.Errorf("expected a private user-owned directory at %s", path)
	}
	acl, err := hasACL(path)
	if err == nil && acl {
		return fmt.Errorf("expected a private directory at %s", path)
	}
	return err
}

func hasACL(path string) (bool, error) {
	_, err := unix.Lgetxattr(path, "system.posix_acl_access", nil)
	if errors.Is(err, unix.ENODATA) || errors.Is(err, unix.ENOTSUP) {
		return false, nil
	}
	return err == nil, err
}

var groupChecks sync.Map

func privateUserGroup(gid uint32) bool {
	if cached, ok := groupChecks.Load(gid); ok {
		return cached.(bool)
	}
	private := checkPrivateUserGroup(gid)
	groupChecks.Store(gid, private)
	return private
}

func checkPrivateUserGroup(gid uint32) bool {
	account, err := user.LookupId(strconv.Itoa(os.Getuid()))
	groupID := strconv.FormatUint(uint64(gid), 10)
	if err != nil || account.Gid != groupID {
		return false
	}
	getent, err := exec.LookPath("getent")
	if err != nil {
		return false
	}
	output, err := exec.Command(getent, "group", groupID).Output()
	if err != nil {
		return false
	}
	group := strings.Split(strings.TrimRight(string(output), "\n"), ":")
	if len(group) != 4 || group[0] != account.Username {
		return false
	}
	for member := range strings.SplitSeq(group[3], ",") {
		if member != "" && member != account.Username {
			return false
		}
	}
	output, err = exec.Command(getent, "passwd").Output()
	if err != nil {
		return false
	}
	for line := range strings.SplitSeq(string(output), "\n") {
		entry := strings.Split(line, ":")
		if len(entry) > 3 && entry[3] == groupID && entry[2] != account.Uid {
			return false
		}
	}
	return true
}

func validateDirectory(path string, info unix.Stat_t) error {
	message := "expected a directory writable only by this user at %s"
	if !ownedDirectory(info) || info.Mode&0o002 != 0 {
		return fmt.Errorf(message, path)
	}
	if info.Mode&0o020 != 0 {
		if !privateUserGroup(info.Gid) {
			return fmt.Errorf(message, path)
		}
		acl, err := hasACL(path)
		if err != nil {
			return err
		}
		if acl {
			return fmt.Errorf(message, path)
		}
	}
	return nil
}

func openFile(path string, flags int, mode uint32) (*os.File, error) {
	fd, err := unix.Open(path, flags|unix.O_NOFOLLOW|unix.O_CLOEXEC, mode)
	if err != nil {
		return nil, &os.PathError{Op: "open", Path: path, Err: err}
	}
	return os.NewFile(uintptr(fd), path), nil
}

func readOwned(path string, private bool) ([]byte, *unix.Stat_t, error) {
	file, err := openFile(path, unix.O_RDONLY|unix.O_NONBLOCK, 0)
	if err != nil {
		return nil, nil, err
	}
	defer func() { _ = file.Close() }()
	var info unix.Stat_t
	if err := unix.Fstat(int(file.Fd()), &info); err != nil {
		return nil, nil, err
	}
	if info.Mode&unix.S_IFMT != unix.S_IFREG || info.Uid != uint32(os.Getuid()) || (private && info.Mode&0o077 != 0) {
		return nil, nil, fmt.Errorf("expected a regular user-owned file with appropriate permissions at %s", path)
	}
	data, err := io.ReadAll(file)
	return data, &info, err
}

func readJSON(path string, value any) error {
	data, _, err := readOwned(path, true)
	if err != nil {
		return err
	}
	return json.Unmarshal(data, value)
}

func withLock(path string, run func() error) error {
	file, err := openFile(path, unix.O_RDWR|unix.O_CREAT|unix.O_NONBLOCK, 0o600)
	if err != nil {
		return err
	}
	defer func() { _ = file.Close() }()
	var info unix.Stat_t
	if err := unix.Fstat(int(file.Fd()), &info); err != nil {
		return err
	}
	if info.Mode&unix.S_IFMT != unix.S_IFREG || info.Uid != uint32(os.Getuid()) || info.Mode&0o077 != 0 {
		return fmt.Errorf("expected a private lock file at %s", path)
	}
	for {
		err = unix.Flock(int(file.Fd()), unix.LOCK_EX)
		if !errors.Is(err, unix.EINTR) {
			break
		}
	}
	if err != nil {
		return err
	}
	return run()
}

func atomicWrite(path string, data []byte, mode os.FileMode, check func() error) error {
	temp, err := os.CreateTemp(filepath.Dir(path), ".pares-write-*")
	if err != nil {
		return err
	}
	defer func() {
		// The write path checks Close before renaming. On success the temp path is gone.
		_ = temp.Close()
		_ = os.Remove(temp.Name())
	}()
	if err := temp.Chmod(mode); err != nil {
		return err
	}
	if _, err := temp.Write(data); err != nil {
		return err
	}
	if err := temp.Sync(); err != nil {
		return err
	}
	if err := temp.Close(); err != nil {
		return err
	}
	if check != nil {
		if err := check(); err != nil {
			return err
		}
	}
	return os.Rename(temp.Name(), path)
}

func syncDirectory(path string) error {
	file, err := openFile(path, unix.O_RDONLY|unix.O_DIRECTORY, 0)
	if err != nil {
		return err
	}
	defer func() { _ = file.Close() }()
	return file.Sync()
}

func save(path string, value any) error {
	data, err := json.Marshal(value)
	if err != nil {
		return err
	}
	if err := atomicWrite(path, data, 0o600, nil); err != nil {
		return err
	}
	return syncDirectory(filepath.Dir(path))
}

func (s Store) SelectedFolder() string {
	data, _, _ := readOwned(filepath.Join(s.Config, "selected-workspace"), true)
	return string(data)
}

func (s Store) SelectFolder(path string) (string, error) {
	canonical, err := filepath.EvalSymlinks(path)
	if err != nil {
		return "", err
	}
	if _, err := s.validateRoot(canonical); err != nil {
		return "", err
	}
	if err := privateDirectory(s.Config); err != nil {
		return "", err
	}
	err = atomicWrite(filepath.Join(s.Config, "selected-workspace"), []byte(canonical), 0o600, nil)
	return canonical, err
}

func sameFile(a, b *unix.Stat_t) bool {
	if a == nil || b == nil {
		return a == b
	}
	return a.Dev == b.Dev && a.Ino == b.Ino && a.Size == b.Size && a.Mtim == b.Mtim && a.Ctim == b.Ctim
}

func sameContents(a, b []byte, aInfo, bInfo *unix.Stat_t) bool {
	return sameFile(aInfo, bInfo) && bytes.Equal(a, b)
}
