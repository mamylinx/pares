"""User-owned configuration and OpenSSH key enrollment."""

import base64
import contextlib
import errno
import fcntl
from functools import lru_cache
import grp
import hashlib
import json
import os
from pathlib import Path
import pwd
import re
import shlex
import stat
import subprocess
import tempfile


CONFIG = Path.home() / ".config" / "pp-sync"
AUTHORIZED = Path.home() / ".ssh" / "authorized_keys"
RECEIVER = Path(__file__).resolve().with_name("pp-sync-receiver")
MARKER = b"pp-sync-managed-"


def directory(path, mode=0o700):
    path.mkdir(mode=mode, parents=True, exist_ok=True)
    info = path.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid():
        raise ValueError(f"Expected a user-owned directory at {path}")
    if (mode & 0o077) == 0 and (stat.S_IMODE(info.st_mode) & 0o077 or has_extended_access_acl(path)):
        raise ValueError(f"Expected a private directory at {path}")
    return path


@contextlib.contextmanager
def lock(path):
    fd = os.open(path, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX)
        yield
    finally:
        os.close(fd)


def atomic_write(path, content, mode=0o600, before_replace=None):
    fd, name = tempfile.mkstemp(dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as out:
            os.fchmod(out.fileno(), mode)
            out.write(content)
            out.flush()
            os.fsync(out.fileno())
        if before_replace:
            before_replace()
        os.replace(name, path)
    finally:
        Path(name).unlink(missing_ok=True)


def read_private_text(path):
    """Read a regular, user-owned, non-symlink file with no group/other permissions."""
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "r", encoding="utf-8") as source:
        info = os.fstat(source.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) & 0o077:
            raise ValueError(f"Expected a private user-owned file at {path}")
        return source.read()


def read_authorized():
    try:
        fd = os.open(AUTHORIZED, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    except FileNotFoundError:
        return b"", None, 0o600
    with os.fdopen(fd, "rb") as source:
        info = os.fstat(source.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid():
            raise ValueError("Expected a user-owned authorized_keys file")
        snapshot = (info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns, info.st_ctime_ns)
        return source.read(), snapshot, stat.S_IMODE(info.st_mode)


def update_authorized(transform):
    if os.geteuid() == 0:
        raise ValueError("Run Pares Setup as your regular Linux user")
    directory(AUTHORIZED.parent)
    with lock(AUTHORIZED.with_name(".pp-sync.lock")):
        original, snapshot, mode = read_authorized()
        updated = transform(original)
        if updated == original:
            return

        def unchanged():
            if read_authorized()[:2] != (original, snapshot):
                raise ValueError("authorized_keys changed during setup. Retry the operation.")

        atomic_write(AUTHORIZED, updated, mode, unchanged)


def parse_key(value):
    match = re.fullmatch(r"ssh-ed25519 ([A-Za-z0-9+/=]+)(?: [^\r\n]*)?", value.strip())
    if not match or "\n" in value.strip() or "\r" in value.strip():
        raise ValueError("Paste one Ed25519 public key from Android")
    token = match[1]
    try:
        raw = base64.b64decode(token, validate=True)
    except ValueError as error:
        raise ValueError("Invalid Ed25519 public key") from error
    if len(raw) != 51 or raw[:19] != b"\x00\x00\x00\x0bssh-ed25519\x00\x00\x00\x20":
        raise ValueError("Invalid Ed25519 public key")
    if base64.b64encode(raw).decode() != token:
        raise ValueError("Invalid Ed25519 public key encoding")
    return token, hashlib.sha256(raw).hexdigest()


@lru_cache(maxsize=None)
def private_user_group(gid):
    user = pwd.getpwuid(os.getuid())
    if gid != user.pw_gid:
        return False
    group = grp.getgrgid(gid)
    return (
        group.gr_name == user.pw_name
        and all(member == user.pw_name for member in group.gr_mem)
        and all(account.pw_gid != gid or account.pw_uid == user.pw_uid for account in pwd.getpwall())
    )


def has_extended_access_acl(path):
    try:
        os.getxattr(path, "system.posix_acl_access", follow_symlinks=False)
    except OSError as error:
        if error.errno in (errno.ENODATA, errno.ENOTSUP):
            return False
        raise
    return True


def validate_directory(path):
    info = path.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & stat.S_IWOTH:
        raise ValueError(f"Expected a directory writable only by this user at {path}")
    if info.st_mode & stat.S_IWGRP and (not private_user_group(info.st_gid) or has_extended_access_acl(path)):
        raise ValueError(f"Expected a directory writable only by this user at {path}")


def managed_entries():
    contents, _, _ = read_authorized()
    return [fingerprint for line in contents.splitlines() if (fingerprint := managed_fingerprint(line))]


def managed_fingerprint(line):
    match = re.fullmatch(
        rb'restrict,command="[^\r\n]+" ssh-ed25519 ([A-Za-z0-9+/=]+) pp-sync-managed-([0-9a-f]{64})',
        line.rstrip(b"\r\n"),
    )
    if match:
        try:
            _, fingerprint = parse_key("ssh-ed25519 " + match[1].decode())
        except ValueError:
            return None
        if fingerprint.encode() == match[2]:
            return fingerprint
    return None


def install_key(parent, public_key):
    token, fingerprint = parse_key(public_key)
    directory(CONFIG)
    config = CONFIG / f"{fingerprint}.json"
    from workspace_receiver import settings_for
    settings = json.dumps(settings_for(parent, fingerprint)).encode()
    receiver_path = str(RECEIVER)
    if "\n" in receiver_path or "\r" in receiver_path:
        raise ValueError("Unsupported receiver installation path")
    command = shlex.join([receiver_path, fingerprint]).replace("\\", "\\\\").replace('"', '\\"')
    marker = MARKER + fingerprint.encode()
    entry = f'restrict,command="{command}" ssh-ed25519 {token} '.encode() + marker

    def add(contents):
        installed = {value for line in contents.splitlines() if (value := managed_fingerprint(line))}
        if fingerprint not in installed and len(installed) >= 2:
            raise ValueError("Remove a retired or canceled phone key before adding another")
        if config.exists() and read_private_text(config).encode("utf-8") != settings:
            raise ValueError("Generate a new phone key to switch sync folders")
        for line in contents.splitlines():
            if token.encode() not in line.split() or line.lstrip().startswith(b"#"):
                continue
            if line != entry:
                raise ValueError("This key already appears in authorized_keys with different settings")
        if entry in contents.splitlines():
            return contents
        separator = b"\n" if contents and not contents.endswith(b"\n") else b""
        return contents + separator + entry + b"\n"

    update_authorized(add)
    atomic_write(config, settings)
    return fingerprint


def remove_key(fingerprint):
    if not re.fullmatch(r"[0-9a-f]{64}", fingerprint):
        raise ValueError("Select a managed key")
    update_authorized(lambda contents: b"".join(
        line for line in contents.splitlines(keepends=True)
        if managed_fingerprint(line) != fingerprint
    ))
    (CONFIG / f"{fingerprint}.json").unlink(missing_ok=True)


def detect_ssh_port(sshd_config=Path("/etc/ssh/sshd_config"), drop_in_dir=Path("/etc/ssh/sshd_config.d")):
    """Best-effort non-root detection of the configured local SSH port."""
    try:
        socket_info = subprocess.run(
            ["/usr/bin/systemctl", "show", "--property=ActiveState", "--property=Listen", "--value", "ssh.socket"],
            capture_output=True, text=True, timeout=3,
        )
        lines = socket_info.stdout.splitlines()
        if socket_info.returncode == 0 and lines and lines[0].strip() == "active":
            for line in lines[1:]:
                match = re.search(r"(?:^|:)(\d+)\s*(?:\(|$)", line.strip())
                if match and 1 <= (port := int(match[1])) <= 65535:
                    return port
    except (OSError, subprocess.SubprocessError):
        pass

    config_files = []
    if drop_in_dir.is_dir():
        config_files.extend(sorted(drop_in_dir.glob("*.conf")))
    config_files.append(sshd_config)

    for path in config_files:
        try:
            for raw_line in path.read_text(encoding="utf-8", errors="ignore").splitlines():
                line = raw_line.split("#", 1)[0].strip()
                if not line:
                    continue
                if re.match(r"(?i)^match\b", line):
                    break
                match = re.fullmatch(r"(?i)port\s+(\d+)", line)
                if match and 1 <= (port := int(match[1])) <= 65535:
                    return port
        except OSError:
            continue
    return 22


def ssh_status(port):
    if not Path("/usr/sbin/sshd").is_file():
        return "missing", "OpenSSH Server is missing"
    if not Path("/usr/bin/rsync").is_file():
        return "dependency", "Install rsync using your system package manager"
    result = subprocess.run(
        ["/usr/bin/ssh-keyscan", "-t", "ed25519", "-T", "2", "-p", str(port), "127.0.0.1"],
        capture_output=True, text=True, timeout=4,
    )
    if result.returncode == 0:
        return "listening", "SSH is listening locally. Verify from your phone."
    service = subprocess.run(
        ["/usr/bin/systemctl", "show", "--property=ActiveState", "--value",
         "ssh.service", "sshd.service", "ssh.socket"],
        capture_output=True, text=True, timeout=3,
    )
    if service.stdout.split() and all(state == "inactive" for state in service.stdout.split()):
        return "inactive", "OpenSSH Server is installed. Its service is stopped."
    return "unreachable", "SSH is not reachable on the local port. Check the service and listening address."
