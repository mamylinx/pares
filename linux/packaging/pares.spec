# RPM debugedit cannot process the DWARF emitted by some Go versions.
%global debug_package %{nil}

Name:           pares
Version:        %{pares_version}
Release:        1%{?dist}
Summary:        Pair an Android phone for local folder sync
License:        MIT
Source0:        %{name}-%{version}.tar.gz
BuildRequires:  desktop-file-utils
BuildRequires:  gcc
BuildRequires:  golang >= 1.24
BuildRequires:  pkgconf-pkg-config
BuildRequires:  mesa-libGL-devel
BuildRequires:  libX11-devel
BuildRequires:  libXcursor-devel
BuildRequires:  libXi-devel
BuildRequires:  libXinerama-devel
BuildRequires:  libXrandr-devel
BuildRequires:  libXxf86vm-devel
Requires:       openssh-server
Requires:       openssh-clients
Requires:       rsync
Requires:       hicolor-icon-theme
Requires:       libXcursor
Requires:       libXi
Requires:       libXinerama
Requires:       libXrandr
Requires:       libXxf86vm

%description
Pares Setup pairs one Android phone with a Linux workstation. The
receiver synchronizes the selected folder over SSH.

%prep
%setup -q

%build
cd linux
CGO_ENABLED=1 go build -buildvcs=false -trimpath -ldflags "-X main.version=%{version}" -o pares-setup ./cmd/pares-setup
CGO_ENABLED=0 go build -buildvcs=false -trimpath -o pares-receiver ./cmd/pares-receiver

%install
prefix="%{_prefix}"
libexec="%{_libexecdir}"
bash linux/packaging/install.sh "%{buildroot}$prefix" "${libexec#"$prefix"/}" linux

%check
(cd linux && go test ./...)
desktop-file-validate "%{buildroot}%{_datadir}/applications/pares-setup.desktop"

%files
%license LICENSE
%license linux/cmd/pares-setup/assets/licenses/downloader.txt
%{_bindir}/pares-setup
%{_libexecdir}/pares/
%{_datadir}/applications/pares-setup.desktop
%{_datadir}/icons/hicolor/512x512/apps/pares.png
