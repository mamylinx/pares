# Pares on Linux

Pares Setup pairs an Android phone with a dedicated sync folder. The setup window uses Fyne’s default fonts and Downloader’s light and dark design system. The receiver runs headlessly as an OpenSSH forced command and uses rsync for transfers. [Downloader source](https://github.com/mohsenm4/downloader/tree/173a40d5a8c5adec6c317f184f0139de8503ad85/internal/interface/ui)

## Build and run

Use Go 1.24 or later, a C compiler, `pkg-config`, and the OpenGL and X11 development libraries for Fyne. On Debian and Ubuntu, install `gcc`, `pkg-config`, `libgl1-mesa-dev`, and `xorg-dev`. The RPM spec lists the equivalent Fedora dependencies. [Fyne prerequisites](https://docs.fyne.io/started/quick/)

From `linux/`, build both executables into the same directory and launch Setup as your regular Linux user.

```sh
go test ./...
mkdir -p build
CGO_ENABLED=1 go build -o build/pares-setup ./cmd/pares-setup
CGO_ENABLED=0 go build -o build/pares-receiver ./cmd/pares-receiver
./build/pares-setup
```

Keep the receiver at the path used during pairing. SSH records that absolute path when Setup installs a phone key. OpenSSH Server, OpenSSH client tools, and rsync are required to sync.

## Build packages

```sh
./build-packages.sh deb 0.1.0 build/packages
./build-packages.sh rpm 0.1.0 build/packages
```

Build each package on its target distribution and architecture. The packages retain their existing receiver installation paths, settings format, and Android workspace protocol so phones paired with an earlier package can continue syncing after an in-place upgrade.
