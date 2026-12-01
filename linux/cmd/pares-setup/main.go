package main

import (
	"fmt"
	"os"
	"path/filepath"

	"fyne.io/fyne/v2"
	"fyne.io/fyne/v2/app"
	"fyne.io/fyne/v2/theme"
	"github.com/mamylinx/pares/linux/internal/pares"
	"golang.org/x/sys/unix"
)

func main() {
	if os.Geteuid() == 0 {
		fmt.Fprintln(os.Stderr, "Run Pares Setup as your regular Linux user")
		os.Exit(1)
	}
	unix.Umask(0o077)
	executable, err := os.Executable()
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	store, err := pares.NewStore(filepath.Join(filepath.Dir(executable), "pares-receiver"))
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}

	application := app.NewWithID("com.pares.setup")
	application.Settings().SetTheme(materialTheme{Theme: theme.DefaultTheme()})
	application.SetIcon(paresLogo)
	window := application.NewWindow("Pares Setup")
	setup := newSetup(window, store)
	window.Resize(fyne.NewSize(720, 884))
	window.CenterOnScreen()
	window.Show()
	setup.checkSSH()
	application.Run()
}
