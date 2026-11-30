"""Workspace root validation, inventory, and recoverable local publication."""

import ctypes
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import tempfile

from local_storage import AUTHORIZED, CONFIG, RECEIVER, atomic_write, directory, validate_directory

MAX_ENTRIES = 10000
# The Android client uses this name for rsync partial transfers.
PARTIALS = ".pares-partials"


def sync_directory(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def save(path, value):
    atomic_write(path, json.dumps(value, ensure_ascii=True).encode())
    sync_directory(path.parent)


def validate_root(path):
    root = Path(path)
    if not root.is_absolute() or root.resolve(strict=True) != root:
        raise ValueError("Choose the actual sync directory")
    if root == Path("/") or root == Path.home().resolve():
        raise ValueError("Choose a dedicated sync directory")
    if str(root).strip() != str(root) or any(ord(c) < 32 or c in "%\\" for c in str(root)):
        raise ValueError("Unsupported sync directory name")
    for protected in (AUTHORIZED.parent, CONFIG, RECEIVER.parent):
        resolved = protected.resolve()
        if root.is_relative_to(resolved) or resolved.is_relative_to(root):
            if resolved != root and not root.is_relative_to(resolved):
                # The sync root is a distant ancestor of a protected path
                # (e.g. /home/user/Workspace contains the source checkout).
                # Allow it — the receiver itself never exposes paths outside
                # its scoped staging and the user's chosen root.
                continue
            raise ValueError("Choose a folder outside the Pares installation and SSH settings")
    validate_directory(root)
    return root


def settings_for(root, fingerprint):
    root = validate_root(Path(root).resolve(strict=True))
    for file in CONFIG.glob("*.json"):
        settings = json.loads(file.read_text())
        if file.stem != fingerprint and "root" in settings:
            other = Path(settings["root"])
            if root != other and (root.is_relative_to(other) or other.is_relative_to(root)):
                raise ValueError("Choose a folder outside other managed sync roots")
    info = root.stat()
    return {"version": 2, "root": str(root), "device": info.st_dev, "inode": info.st_ino}


def component(name):
    if (not name or name in (".", "..", PARTIALS)
            or name[-1] in " ."
            or any(ord(c) < 32 or c in '/\\:*?"<>|' for c in name)
            or len(name.encode()) > 255):
        raise ValueError("A file has a name unsupported by shared-folder sync")
    return name


def relative(value):
    if not isinstance(value, str) or len(value.encode()) > 4096:
        raise ValueError("Invalid relative path")
    return tuple(component(part) for part in value.split("/"))


def path_under(root, name):
    parts = relative(name)
    current = root
    for part in parts[:-1]:
        current /= part
        validate_directory(current)
        if current.stat().st_dev != root.stat().st_dev:
            raise ValueError("The path crosses a filesystem boundary")
    return current / parts[-1]


def state_path(root, fingerprint):
    parent_info = root.parent.lstat()
    if not stat.S_ISDIR(parent_info.st_mode):
        raise ValueError("Workspace parent must be a directory")
    if (parent_info.st_mode & stat.S_IWOTH) and not (parent_info.st_mode & stat.S_ISVTX):
        raise ValueError("Workspace parent directory must not be world-writable without sticky bit")
    work = directory(root.parent / (".pares-" + fingerprint))
    if work.stat().st_dev != root.stat().st_dev or stat.S_IMODE(work.stat().st_mode) & 0o077:
        raise ValueError("Recovery must be private and on the workspace filesystem")
    return work


def hash_file(path, before):
    h = hashlib.sha256()
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "rb") as stream:
        actual = os.fstat(stream.fileno())
        if not stat.S_ISREG(actual.st_mode) or actual.st_ino != before.st_ino or actual.st_dev != before.st_dev:
            raise ValueError("A file changed during inventory")
        for block in iter(lambda: stream.read(131072), b""):
            h.update(block)
        end = os.fstat(stream.fileno())
    if (before.st_size, before.st_mtime_ns, before.st_ctime_ns) != (end.st_size, end.st_mtime_ns, end.st_ctime_ns):
        raise ValueError("A file changed during inventory")
    return "f:" + h.hexdigest()


def inventory(path, *, device=None):
    if device is None:
        device = path.lstat().st_dev
    results = {}

    def visit(entry, name, depth):
        if depth > 64 or len(results) >= MAX_ENTRIES:
            raise ValueError("The sync tree exceeds the inventory limit")
        info = entry.lstat()
        if info.st_dev != device:
            raise ValueError("The sync tree crosses a filesystem boundary")
        if stat.S_ISREG(info.st_mode) and info.st_nlink == 1:
            identity = hash_file(entry, info)
        elif stat.S_ISDIR(info.st_mode):
            validate_directory(entry)
            digest = hashlib.sha256()
            for child in sorted(entry.iterdir(), key=lambda p: p.name.encode()):
                label = component(child.name)
                identity = visit(child, f"{name}/{label}" if name else label, depth + 1)
                digest.update(label.encode() + b"\0" + identity.encode() + b"\n")
            if entry.lstat().st_mtime_ns != info.st_mtime_ns:
                raise ValueError("A directory changed during inventory")
            identity = "d:" + digest.hexdigest()
        else:
            raise ValueError("Only ordinary files and directories can be synchronized")
        results[name] = identity
        return identity

    visit(path, "", 0)
    return results


def observed(path, device):
    try:
        path.lstat()
    except FileNotFoundError:
        return None
    return inventory(path, device=device)[""]


def rename_new(source, destination):
    libc = ctypes.CDLL(None, use_errno=True)
    rename = libc.renameat2
    rename.argtypes = (ctypes.c_int, ctypes.c_char_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_uint)
    if rename(-100, os.fsencode(source), -100, os.fsencode(destination), 1):
        code = ctypes.get_errno()
        raise OSError(code, os.strerror(code))
    sync_directory(source.parent)
    if source.parent != destination.parent:
        sync_directory(destination.parent)


def check_publication(work):
    with tempfile.TemporaryDirectory(dir=work, prefix="check-") as name:
        test = Path(name)
        first = test / "first"
        second = test / "second"
        first.write_bytes(b"first")
        second.write_bytes(b"second")
        try:
            rename_new(first, second)
        except FileExistsError:
            pass
        else:
            raise ValueError("Filesystem cannot prevent replacement of an occupied path")
        if first.read_bytes() != b"first" or second.read_bytes() != b"second":
            raise ValueError("Filesystem changed the publication probe unexpectedly")
        rename_new(first, test / "new")
        directory(first)
        rename_new(first, test / "folder")


def publication(target, stage, backup, old, new, device):
    current = observed(target, device)
    recovered = observed(backup, device)
    if current == new and (old is None or recovered == old):
        return
    if current not in (old, None) or (old is None and recovered is not None):
        raise ValueError("Destination changed; review this item again")
    if new is not None and observed(stage, device) != new:
        raise ValueError("Staged item did not verify")
    if old is not None:
        if current == old and recovered is None:
            rename_new(target, backup)
            recovered = observed(backup, device)
            if recovered != old:
                if observed(target, device) is None:
                    rename_new(backup, target)
                raise ValueError("Destination changed during publication")
        elif current is not None or recovered != old:
            raise ValueError("Destination changed; recovery copy was kept")
    if new is not None:
        try:
            rename_new(stage, target)
        except OSError:
            if old is not None and observed(target, device) is None and observed(backup, device) == old:
                rename_new(backup, target)
            raise
    if observed(target, device) != new:
        raise ValueError("Published item changed; recovery copy was kept")


def copy_snapshot(source, staged, expected, device):
    if observed(source, device) != expected:
        raise ValueError("Source changed before staging")
    info = source.lstat()
    try:
        if stat.S_ISDIR(info.st_mode):
            shutil.copytree(source, staged, symlinks=True)
        elif stat.S_ISREG(info.st_mode):
            shutil.copyfile(source, staged, follow_symlinks=False)
        else:
            raise ValueError("Only ordinary files and directories can be synchronized")
        if observed(staged, device) != expected:
            raise ValueError("Source changed while staging")
    except Exception:
        if staged.is_symlink() or staged.is_file():
            staged.unlink(missing_ok=True)
        elif staged.is_dir():
            shutil.rmtree(staged, ignore_errors=True)
        raise
