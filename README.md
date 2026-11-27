# pp_sync

Private LAN file sync between an Android phone (`Documents/Inbox`) and a dedicated Linux workstation over office Wi-Fi using packaged `rsync` + Dropbear SSH (`dbclient`).

See [docs/designs/private-lan-file-sync.md](docs/designs/private-lan-file-sync.md) for the full design and [docs/testing/feasibility-checks.md](docs/testing/feasibility-checks.md) for the on-device Checkpoint 1 & 2 verification runbook.

## Build and Sideload

1. Ensure Android SDK (platform 35 / build-tools 35.0.0) and JDK 17+ are installed.
2. Build the debug APK:
   ```bash
   ./gradlew assembleDebug
   ```
3. Install over USB (`adb`):
   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```
   For personal release signing, create `key.properties` (excluded in `.gitignore`) with `storeFile`, `storePassword`, `keyAlias`, and `keyPassword`.

## Linux Workstation Receiver Setup

1. Create a dedicated unprivileged user (e.g., `pp-sync`) and an isolated receiver root on a single filesystem:
   ```bash
   sudo useradd -m -s /usr/sbin/nologin pp-sync
   sudo mkdir -p /srv/pp_sync/{Inbox,Partials,DatedTrash}
   sudo chown -R pp-sync:pp-sync /srv/pp_sync
   ```
2. On the phone, open **pp_sync**, tap **Generate Key** in Setup, and copy the `ssh-ed25519` public key.
3. Install the key in `/home/pp-sync/.ssh/authorized_keys` with forwarding and PTY disabled and `rrsync` forced:
   ```text
   no-port-forwarding,no-X11-forwarding,no-agent-forwarding,no-pty,command="rrsync /srv/pp_sync" ssh-ed25519 AAAA...
   ```
4. Restrict inbound SSH (`22/tcp`) in your workstation firewall to the office LAN subnet and configure `sshd_config` for key-only authentication.

## Pairing and Wi-Fi Route Check

1. Obtain the workstation's SSH public host key directly from the workstation console (e.g., `/etc/ssh/ssh_host_ed25519_key.pub`).
2. Enter the **Office Wi-Fi SSID**, **Workstation Host / IP**, **SSH User** (`pp-sync`), **Port** (`22`), and **Workstation SSH Host Public Key** in the app's Setup card, then tap **Save Pairing**.
3. Grant **All-Files Access** and **Location** permissions (Location Services must be enabled for Android to read the Wi-Fi SSID).
4. Verify with cellular data and VPN active that the workstation sees the connection coming from the phone's office Wi-Fi LAN IP (`ss -tnp | grep :22`).

## Restoring Files and Pruning Dated Trash

- Replaced files on the workstation are preserved in `/srv/pp_sync/DatedTrash/<YYYY-MM-DD>-<runId>/`.
- To restore a file, copy it back from `DatedTrash/<date>-<runId>/` into `Inbox/` outside an active sync run.
- Prune `DatedTrash/` and stale `Partials/` only between active sync runs after confirming your retention policy and restore workflow.

## Verification

Follow [docs/testing/feasibility-checks.md](docs/testing/feasibility-checks.md) to verify:
- Native binary execution (`rsync`, `dbclient`, `dropbearkey`) via **Check Binaries**
- Cold and warm locked-screen automation launches (Tasker / Samsung Modes and Routines)
- Host-key pinning, `rrsync` confinement, cellular/VPN isolation, mid-transfer Wi-Fi drop, partial reuse, and dated-trash restore.
