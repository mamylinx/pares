<p align="center">
  <img src="assets/branding/pares-google-play-icon.png" alt="Pares logo" width="112" height="112">
</p>

<h1 align="center">Pares</h1>

<p align="center"><strong>Private, two-way folder sync for Android and Linux.</strong></p>

Edit a file on your phone, tap **Sync now**, and open the updated copy on Linux. Edits you make on Linux sync back the same way.

Choose one folder on each device. Your files travel directly between them over Wi-Fi using SSH and stay on your own devices.

## Screenshots

<p align="center">
  <img src="assets/screenshot/Desktop.png" alt="Pares Setup on Linux showing the pairing QR code" width="280">
  <img src="assets/screenshot/mobile_1_Pares.jpg" alt="Pares on Android showing sync status and recent runs" width="159">
  <img src="assets/screenshot/mobile_2_Pares.jpg" alt="Pares on Android showing pairing and folder settings" width="159">
</p>

## Get started

You’ll need an Android 11 or newer phone and a Linux computer that the phone can reach over Wi-Fi.

Signed apk is available [here]([#build-the-android-app](https://github.com/mamylinx/pares/releases/download/v0.1.0/pares-0.1.0-release.apk)).

### Install on Linux

Download the package for your distribution from [GitHub Releases](https://github.com/mamylinx/pares/releases). Open a terminal in the folder where you saved it and use the filename you downloaded.

**Debian or Ubuntu**

```bash
sudo apt install ./pares_0.1.0_amd64.deb
```

**Fedora**

```bash
sudo dnf install ./pares-0.1.0-1.x86_64.rpm
```

APT and DNF install any missing OpenSSH server, OpenSSH client, and rsync packages from your configured repositories. After installing, open **Pares Setup** from your application menu.

### Connect your phone and computer

1. **On Linux**, open **Pares Setup** to check SSH automatically. If OpenSSH Server is missing, install it with your package manager and reopen Pares Setup. If SSH is stopped, click **Start SSH**. Once SSH is listening, choose the folder you want to sync and click **Show Pairing QR**.
2. **On Android**, open **Setup**, allow storage and location access, and choose a folder. The default is `Documents/pares`.
3. Tap **Scan Setup QR**, allow camera access if prompted, and scan the QR code shown in Pares Setup on Linux. Pares pairs and verifies the shared folder over SSH automatically.

## What happens to your files

- **New files and one-sided edits** copy to the other device when you sync.
- **Two different edits** go into **Needs review**. Choose a version, rename one to keep both, or skip the file and let the rest of the folder sync.
- **A file deleted on one device** comes back from the other device. To remove it, delete it from both folders before the next sync.
- **An interrupted transfer** resumes when you tap **Sync now**. If Pares already moved a file out of the way, **Stop retrying interrupted transfer** can put it back when its original location is empty.

When Pares replaces a file, it saves the previous version in a hidden recovery directory beside the sync folder. Look for `.pares-workspace/<pairing>/recovery/` on Android or `.pares-<key-fingerprint>/recovery/` on Linux. The JSON file beside each recovery copy gives its original path.

## Build the Android app

Install JDK 21, Android SDK Platform 35, Android NDK `29.0.13846066`, and Android SDK Platform-Tools. Enable USB debugging on your phone, plug it in, and run these commands from the repository root.

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

To sign a release with your own key, set `storeFile`, `storePassword`, `keyAlias`, and `keyPassword` in the local `key.properties` file. Git ignores this file.

## Contribute

The Android app is in [`pares/`](pares/). The Linux setup app, receiver, and packaging scripts are in [`linux/`](linux/). Run the receiver tests from the repository root.

```bash
python3 -m unittest discover -s linux/tests
```

To try a sync, create a different test file on each device and check that both files appear in both folders. Then edit the same file on both devices and check that Pares asks you to choose a version.

## License

Pares uses the [MIT License](LICENSE). Find third-party licenses in the Android app under **Info → Open-source licenses**.
