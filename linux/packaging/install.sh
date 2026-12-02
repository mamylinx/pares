#!/usr/bin/env bash
set -euo pipefail

linux_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
prefix=$1
libdir=$2
private_dir="$prefix/$libdir/pares"

install -d "$prefix/bin" "$private_dir" "$prefix/share/applications"
private_dir=$(cd -- "$private_dir" && pwd)
if [[ $# -ge 3 ]]; then
    install -m 0755 "$3"/pares-{setup,receiver} "$private_dir/"
else
    (
        cd -- "$linux_dir"
        CGO_ENABLED=1 go build -buildvcs=false -trimpath \
            -ldflags "-X main.version=${PARES_VERSION:-}" -o "$private_dir/pares-setup" ./cmd/pares-setup
        CGO_ENABLED=0 go build -buildvcs=false -trimpath -o "$private_dir/pares-receiver" ./cmd/pares-receiver
    )
    chmod 0755 "$private_dir"/pares-{setup,receiver}
fi
install -m 0644 "$linux_dir/pares-setup.desktop" "$prefix/share/applications/"
install -Dm0644 "$linux_dir/../assets/branding/pares-google-play-icon.png" \
    "$prefix/share/icons/hicolor/512x512/apps/pares.png"
ln -sf "../$libdir/pares/pares-setup" "$prefix/bin/pares-setup"
