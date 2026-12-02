package pares

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"
)

type SSHState int

const (
	SSHMissing SSHState = iota
	SSHDependency
	SSHListening
	SSHInactive
	SSHUnreachable
)

type SSHStatus struct {
	Port    int
	State   SSHState
	Message string
}

var socketPort = regexp.MustCompile(`(?:^|:)([0-9]+)\s*(?:\(|$)`)

func commandOutput(parent context.Context, timeout time.Duration, program string, args ...string) ([]byte, error) {
	ctx, cancel := context.WithTimeout(parent, timeout)
	defer cancel()
	return exec.CommandContext(ctx, program, args...).Output()
}

func validPort(value string) int {
	port, err := strconv.Atoi(value)
	if err != nil || port < 1 || port > 65535 {
		return 0
	}
	return port
}

func portFromSocket(output string) int {
	lines := strings.Split(output, "\n")
	if strings.TrimSpace(lines[0]) == "active" {
		for _, line := range lines[1:] {
			if match := socketPort.FindStringSubmatch(strings.TrimSpace(line)); match != nil {
				if port := validPort(match[1]); port != 0 {
					return port
				}
			}
		}
	}
	return 0
}

func portFromConfig(main, dropIn string) int {
	files, _ := filepath.Glob(filepath.Join(dropIn, "*.conf"))
	for _, path := range append(files, main) {
		data, err := os.ReadFile(path)
		if err != nil {
			continue
		}
		for line := range strings.SplitSeq(string(data), "\n") {
			active, _, _ := strings.Cut(line, "#")
			fields := strings.Fields(active)
			if len(fields) > 0 && strings.EqualFold(fields[0], "match") {
				break
			}
			if len(fields) == 2 && strings.EqualFold(fields[0], "port") {
				if port := validPort(fields[1]); port != 0 {
					return port
				}
			}
		}
	}
	return 22
}

func CheckSSH(ctx context.Context) SSHStatus {
	var port int
	if systemctl, err := exec.LookPath("systemctl"); err == nil {
		if output, err := commandOutput(
			ctx,
			3*time.Second,
			systemctl,
			"show",
			"--property=ActiveState",
			"--property=Listen",
			"--value",
			"ssh.socket",
		); err == nil {
			port = portFromSocket(string(output))
		}
	}
	if port == 0 {
		port = portFromConfig("/etc/ssh/sshd_config", "/etc/ssh/sshd_config.d")
	}
	if !hasCommand("sshd") {
		return SSHStatus{
			Port:    port,
			State:   SSHMissing,
			Message: "OpenSSH Server is missing.",
		}
	}
	if !hasCommand("rsync") {
		return SSHStatus{
			Port:    port,
			State:   SSHDependency,
			Message: "Install rsync using your system package manager.",
		}
	}
	if keyscan, err := exec.LookPath("ssh-keyscan"); err == nil {
		if _, err := commandOutput(
			ctx,
			4*time.Second,
			keyscan,
			"-t",
			"ed25519",
			"-T",
			"2",
			"-p",
			strconv.Itoa(port),
			"127.0.0.1",
		); err == nil {
			return SSHStatus{
				Port:    port,
				State:   SSHListening,
				Message: "SSH is listening locally. Verify from your phone.",
			}
		}
	}
	if systemctl, err := exec.LookPath("systemctl"); err == nil {
		output, _ := commandOutput(
			ctx,
			3*time.Second,
			systemctl,
			"show",
			"--property=ActiveState",
			"--value",
			"ssh.service",
			"sshd.service",
			"ssh.socket",
		)
		states := strings.Fields(string(output))
		if len(states) > 0 {
			stopped := true
			for _, state := range states {
				stopped = stopped && state == "inactive"
			}
			if stopped {
				return SSHStatus{
					Port:    port,
					State:   SSHInactive,
					Message: "OpenSSH Server is installed. Its service is stopped.",
				}
			}
		}
	}
	return SSHStatus{
		Port:    port,
		State:   SSHUnreachable,
		Message: "SSH is not reachable on the local port. Check the service and listening address.",
	}
}

func hasCommand(name string) bool {
	if _, err := exec.LookPath(name); err == nil {
		return true
	}
	// Desktop sessions do not always include sbin directories in PATH.
	for _, dir := range []string{"/usr/sbin", "/sbin", "/usr/bin", "/bin"} {
		info, err := os.Stat(filepath.Join(dir, name))
		if err == nil && info.Mode().IsRegular() {
			return true
		}
	}
	return false
}

func HostKey() (string, error) {
	data, err := os.ReadFile("/etc/ssh/ssh_host_ed25519_key.pub")
	return strings.TrimSpace(string(data)), err
}

// HostKeyFingerprint returns the unpadded URL-safe Base64 SHA-256 digest of the
// decoded binary ssh-ed25519 host public key blob.
func HostKeyFingerprint() (string, error) {
	key, err := HostKey()
	if err != nil {
		return "", err
	}
	return HostKeyFingerprintFrom(key)
}

// HostKeyFingerprintFrom computes the unpadded URL-safe Base64 SHA-256 digest
// of the decoded binary ssh-ed25519 blob from an OpenSSH public key line.
func HostKeyFingerprintFrom(keyLine string) (string, error) {
	token, _, err := parseKey(keyLine)
	if err != nil {
		return "", err
	}
	raw, err := base64.StdEncoding.Strict().DecodeString(token)
	if err != nil {
		return "", err
	}
	sum := sha256.Sum256(raw)
	return base64.RawURLEncoding.EncodeToString(sum[:]), nil
}

func isIgnoredInterface(name string) bool {
	if name == "lo" {
		return true
	}
	for _, prefix := range []string{"docker", "virbr", "veth", "br-", "tun", "wg", "tailscale"} {
		if strings.HasPrefix(name, prefix) {
			return true
		}
	}
	return false
}

// PrimaryAddress selects the active LAN IPv4 (preferred) or IPv6 address,
// filtering out loopback, link-local, container/VM bridges, and VPN interfaces.
func PrimaryAddress() (string, error) {
	ifaces, err := net.Interfaces()
	if err != nil {
		return "", err
	}
	return primaryAddressFrom(ifaces, func(iface net.Interface) ([]net.Addr, error) {
		return iface.Addrs()
	})
}

func primaryAddressFrom(ifaces []net.Interface, addrsFor func(net.Interface) ([]net.Addr, error)) (string, error) {
	sorted := make([]net.Interface, 0, len(ifaces))
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 || isIgnoredInterface(iface.Name) {
			continue
		}
		sorted = append(sorted, iface)
	}
	sort.Slice(sorted, func(i, j int) bool {
		return sorted[i].Index < sorted[j].Index
	})

	var fallbackIPv6 string
	for _, iface := range sorted {
		addrs, err := addrsFor(iface)
		if err != nil {
			continue
		}
		for _, addr := range addrs {
			ipNet, ok := addr.(*net.IPNet)
			if !ok {
				continue
			}
			ip := ipNet.IP
			if ip == nil || ip.IsLoopback() || ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() || !ip.IsGlobalUnicast() {
				continue
			}
			if ip4 := ip.To4(); ip4 != nil {
				return ip4.String(), nil
			}
			if fallbackIPv6 == "" {
				fallbackIPv6 = ip.String()
			}
		}
	}
	if fallbackIPv6 != "" {
		return fallbackIPv6, nil
	}
	return "", errors.New("no active LAN network address found")
}

func ConfigureSSH(ctx context.Context, state SSHState) error {
	var args []string
	switch state {
	case SSHMissing, SSHDependency:
		for _, manager := range []string{"apt-get", "dnf"} {
			if program, err := exec.LookPath(manager); err == nil {
				args = []string{program, "install", "-y", "openssh-server", "rsync"}
				break
			}
		}
		if len(args) == 0 {
			return errors.New("install OpenSSH Server and rsync using your system package manager")
		}
	case SSHInactive:
		unit := "sshd.service"
		if hasCommand("apt-get") {
			unit = "ssh.service"
		}
		systemctl, err := exec.LookPath("systemctl")
		if err != nil {
			return errors.New("systemctl is unavailable; ask an administrator to start SSH")
		}
		args = []string{systemctl, "start", unit}
	default:
		return errors.New("there is no SSH system action for this status")
	}
	pkexec, err := exec.LookPath("pkexec")
	if err != nil {
		return errors.New("system authorization is unavailable; ask an administrator to complete SSH setup")
	}
	return exec.CommandContext(ctx, pkexec, args...).Run()
}
