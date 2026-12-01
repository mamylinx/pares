# Pares workspace protocol

Pares syncs one folder between Android and Linux. The Android app is the only
client; the Linux receiver enforces every invariant. This document is the
contract shared by `app/src/main/java/com/pares/app/workspace/` and
`linux/internal/pares/`.

## Transport

Both directions run over SSH with a managed Ed25519 key. The key is installed in
`~/.ssh/authorized_keys` with a forced command:

| Forced command | Purpose |
| --- | --- |
| `pares-receiver <key-fingerprint>` | One JSON request/response control call |
| `pares-receiver <key-fingerprint>` with `SSH_ORIGINAL_COMMAND=rsync --server --daemon .` | Scoped rsync daemon for one batch |

The receiver must run as the regular desktop user, never as root. The command
entry point (`cmd/pares-receiver` and `cmd/pares-setup`) rejects uid 0 before
calling into `internal/pares`.

## Control request

One UTF-8 JSON object per SSH call:

```json
{"action": "read", "id": "0123456789abcdef0123456789abcdef",
 "path": "notes/today.txt", "before": "f:...", "after": null}
```

* `action` selects the operation.
* `id` is a batch ID (`^[0-9a-f]{32}$`) for every action except `hello`,
  `inventory`, and `fingerprint`.
* `path` is a relative path using `/` separators. Empty path means the workspace
  root. Each component must be a portable name: no `/ \ : * ? " < > |`, no
  control characters, no trailing space or dot, at most 255 bytes, and not
  `.pares-partials`.
* `before` and `after` are item identities or JSON `null`.
* The whole request must fit in 64 KiB.

An item identity is either `f:<sha256>` for a single-link regular file or
`d:<sha256>` for a directory. The directory digest is the SHA-256 of the sorted
`name\0child-identity\n` records. An absent path is represented by JSON `null`
in responses, never by a fake identity.

## Responses

Every control call returns exactly one JSON object. Success includes
`"ok": true`; failure includes `"ok": false` and a human-readable `"error"`.
`hello`, `inventory`, and `fingerprint` also return the workspace `root` as
`"<device>:<inode>"`. Android rejects any response whose root does not match the
pairing journal.

## Actions

| Action | Request fields | Result |
| --- | --- | --- |
| `hello` | — | `{"version": 1, "root": ...}` after pruning stale batches and verifying no-clobber publication support |
| `inventory` | — | `{"root": ..., "entries": {"path": "identity"}}` |
| `fingerprint` | `path` | `{"root": ..., "value": identity or null}` |
| `probe` | `id` | Creates a write-only verification batch |
| `probe_commit` | `id` | Verifies the uploaded probe payload, then exposes the batch read-only |
| `read` | `id`, `path`, `before` | Stages the current Linux item for download |
| `write` | `id`, `path`, `before`, `after` | Expects an upload, then publishes it |
| `remove` | `id`, `path`, `before` | Expects the target to remain absent, then removes it |
| `commit` | `id` | Publishes a prepared write or remove; idempotent |
| `finish` | `id` | Deletes a committed or read-only batch |
| `cancel` | `id` | Restores an uncommitted write/remove from its recovery copy, then deletes the batch |

`read`, `write`, `remove`, and `probe` are idempotent while their batch exists:
repeating the same parameters returns the stored state, while changing any
parameter fails with `operation parameters changed`.

## Transfer staging

Each batch lives under the private workspace directory:

```
<workspace parent>/.pares-<key-fingerprint>/
  transfer.lock
  batches/<batch-id>/operation.json
  batches/<batch-id>/transfer/item
  recovery/<batch-id>
  recovery/<batch-id>.json
```

The rsync daemon config is generated per connection and exposes only the
requested batch as module `stage<batch-id>`:

* `probe` and `write` are write-only (`read only = no`, `write only = yes`).
* `read` and `probe_commit` are read-only (`read only = yes`, `write only = no`).
* `remove` and committed batches are not exposed.

Dangerous rsync options (delete, inplace, links, permissions, ownership, ACLs,
xattrs, and similar) are refused. A single transfer lock serializes control and
rsync calls for the workspace.

## Limits

| Limit | Value | Linux | Android |
| --- | --- | --- | --- |
| Control request size | 64 KiB | `maxRequest` | transport buffer |
| Pending batches | 32 | `maxBatches` | journal keeps one active step |
| Inventory depth | 64 | `maxInventoryDepth` | `MAX_INVENTORY_DEPTH` |
| Inventory entries | 10,000 | `maxInventoryEntries` | `MAX_INVENTORY_ENTRIES` |
| Free space for staging | 50 MiB | `prepare` | — |
| Stale batch retention | 24 h | `prune` | — |
| Pairing QR lifetime | 180 s | `pairingQRTTL` | `PairingQrPayload` expiry |

The two inventory values are asserted by `TestProtocolLimits` in
`linux/internal/pares/control_test.go` and `WorkspaceProtocolTest.kt` in the
Android tests.

## Pairing

The QR payload is compact JSON:

```json
{"v":1,"h":"192.168.1.20","p":22,"u":"alice","fp":"<host-key-fingerprint>","k":"<temp-private-key>"}
```

* `h`, `p`, `u` are the Linux LAN address, SSH port, and desktop username.
* `fp` is the unpadded base64url SHA-256 of the decoded `ssh-ed25519` host key
  blob. Android compares it during the first handshake.
* `k` is the raw 64-byte Ed25519 private key in unpadded base64url. The matching
  public key is installed by Pares Setup as a single-use `authorized_keys`
  entry restricted to `pares-receiver --pair <session-id>`.
* `--pair` reads `{"publicKey": "ssh-ed25519 ..."}` from stdin, installs the
  permanent phone key, removes the temporary key, and answers with
  `{"ok": true, "hostPubKey": "ssh-ed25519 ..."}`.

## Safety invariants

* Paths are resolved component by component; every parent must be a real
  directory owned by the user, writable only by the user, and on the workspace
  filesystem.
* Only single-link regular files and directories are synchronized. Symlinks,
  hard links, devices, and sockets are rejected.
* Publication uses `renameat2(RENAME_NOREPLACE)`. The receiver refuses to start
  if the filesystem cannot guarantee no-clobber renames.
* A write or remove that replaces existing data first moves the original to
  `recovery/<batch-id>`. A failed commit, or an explicit `cancel`, restores it.
* Every staged and published item is re-hashed before and after the operation;
  a changed source or destination aborts the batch instead of overwriting.
