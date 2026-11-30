"""State and execution of the receiver's workspace operations."""

import hashlib
import json
import re
import shutil
import subprocess
import tempfile
import time

from local_storage import directory
from workspace_filesystem import (
    check_publication,
    copy_snapshot,
    inventory,
    observed,
    path_under,
    publication,
    rename_new,
    save,
    state_path,
    sync_directory,
    validate_root,
)

MIN_FREE = 50 * 1024**2
PROBE_BYTES = b"pares workspace probe v1"
TOKEN = re.compile(r"[a-f0-9]{32}")


def validate_identity(identity, optional=False):
    if identity is None and optional:
        return
    if not isinstance(identity, str) or not re.fullmatch(r"[fd]:[a-f0-9]{64}", identity):
        raise ValueError("Invalid item fingerprint")


class Workspace:
    def __init__(self, settings, fingerprint):
        self.root = validate_root(settings["root"])
        root_info = self.root.stat()
        if (root_info.st_dev, root_info.st_ino) != (settings["device"], settings["inode"]):
            raise ValueError("Workspace folder identity changed")
        self.identity = f"{root_info.st_dev}:{root_info.st_ino}"
        self.device = root_info.st_dev
        self.work = state_path(self.root, fingerprint)
        self.batches = directory(self.work / "batches")
        self.trash = directory(self.work / "recovery")

    def control(self, request):
        action = request["action"]
        if action == "hello":
            for batch in self.batches.iterdir():
                if not TOKEN.fullmatch(batch.name):
                    continue
                details = batch / "operation.json"
                if details.is_file() and time.time() - details.stat().st_mtime > 86400:
                    record = json.loads(details.read_text())
                    if record["kind"] in ("read", "probe") or record.get("committed"):
                        shutil.rmtree(batch)
            check_publication(self.work)
            return {"version": 1, "root": self.identity}
        if action == "inventory":
            items = inventory(self.root, device=self.device)
            del items[""]
            return {"root": self.identity, "entries": items}
        if action == "fingerprint":
            target = path_under(self.root, request["path"])
            return {"root": self.identity, "value": observed(target, self.device)}
        token = request["id"]
        if not isinstance(token, str) or not TOKEN.fullmatch(token):
            raise ValueError("Invalid operation ID")
        batch = self.batches / token
        details = batch / "operation.json"
        if action == "probe":
            if batch.exists() or len(tuple(self.batches.iterdir())) >= 32:
                raise ValueError("Could not prepare verification")
            directory(batch / "transfer")
            save(details, {"kind": "probe"})
            return {}
        if action == "probe_commit":
            if json.loads(details.read_text()) != {"kind": "probe"}:
                raise ValueError("Invalid verification batch")
            path = batch / "transfer" / "item"
            if observed(path, self.device) != "f:" + hashlib.sha256(PROBE_BYTES).hexdigest():
                raise ValueError("Workspace probe payload did not verify")
            save(details, {"kind": "read"})
            return {}
        if action == "finish":
            if details.is_file():
                saved = json.loads(details.read_text())
                if saved["kind"] not in ("read", "probe") and not saved.get("committed"):
                    raise ValueError("Operation still needs recovery")
                shutil.rmtree(batch)
                sync_directory(self.batches)
            return {}
        if action == "commit":
            return self.commit(token, batch, details)
        if action == "cancel":
            if details.is_file():
                record = json.loads(details.read_text())
                if record["kind"] in ("write", "remove") and not record.get("committed"):
                    target = path_under(self.root, record["path"])
                    saved = self.trash / token
                    if saved.exists() and observed(target, self.device) is None:
                        rename_new(saved, target)
                shutil.rmtree(batch)
                sync_directory(self.batches)
            return {}
        if action not in ("read", "write", "remove"):
            raise ValueError("Unsupported workspace operation")
        return self.prepare(action, request, batch, details)

    def prepare(self, action, request, batch, details):
        original = request["before"]
        result = request.get("after")
        validate_identity(original, optional=action == "write")
        validate_identity(result, optional=action != "write")
        if action != "write" and result is not None:
            raise ValueError("This operation does not accept a replacement")
        target = path_under(self.root, request["path"])
        record = {"kind": action, "path": request["path"], "before": original, "after": result}
        if details.is_file():
            saved = json.loads(details.read_text())
            if any(saved.get(key) != value for key, value in record.items()):
                raise ValueError("Operation parameters changed")
            return {"committed": saved.get("committed", False)}
        if len(tuple(self.batches.iterdir())) >= 32:
            raise ValueError("Too many pending transfers")
        if observed(target, self.device) != original:
            raise ValueError("Workspace item changed; review it again")
        if shutil.disk_usage(self.work).free < MIN_FREE:
            raise ValueError("Insufficient workspace storage")
        payload = directory(batch / "transfer") / "item"
        if action == "read":
            if payload.exists() and observed(payload, self.device) != original:
                if payload.is_dir():
                    shutil.rmtree(payload)
                else:
                    payload.unlink()
            if not payload.exists():
                copy_snapshot(target, payload, original, self.device)
        save(details, record)
        return {}

    def commit(self, token, batch, details):
        record = json.loads(details.read_text())
        if record["kind"] not in ("write", "remove"):
            raise ValueError("Read stages cannot publish")
        target = path_under(self.root, record["path"])
        backup = self.trash / token
        stage = batch / "transfer" / "item"
        if not record.get("committed"):
            if record["before"] is not None:
                save(backup.with_suffix(".json"), record)
            publication(target, stage, backup, record["before"], record["after"], self.device)
            record["committed"] = True
            save(details, record)
        if observed(target, self.device) != record["after"]:
            raise ValueError("The published path changed")
        return {"committed": True}

    def daemon(self):
        config = ["use chroot = no", "list = no", "munge symlinks = yes", "timeout = 120"]
        for batch in sorted(self.batches.iterdir()):
            if not TOKEN.fullmatch(batch.name):
                continue
            details = batch / "operation.json"
            if not details.is_file():
                continue
            record = json.loads(details.read_text())
            if record.get("committed") or record["kind"] == "remove":
                continue
            kind = record["kind"]
            config.extend([
                f"[stage{batch.name}]", f"path = {batch / 'transfer'}",
                f"read only = {'yes' if kind == 'read' else 'no'}",
                f"write only = {'no' if kind == 'read' else 'yes'}",
                "refuse options = delete* remove* inplace append* links hard-links devices specials "
                "copy-links copy-dirlinks keep-dirlinks perms owner group acls xattrs chmod backup* "
                "temp-dir *-dest delay-updates delay-symlinks write-devices copy-devices log-file files-from early-input",
            ])
        with tempfile.NamedTemporaryFile(mode="w", dir=self.work) as file:
            file.write("\n".join(config) + "\n")
            file.flush()
            return subprocess.run(
                ["/usr/bin/rsync", "--server", "--daemon", f"--config={file.name}", "."],
                env={"PATH": "/usr/bin:/bin", "LANG": "C.UTF-8"},
                check=False,
            ).returncode
