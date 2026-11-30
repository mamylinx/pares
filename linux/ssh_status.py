"""Non-root checks for the local OpenSSH service."""

from pathlib import Path
import re
import subprocess


def detect_ssh_port(sshd_config=Path("/etc/ssh/sshd_config"), drop_in_dir=Path("/etc/ssh/sshd_config.d")):
    """Best-effort non-root detection of the configured local SSH port."""
    try:
        socket_info = subprocess.run(
            ["/usr/bin/systemctl", "show", "--property=ActiveState", "--property=Listen", "--value", "ssh.socket"],
            capture_output=True, text=True, timeout=3,
        )
        lines = socket_info.stdout.splitlines()
        if socket_info.returncode == 0 and lines and lines[0].strip() == "active":
            for line in lines[1:]:
                match = re.search(r"(?:^|:)(\d+)\s*(?:\(|$)", line.strip())
                if match and 1 <= (port := int(match[1])) <= 65535:
                    return port
    except (OSError, subprocess.SubprocessError):
        pass

    config_files = []
    if drop_in_dir.is_dir():
        config_files.extend(sorted(drop_in_dir.glob("*.conf")))
    config_files.append(sshd_config)

    for path in config_files:
        try:
            for raw_line in path.read_text(encoding="utf-8", errors="ignore").splitlines():
                line = raw_line.split("#", 1)[0].strip()
                if not line:
                    continue
                if re.match(r"(?i)^match\b", line):
                    break
                match = re.fullmatch(r"(?i)port\s+(\d+)", line)
                if match and 1 <= (port := int(match[1])) <= 65535:
                    return port
        except OSError:
            continue
    return 22


def ssh_status(port):
    if not Path("/usr/sbin/sshd").is_file():
        return "missing", "OpenSSH Server is missing"
    if not Path("/usr/bin/rsync").is_file():
        return "dependency", "Install rsync using your system package manager"
    result = subprocess.run(
        ["/usr/bin/ssh-keyscan", "-t", "ed25519", "-T", "2", "-p", str(port), "127.0.0.1"],
        capture_output=True, text=True, timeout=4,
    )
    if result.returncode == 0:
        return "listening", "SSH is listening locally. Verify from your phone."
    service = subprocess.run(
        ["/usr/bin/systemctl", "show", "--property=ActiveState", "--value",
         "ssh.service", "sshd.service", "ssh.socket"],
        capture_output=True, text=True, timeout=3,
    )
    if service.stdout.split() and all(state == "inactive" for state in service.stdout.split()):
        return "inactive", "OpenSSH Server is installed. Its service is stopped."
    return "unreachable", "SSH is not reachable on the local port. Check the service and listening address."
