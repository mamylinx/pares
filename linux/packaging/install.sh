#!/usr/bin/env bash
set -euo pipefail

linux_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
prefix=$1
libdir=$2
private_dir="$prefix/$libdir/pares"

install -d "$prefix/bin" "$private_dir" "$prefix/share/applications"
install -m 0755 "$linux_dir"/pares-{setup,receiver} "$private_dir/"
install -m 0644 "$linux_dir"/*.py "$private_dir/"
install -m 0644 "$linux_dir/pares-setup.desktop" "$prefix/share/applications/"
install -Dm0644 "$linux_dir/../assets/branding/pares-google-play-icon.png" \
    "$prefix/share/icons/hicolor/512x512/apps/pares.png"
ln -s "../$libdir/pares/pares-setup" "$prefix/bin/pares-setup"
