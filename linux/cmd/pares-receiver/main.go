package main

import (
	"errors"
	"fmt"
	"os"
	"os/exec"

	"github.com/mamylinx/pares/linux/internal/pares"
	"golang.org/x/sys/unix"
)

func main() {
	unix.Umask(0o077)
	if os.Geteuid() == 0 {
		fmt.Fprintln(os.Stderr, "Run Pares as your regular Linux user")
		os.Exit(1)
	}
	pairing := len(os.Args) == 3 && os.Args[1] == "--pair"
	if len(os.Args) != 2 && !pairing {
		os.Exit(1)
	}
	store, err := pares.NewStore("")
	if err == nil {
		store.Receiver, err = os.Executable()
	}
	if err == nil {
		if pairing {
			err = pares.Pair(store, os.Args[2], os.Stdin, os.Stdout)
		} else {
			err = pares.Receive(store, os.Args[1], os.Getenv("SSH_ORIGINAL_COMMAND"), os.Stdin, os.Stdout, os.Stderr)
		}
	}
	if err == nil {
		return
	}
	var exit *exec.ExitError
	if errors.As(err, &exit) && exit.ExitCode() > 0 {
		os.Exit(exit.ExitCode())
	}
	fmt.Fprintln(os.Stderr, "Pares receiver:", err)
	os.Exit(1)
}
