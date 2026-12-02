#!/usr/bin/env bash
set -euo pipefail

usage() {
    cat <<'USAGE'
Usage: linux/build-packages.sh {deb|rpm|all} VERSION [OUTPUT_DIR]

Example: linux/build-packages.sh deb 0.1.0
Default output: build/linux-packages relative to the repository root.

deb  Requires dpkg, Go, a C compiler, and the Fyne desktop build libraries.
     Set DEB_MAINTAINER to 'Name <email>' to override
     the default maintainer from the latest commit.
rpm  Requires rpmbuild and the build dependencies in packaging/pares.spec.
all  Builds both Debian and RPM packages.
USAGE
}

die() {
    printf '%s\n' "$*" >&2
    exit 1
}

require_tool() {
    command -v "$1" >/dev/null || die "Required tool is missing: $1"
}

if [[ ${1:-} == --help || ${1:-} == -h ]]; then
    usage
    exit 0
fi
if (( $# < 2 || $# > 3 )); then
    usage >&2
    exit 2
fi

format=$1
version=$2
[[ $version =~ ^[0-9]+([.][0-9]+)*([~][[:alnum:].]+)?$ ]] ||
    die "Use a numeric version such as 0.1.0 or 0.1.0~rc1."
case "$format" in
    deb) require_tool dpkg; require_tool dpkg-deb; require_tool go ;;
    rpm) require_tool rpmbuild ;;
    all)
        require_tool dpkg
        require_tool dpkg-deb
        require_tool rpmbuild
        require_tool go
        ;;
    *) die "Unknown package format: $format" ;;
esac

root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
output=${3:-"$root/build/linux-packages"}
mkdir -p -- "$output"
output=$(cd -- "$output" && pwd)
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT

build_deb() {
    local stage="$work/deb"
    local architecture
    architecture=$(dpkg --print-architecture)
    local maintainer=${DEB_MAINTAINER:-}
    local maintainer_pattern='^[^<>[:cntrl:]]+ <[^ <>[:cntrl:]]+@[^ <>[:cntrl:]]+>$'

    if [[ -z $maintainer ]]; then
        maintainer=$(git -C "$root" log -1 --format='%an <%ae>' 2>/dev/null) ||
            die "Set DEB_MAINTAINER to 'Name <email>' when building outside Git."
    fi
    [[ $maintainer =~ $maintainer_pattern ]] ||
        die "Set DEB_MAINTAINER to 'Name <email>'."

    PARES_VERSION="$version" bash "$root/linux/packaging/install.sh" "$stage/usr" lib
    install -Dm0644 "$root/LICENSE" "$stage/usr/share/doc/pares/copyright"
    install -Dm0644 "$root/linux/cmd/pares-setup/assets/licenses/downloader.txt" \
        "$stage/usr/share/doc/pares/copyright.downloader"
    mkdir -p "$stage/DEBIAN"
    cat > "$stage/DEBIAN/control" <<CONTROL
Package: pares
Version: $version
Section: utils
Priority: optional
Architecture: $architecture
Maintainer: $maintainer
Depends: libc6, libgl1, libx11-6, libxcursor1, libxi6, libxinerama1, libxrandr2, libxxf86vm1, openssh-server, openssh-client, rsync, hicolor-icon-theme
Description: Pair an Android phone for local folder sync
 Pares Setup pairs one Android phone with a Linux workstation. The
 receiver synchronizes the selected folder over SSH.
CONTROL
    dpkg-deb --root-owner-group --build "$stage" "$output/pares_${version}_${architecture}.deb"
}

build_rpm() {
    local top="$work/rpm"
    local source="pares-$version"
    mkdir -p "$top"/{BUILD,BUILDROOT,RPMS,SOURCES,SPECS,SRPMS,tmp}
    (
        cd -- "$root"
        tar -czf "$top/SOURCES/$source.tar.gz" --transform="s,^,$source/," \
            LICENSE assets/branding/pares-google-play-icon.png \
            linux/go.mod linux/go.sum linux/cmd linux/internal linux/pares-setup.desktop \
            linux/packaging/install.sh
    )
    rpmbuild -bb --define "_topdir $top" --define "_tmppath $top/tmp" \
        --define "pares_version $version" \
        "$root/linux/packaging/pares.spec"
    install -m 0644 "$top"/RPMS/*/*.rpm "$output/"
}

case "$format" in
    deb) build_deb ;;
    rpm) build_rpm ;;
    all)
        build_deb
        build_rpm
        ;;
esac
