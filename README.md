# Pares

Private LAN file sync between one Android phone and one Linux workstation over the phone's current Wi-Fi. This repository holds the Android app in `app/`, the Linux setup app and receiver in `linux/`, and the designs and verification runbooks in `docs/`.

See [the shared-folder design](docs/designs/single-folder-bidirectional-sync.md) and [workspace verification](docs/testing/bidirectional-sync-checks.md).

Pares is licensed under the [MIT License](LICENSE). Third-party notices are available under **Info → Open-source licenses** in the Android app.

## Build and Sideload

1. Install Android SDK platform 35, build-tools 35.0.0, NDK 29.0.13846066, and JDK 17+.
2. Build the debug APK:
   ```bash
   ./gradlew assembleDebug
   ```
3. Install over USB (`adb`):
   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```
   For personal release signing, create `key.properties` (excluded in `.gitignore`) with `storeFile`, `storePassword`, `keyAlias`, and `keyPassword`.

## Shared Folder Setup

1. Install Python 3 with Tkinter (`python3-tk` on Ubuntu, `python3-tkinter` on RHEL) if your desktop lacks it. Launch Pares Setup with `./linux/pp-sync-setup` from this checkout as your regular user. Keep the checkout at this path while the phone key is installed.
2. Check SSH. If OpenSSH Server is missing, use **Install OpenSSH**. The system handles administrator authorization. Use a workstation where SSH is reachable from the office LAN and accepts the signed-in user's `~/.ssh/authorized_keys`. An administrator may need to make SSH reachable. The Linux app manages only its own entries.
3. Choose the Linux folder you want to sync. Use ordinary files and directories, with write access to the directories limited to your account. The receiver puts protected recovery data beside the folder on the same filesystem.
4. On Android, open **Setup**, grant storage and location permissions, choose the Android sync folder (defaults to `Documents/pp_sync`), and choose **Generate shared-folder key**. Copy the new public key to the Linux app and select **Install phone key**.
5. On Android, enter the Linux username and SSH port. Copy the workstation's SSH public host key from the workstation itself. The Linux app copies the default Ed25519 host key. A custom SSH service may use a different key. Setup shows the current **Wi-Fi SSID** and can fill **Host or IP** once the SSH port and host key are ready. You can enter the SSID and endpoint manually.
6. On Wi-Fi that can reach your workstation, choose **Verify shared folder**, then **Activate pairing**. Future syncs use the current Wi-Fi and still verify the paired workstation's SSH host key. You can close the Linux app.

You can switch the Android sync folder at any time from Setup without regenerating or reinstalling the SSH key on Linux; the app verifies the new Android folder and updates the pairing while keeping the existing key.

Additions and one-sided edits copy in either direction. When both versions differ, choose which one to overwrite with, rename one to keep both, or skip for now. If an item is deleted on one side, it is treated as non-existent on that side and automatically restored from the surviving side without prompting for review. Independent paths continue syncing.

Workspace overwrites retain the displaced version in `Documents/.pp-sync-workspace/<pairing>/recovery/` on Android or the hidden `.pp-sync-<key-fingerprint>/recovery/` directory beside the shared folder on Linux. A matching `.json` file gives the original relative path. Recovery copies are retained for manual cleanup. If a replacement is interrupted, **Sync now / Retry** resumes from the saved operation. **Stop retrying interrupted transfer** restores a displaced copy if its live path is still empty. A replacement can briefly leave the live path empty between the two verified renames.

## Verification

Follow [docs/testing/bidirectional-sync-checks.md](docs/testing/bidirectional-sync-checks.md) to verify:
- Native binary execution (`rsync`, `dbclient`, `dropbearkey`) via **Check Binaries**
- Cold and warm locked-screen automation launches (Tasker / Samsung Modes and Routines)
- Host-key pinning, forced-command confinement, cellular/VPN isolation, mid-transfer Wi-Fi drop, partial reuse, and recovery.
