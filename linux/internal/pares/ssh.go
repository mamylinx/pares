package pares

import (
	"context"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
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
	output, err := commandOutput(ctx, 3*time.Second, "/usr/bin/systemctl", "show", "--property=ActiveState", "--property=Listen", "--value", "ssh.socket")
	port := 0
	if err == nil {
		port = portFromSocket(string(output))
	}
	if port == 0 {
		port = portFromConfig("/etc/ssh/sshd_config", "/etc/ssh/sshd_config.d")
	}
	if !regularFile("/usr/sbin/sshd") {
		return SSHStatus{port, SSHMissing, "OpenSSH Server is missing."}
	}
	if !regularFile("/usr/bin/rsync") {
		return SSHStatus{port, SSHDependency, "Install rsync using your system package manager."}
	}
	_, err = commandOutput(ctx, 4*time.Second, "/usr/bin/ssh-keyscan", "-t", "ed25519", "-T", "2", "-p", strconv.Itoa(port), "127.0.0.1")
	if err == nil {
		return SSHStatus{port, SSHListening, "SSH is listening locally. Verify from your phone."}
	}
	output, _ = commandOutput(ctx, 3*time.Second, "/usr/bin/systemctl", "show", "--property=ActiveState", "--value", "ssh.service", "sshd.service", "ssh.socket")
	states := strings.Fields(string(output))
	if len(states) > 0 {
		stopped := true
		for _, state := range states {
			stopped = stopped && state == "inactive"
		}
		if stopped {
			return SSHStatus{port, SSHInactive, "OpenSSH Server is installed. Its service is stopped."}
		}
	}
	return SSHStatus{port, SSHUnreachable, "SSH is not reachable on the local port. Check the service and listening address."}
}

func regularFile(path string) bool {
	info, err := os.Stat(path)
	return err == nil && info.Mode().IsRegular()
}

func HostKey() (string, error) {
	data, err := os.ReadFile("/etc/ssh/ssh_host_ed25519_key.pub")
	return strings.TrimSpace(string(data)), err
}

func ConfigureSSH(ctx context.Context, state SSHState) error {
	var args []string
	switch state {
	case SSHMissing, SSHDependency:
		for _, program := range []string{"/usr/bin/apt-get", "/usr/bin/dnf"} {
			if regularFile(program) {
				args = []string{program, "install", "-y", "openssh-server", "rsync"}
				break
			}
		}
		if len(args) == 0 {
			return errors.New("install OpenSSH Server and rsync using your system package manager")
		}
	case SSHInactive:
		unit := "sshd.service"
		if regularFile("/usr/bin/apt-get") {
			unit = "ssh.service"
		}
		args = []string{"/usr/bin/systemctl", "start", unit}
	default:
		return errors.New("there is no SSH system action for this status")
	}
	if !regularFile("/usr/bin/pkexec") {
		return errors.New("system authorization is unavailable; ask an administrator to complete SSH setup")
	}
	return exec.CommandContext(ctx, "/usr/bin/pkexec", args...).Run()
}
