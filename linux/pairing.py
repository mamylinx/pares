"""OpenSSH key enrollment and authorized_keys management."""

import base64
import hashlib
import json
import os
import re
import shlex
import stat

from local_storage import AUTHORIZED, CONFIG, RECEIVER, atomic_write, directory, lock, read_private_text
from workspace_filesystem import settings_for

MARKER = b"pp-sync-managed-"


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
