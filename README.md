<p align="center">
  <img src="assets/branding/pares-google-play-icon.png" alt="Pares logo" width="112" height="112">
</p>

<h1 align="center">Pares</h1>

<p align="center"><strong>Sync one folder between an Android phone and a Linux workstation over Wi-Fi.</strong></p>

Copying a document to your phone is easy. Once you edit it there, you have to remember which copy is current and move it back. Pares gives the two devices a shared workspace. Save a file on either device and run a sync to bring the other copy up to date. Files travel directly between the phone and workstation over SSH, so there’s no cloud account or hosted storage to set up.

Pares remembers the last version both devices shared. It copies new files and one-sided edits automatically, and asks you to choose when both copies have changed. The phone verifies the workstation’s SSH host key, and the phone’s own key can only run the Pares receiver for the selected Linux folder.

## Get started

You’ll need an Android 11 or newer phone and a Linux workstation with Python 3, Tkinter, OpenSSH Server, and rsync. The workstation’s SSH port must be reachable from the phone’s Wi-Fi network.

### Build and install the Android app

Install JDK 21, Android SDK Platform 35, Android NDK `29.0.13846066`, and Android SDK Platform-Tools. Enable USB debugging on the phone, plug it in, and run these commands from the repository root.

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

For a release build signed with your own key, create a local `key.properties` file with `storeFile`, `storePassword`, `keyAlias`, and `keyPassword`. Git ignores this file.

### Pair the folders

On the workstation, run Pares Setup as your regular Linux user.

```bash
./linux/pares-setup
```

1. Select the Linux folder and click **Check SSH**. Use **Install OpenSSH** or **Start SSH** if offered. The system handles administrator authorization.
2. In the Android app, open **Setup**, grant the requested storage and location permissions, and choose a folder. The default is `Documents/pares`. Tap **Generate shared-folder key**.
3. Copy the phone’s public key into Pares Setup on Linux and click **Install phone key**. Keep the Linux checkout at the same path while the key is installed. The key’s SSH command points to the receiver in that checkout.
4. In Android **Setup**, enter the Linux username and SSH port. Use **Copy SSH host key** on the workstation to get its default Ed25519 public host key, then paste it into **Host public key** on Android. If you use a custom SSH service, get the public host key for that service. Enter **Host or IP** if Pares leaves it blank.
5. On Wi-Fi that can reach the workstation, tap **Verify shared folder**, then **Activate pairing**. You can close the Linux setup window after pairing.

## What happens when you sync

| What changed | What Pares does |
| --- | --- |
| You added a file or edited it on one device | Copies it to the other device. |
| You edited the same file on both devices | Offers to use either version, rename one to keep both, or skip the file. Other files continue syncing. |
| You deleted a file on one device | Restores it from the surviving copy. To remove a synced file, delete it from both folders before the next sync. |
| A replacement was interrupted | **Sync now** resumes the saved operation. **Stop retrying interrupted transfer** restores the displaced copy if its original path is still empty. |

Once paired, open Pares to start a sync or tap **Sync now**. To find a version displaced by an overwrite, look in the hidden recovery directory beside the selected folder. On Android it’s `.pares-workspace/<pairing>/recovery/`. On Linux it’s `.pares-<key-fingerprint>/recovery/`. Each recovery entry has a JSON file with its original relative path. Recovery copies stay there until you remove them.

## Contributing

The Android app lives in [`app/`](app/). The Linux setup app, receiver, and tests live in [`linux/`](linux/). Run the receiver tests from the repository root.

```bash
python3 -m unittest discover -s linux/tests
```

To check a pairing end to end, create a different test file in each folder and sync. Both files should appear on both devices. Then edit the same file on both devices and confirm that Pares asks which version to keep.

## License

Pares uses the [MIT License](LICENSE). The Android app lists bundled third-party licenses under **Info → Open-source licenses**.
