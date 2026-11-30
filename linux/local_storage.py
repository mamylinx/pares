"""Pares paths and local file operations for the signed-in user."""

import contextlib
import errno
import fcntl
from functools import lru_cache
import grp
import os
from pathlib import Path
import pwd
import stat
import tempfile


CONFIG = Path.home() / ".config" / "pp-sync"
AUTHORIZED = Path.home() / ".ssh" / "authorized_keys"
RECEIVER = Path(__file__).resolve().with_name("pp-sync-receiver")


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
