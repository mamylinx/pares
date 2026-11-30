"""Entry point for restricted workspace commands and rsync sessions."""

import json
import sys

from local_storage import lock
from workspace_operations import Workspace

# The Android client sends this protocol identifier over SSH.
CONTROL = "pares-workspace-v1"
DAEMON = "rsync --server --daemon ."
MAX_REQUEST = 64 * 1024


def serve(settings, fingerprint, command):
    if command not in (CONTROL, DAEMON):
        return 1
    workspace = Workspace(settings, fingerprint)
    with lock(workspace.work / "transfer.lock"):
        if command == DAEMON:
            return workspace.daemon()
        try:
            data = sys.stdin.buffer.read(MAX_REQUEST + 1)
            if len(data) > MAX_REQUEST:
                raise ValueError("Workspace command exceeds the request limit")
            result = workspace.control(json.loads(data))
            print(json.dumps({"ok": True, **result}))
        except (OSError, ValueError, KeyError, TypeError, AttributeError, RecursionError) as error:
            print(json.dumps({"ok": False, "error": str(error)}))
        return 0
