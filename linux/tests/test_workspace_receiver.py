import hashlib
import io
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from local_storage import directory, read_private_text
from ssh_status import detect_ssh_port
from workspace_filesystem import copy_snapshot, inventory, publication, rename_new, state_path
from workspace_operations import Workspace
from workspace_receiver import serve


def identity(value):
    return "f:" + hashlib.sha256(value).hexdigest()


class WorkspaceReceiverTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name) / "work"
        self.root.mkdir(mode=0o700)
        stat = self.root.stat()
        self.receiver = Workspace(
            {"root": str(self.root), "device": stat.st_dev, "inode": stat.st_ino},
            "a" * 64,
        )

    def write(self, token, path, before, value):
        request = {"id": token, "path": path, "before": before, "after": identity(value), "action": "write"}
        self.receiver.control(request)
        stage = self.receiver.batches / token / "transfer/item"
        stage.write_bytes(value)
        return stage

    def test_scoped_staging_and_replay(self):
        token = "1" * 32
        target = self.root / "note"
        target.write_bytes(b"before")
        self.write(token, "note", identity(b"before"), b"after")
        self.assertEqual(target.read_bytes(), b"before")
        self.receiver.control({"action": "commit", "id": token})
        self.receiver.control({"action": "commit", "id": token})
        self.assertEqual(target.read_bytes(), b"after")
        self.assertEqual((self.receiver.trash / token).read_bytes(), b"before")

    def test_stale_destination_is_preserved(self):
        token = "2" * 32
        target = self.root / "note"
        target.write_bytes(b"before")
        self.write(token, "note", identity(b"before"), b"after")
        target.write_bytes(b"independent edit")
        with self.assertRaisesRegex(ValueError, "Destination changed"):
            self.receiver.control({"action": "commit", "id": token})
        self.assertEqual(target.read_bytes(), b"independent edit")

    def test_recover_after_displacement_and_before_publish(self):
        token = "3" * 32
        target = self.root / "note"
        target.write_bytes(b"before")
        self.write(token, "note", identity(b"before"), b"after")
        rename_new(target, self.receiver.trash / token)
        self.receiver.control({"action": "commit", "id": token})
        self.assertEqual(target.read_bytes(), b"after")

    def test_cancel_after_displacement_restores_previous_copy(self):
        token = "5" * 32
        target = self.root / "note"
        target.write_bytes(b"before")
        self.write(token, "note", identity(b"before"), b"after")
        rename_new(target, self.receiver.trash / token)
        self.receiver.control({"action": "cancel", "id": token})
        self.assertEqual(target.read_bytes(), b"before")
        self.assertFalse((self.receiver.batches / token).exists())

    def test_folder_replacement_preserves_subtree(self):
        token = "4" * 32
        target = self.root / "note"
        target.mkdir(mode=0o700)
        child = target / "empty"
        child.mkdir(mode=0o700)
        old = inventory(target)[""]
        self.write(token, "note", old, b"file")
        self.receiver.control({"action": "commit", "id": token})
        self.assertEqual(target.read_bytes(), b"file")
        self.assertTrue((self.receiver.trash / token / "empty").is_dir())

    def test_relative_path_and_links(self):
        with self.assertRaises(ValueError):
            self.receiver.control({"action": "fingerprint", "path": "../elsewhere"})
        (self.root / "link").symlink_to(Path(self.temp.name))
        with self.assertRaises(ValueError):
            self.receiver.control({"action": "inventory"})

    def test_no_clobber_keeps_both_items(self):
        first = self.root / "first"
        second = self.root / "second"
        first.write_bytes(b"first")
        second.write_bytes(b"second")
        with self.assertRaises(FileExistsError):
            rename_new(first, second)
        self.assertEqual(first.read_bytes(), b"first")
        self.assertEqual(second.read_bytes(), b"second")

    def test_directory_rejects_permissive_mode(self):
        permissive = Path(self.temp.name) / "permissive"
        permissive.mkdir(mode=0o755)
        os.chmod(permissive, 0o755)
        with self.assertRaisesRegex(ValueError, "private directory"):
            directory(permissive)

    def test_read_private_text_rejects_symlink_and_permissive_file(self):
        secret = Path(self.temp.name) / "secret.json"
        secret.write_text("{}", encoding="utf-8")
        os.chmod(secret, 0o600)
        self.assertEqual(read_private_text(secret), "{}")

        link = Path(self.temp.name) / "link.json"
        link.symlink_to(secret)
        with self.assertRaises(OSError):
            read_private_text(link)

        os.chmod(secret, 0o644)
        with self.assertRaisesRegex(ValueError, "private user-owned file"):
            read_private_text(secret)

    def test_state_path_rejects_world_writable_parent_without_sticky(self):
        parent = Path(self.temp.name) / "shared_parent"
        parent.mkdir(mode=0o777)
        os.chmod(parent, 0o777)
        child = parent / "sync"
        child.mkdir(mode=0o700)
        with self.assertRaisesRegex(ValueError, "world-writable"):
            state_path(child, "a" * 64)

    def test_copy_snapshot_rejects_symlink(self):
        target_dir = Path(self.temp.name) / "outside"
        target_dir.mkdir(mode=0o700)
        link = self.root / "sym"
        link.symlink_to(target_dir)
        staged = self.receiver.batches / ("6" * 32) / "transfer" / "item"
        staged.parent.mkdir(parents=True, mode=0o700)
        with self.assertRaises(ValueError):
            copy_snapshot(link, staged, identity(b"anything"), self.receiver.device)
        self.assertFalse(staged.exists())

    def test_serve_handles_deeply_nested_json(self):
        stat_info = self.root.stat()
        settings = {"root": str(self.root), "device": stat_info.st_dev, "inode": stat_info.st_ino}
        deep = b"[" * 2000 + b"]" * 2000
        fake_stdin = type("Stdin", (), {"buffer": io.BytesIO(deep)})()
        stdout = io.StringIO()
        with patch("sys.stdin", fake_stdin), patch("sys.stdout", stdout):
            rc = serve(settings, "a" * 64, "pp-sync-workspace-v1")
        self.assertEqual(rc, 0)
        payload = json.loads(stdout.getvalue())
        self.assertFalse(payload["ok"])

    def test_detect_ssh_port_from_socket_and_config(self):
        empty_cfg = Path(self.temp.name) / "missing_sshd_config"
        empty_dir = Path(self.temp.name) / "missing_d"

        fake_proc = type("Proc", (), {"returncode": 0, "stdout": "active\n[::]:45 (Stream)\n"})()
        with patch("ssh_status.subprocess.run", return_value=fake_proc):
            self.assertEqual(detect_ssh_port(empty_cfg, empty_dir), 45)

        inactive_proc = type("Proc", (), {"returncode": 0, "stdout": "inactive\n"})()
        cfg = Path(self.temp.name) / "sshd_config"
        cfg.write_text("# Port 9999\nMatch User alice\nPort 3333\n", encoding="utf-8")
        with patch("ssh_status.subprocess.run", return_value=inactive_proc):
            self.assertEqual(detect_ssh_port(cfg, empty_dir), 22)

        cfg.write_text("# comment\nPort 2222\nMatch User alice\nPort 3333\n", encoding="utf-8")
        with patch("ssh_status.subprocess.run", return_value=inactive_proc):
            self.assertEqual(detect_ssh_port(cfg, empty_dir), 2222)


if __name__ == "__main__":
    unittest.main()
