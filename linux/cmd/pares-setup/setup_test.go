package main

import (
	"path/filepath"
	"testing"

	"fyne.io/fyne/v2"
	"fyne.io/fyne/v2/test"
	"github.com/mamylinx/pares/linux/internal/pares"
)

func TestSetupFitsDefaultWidth(t *testing.T) {
	app := test.NewApp()
	app.Settings().SetTheme(downloaderTheme{})
	window := app.NewWindow("Pares Setup")
	t.Cleanup(window.Close)
	home := t.TempDir()
	store := pares.Store{
		Home:       home,
		Config:     filepath.Join(home, ".config", "pares"),
		Authorized: filepath.Join(home, ".ssh", "authorized_keys"),
	}
	setup := newSetup(window, store)
	if width := window.Content().MinSize().Width; width > setupWidth {
		t.Errorf("minimum width while checking SSH = %g, want at most %g", width, float32(setupWidth))
	}
	for _, state := range []pares.SSHState{
		pares.SSHMissing, pares.SSHDependency, pares.SSHListening, pares.SSHInactive, pares.SSHUnreachable,
	} {
		setup.updateSSH(pares.SSHStatus{Port: 22, State: state})
		if width := window.Content().MinSize().Width; width > setupWidth {
			t.Errorf("minimum width in SSH state %d = %g, want at most %g", state, width, float32(setupWidth))
		}
	}

	window.Resize(fyne.NewSize(setupWidth, 240))
	listening := pares.SSHStatus{Port: 22, State: pares.SSHListening, Message: "SSH is listening locally."}
	setup.updateSSH(listening)
	readyHeight := setup.content.Content.Size().Height
	setup.updateSSH(pares.SSHStatus{Port: 22, State: pares.SSHInactive, Message: "SSH is stopped."})
	if height := setup.content.Content.Size().Height; !setup.configureAction.Visible() || height <= readyHeight {
		t.Fatalf("SSH warning with action should expand scroll content from %g, got %g", readyHeight, height)
	}
	setup.content.ScrollToBottom()
	setup.updateSSH(listening)
	if height := setup.content.Content.Size().Height; setup.configureAction.Visible() || height != readyHeight {
		t.Errorf("SSH ready should restore the scroll content height to %g, got %g", readyHeight, height)
	}
}

func TestManagedKeyClickTogglesSelection(t *testing.T) {
	app := test.NewTempApp(t)
	app.Settings().SetTheme(downloaderTheme{})
	window := app.NewWindow("Pares Setup")
	t.Cleanup(window.Close)
	home := t.TempDir()
	setup := newSetup(window, pares.Store{
		Home:       home,
		Config:     filepath.Join(home, ".config", "pares"),
		Authorized: filepath.Join(home, ".ssh", "authorized_keys"),
	})
	window.Resize(fyne.NewSize(setupWidth, setupHeight))
	setup.keys = []string{"first key", "second key"}
	setup.emptyKeys.Hide()
	setup.keyList.Show()
	setup.keyList.Refresh()
	setup.content.Refresh()

	firstRow := app.Driver().AbsolutePositionForObject(setup.keyList).AddXY(18, 18)
	test.TapCanvas(window.Canvas(), firstRow)
	if setup.index != 0 || setup.remove.Disabled() {
		t.Fatal("clicking a managed key should select it and enable removal")
	}
	test.TapCanvas(window.Canvas(), firstRow)
	if setup.index != -1 || !setup.remove.Disabled() {
		t.Fatal("clicking the selected key again should clear selection and disable removal")
	}
}
