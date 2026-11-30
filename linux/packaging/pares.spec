Name:           pares
Version:        %{pares_version}
Release:        1%{?dist}
Summary:        Pair an Android phone for local folder sync
License:        MIT
Source0:        %{name}-%{version}.tar.gz
BuildArch:      noarch
BuildRequires:  desktop-file-utils
BuildRequires:  python3
Requires:       python3 >= 3.9
Requires:       python3-tkinter
Requires:       openssh-server
Requires:       openssh-clients
Requires:       rsync
Requires:       hicolor-icon-theme

%description
Pares Setup pairs one Android phone with a Linux workstation. The
receiver synchronizes the selected folder over SSH.

%prep
%setup -q

%install
prefix="%{_prefix}"
libexec="%{_libexecdir}"
bash linux/packaging/install.sh "%{buildroot}$prefix" "${libexec#"$prefix"/}"

%check
python3 -B -m unittest discover -s linux/tests
desktop-file-validate "%{buildroot}%{_datadir}/applications/pares-setup.desktop"

%files
%license LICENSE
%{_bindir}/pares-setup
%{_libexecdir}/pares/
%{_datadir}/applications/pares-setup.desktop
%{_datadir}/icons/hicolor/512x512/apps/pares.png
