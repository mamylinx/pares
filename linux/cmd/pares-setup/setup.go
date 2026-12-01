package main

import (
	"context"
	"fmt"
	"image/color"
	"strings"

	"fyne.io/fyne/v2"
	"fyne.io/fyne/v2/canvas"
	"fyne.io/fyne/v2/container"
	"fyne.io/fyne/v2/dialog"
	"fyne.io/fyne/v2/layout"
	"fyne.io/fyne/v2/storage"
	"fyne.io/fyne/v2/theme"
	"fyne.io/fyne/v2/widget"
	"github.com/mamylinx/pares/linux/internal/pares"
)

type setup struct {
	window fyne.Window
	store  pares.Store
	ctx    context.Context

	folder string
	keys   []string
	index  int
	ssh    pares.SSHStatus
	busy   bool

	folderPath, sshPort, sshStatus, emptyKeys, status *widget.Label
	publicKey                                         *widget.Entry
	keyList                                           *widget.List
	choose, check, configure, install, remove         *widget.Button
	configureAction                                   fyne.CanvasObject
}

func newSetup(window fyne.Window, store pares.Store) *setup {
	ctx, cancel := context.WithCancel(context.Background())
	window.SetOnClosed(cancel)
	s := &setup{window: window, store: store, ctx: ctx, index: -1, folder: store.SelectedFolder()}

	s.status = wrappedLabel("")
	s.status.Hide()
	title := heading("Pares Setup", theme.SizeNameHeadingText)
	panels := container.New(layout.NewCustomPaddedVBoxLayout(12),
		title, s.folderPanel(), s.sshPanel(), s.phonePanel(), s.status)
	window.SetContent(container.NewVScroll(container.New(layout.NewCustomPaddedLayout(16, 16, 20, 20), panels)))
	s.updateFolder()
	if err := s.refreshKeys(""); err != nil {
		s.report(err.Error())
	}
	s.updateButtons()
	return s
}

func wrappedLabel(text string) *widget.Label {
	label := widget.NewLabel(text)
	label.Wrapping = fyne.TextWrapWord
	return label
}

func (s *setup) folderPanel() fyne.CanvasObject {
	s.folderPath = widget.NewLabel("")
	s.folderPath.Truncation = fyne.TextTruncateEllipsis
	s.choose = widget.NewButtonWithIcon("Choose folder", theme.FolderOpenIcon(), s.chooseFolder)
	return panel(container.NewVBox(
		heading("Sync folder", theme.SizeNameSubHeadingText),
		container.NewBorder(nil, nil, nil, pill(s.choose), s.folderPath),
	))
}

func (s *setup) sshPanel() fyne.CanvasObject {
	s.sshStatus = wrappedLabel("Checking SSH…")
	s.sshPort = widget.NewLabel("")
	s.check = widget.NewButtonWithIcon("Check SSH", theme.ViewRefreshIcon(), s.checkSSH)
	hostKey := widget.NewButtonWithIcon("Copy SSH host key", theme.ContentCopyIcon(), s.copyHostKey)
	s.configure = widget.NewButton("Install OpenSSH", s.configureSSH)
	s.configureAction = pill(s.configure)
	s.configureAction.Hide()
	return panel(container.NewVBox(
		container.NewBorder(nil, nil, nil, s.sshPort, heading("SSH connection", theme.SizeNameSubHeadingText)),
		s.sshStatus,
		container.NewHBox(pill(s.check), pill(hostKey), s.configureAction),
	))
}

func (s *setup) phonePanel() fyne.CanvasObject {
	s.publicKey = widget.NewEntry()
	s.publicKey.SetPlaceHolder("ssh-ed25519 …")
	s.publicKey.OnChanged = func(string) { s.updateButtons() }
	s.publicKey.OnSubmitted = func(string) {
		if !s.install.Disabled() {
			s.installKey()
		}
	}
	s.install = widget.NewButton("Install phone key", s.installKey)
	s.install.Importance = widget.HighImportance
	s.remove = widget.NewButtonWithIcon("Remove selected key", theme.DeleteIcon(), s.removeKey)
	s.remove.Importance = widget.LowImportance

	s.keyList = widget.NewList(
		func() int { return len(s.keys) },
		func() fyne.CanvasObject {
			label := widget.NewLabel("")
			label.TextStyle.Monospace = true
			label.Truncation = fyne.TextTruncateEllipsis
			return label
		},
		func(index widget.ListItemID, object fyne.CanvasObject) {
			object.(*widget.Label).SetText(s.keys[index])
		},
	)
	s.keyList.OnSelected = func(index widget.ListItemID) {
		s.index = index
		s.updateButtons()
	}
	s.keyList.OnUnselected = func(widget.ListItemID) {
		s.index = -1
		s.updateButtons()
	}
	s.emptyKeys = widget.NewLabel("No phone keys installed.")
	listHeight := canvas.NewRectangle(color.Transparent)
	listHeight.SetMinSize(fyne.NewSize(0, 76))
	list := container.NewStack(listHeight, s.keyList)
	return panel(container.NewVBox(
		heading("Pair your phone", theme.SizeNameSubHeadingText),
		outlineEntry(s.publicKey, "Android public key", pill(s.install)),
		widget.NewSeparator(),
		container.NewBorder(nil, nil, nil, pill(s.remove), widget.NewLabel("Managed keys")),
		container.NewStack(s.emptyKeys, list),
	))
}

func (s *setup) report(text string) {
	s.status.SetText(text)
	s.status.Show()
}

func (s *setup) updateButtons() {
	setEnabled(s.choose, !s.busy)
	setEnabled(s.check, !s.busy)
	setEnabled(s.configure, !s.busy)
	setEnabled(s.install, !s.busy && s.folder != "" && s.ssh.State == pares.SSHListening && strings.TrimSpace(s.publicKey.Text) != "")
	setEnabled(s.remove, !s.busy && s.index >= 0)
}

func setEnabled(button *widget.Button, enabled bool) {
	if enabled {
		button.Enable()
	} else {
		button.Disable()
	}
}

func (s *setup) updateFolder() {
	if s.folder == "" {
		s.folderPath.SetText("No sync folder selected")
	} else {
		s.folderPath.SetText(s.folder)
	}
}

func (s *setup) chooseFolder() {
	picker := dialog.NewFolderOpen(func(uri fyne.ListableURI, err error) {
		if err == nil && uri == nil {
			return
		}
		var folder string
		if err == nil {
			folder, err = s.store.SelectFolder(uri.Path())
		}
		if err != nil {
			s.report("Could not select the sync folder. " + err.Error())
			return
		}
		s.folder = folder
		s.updateFolder()
		s.updateButtons()
		s.report("This folder syncs in both directions after you pair your phone.")
	}, s.window)
	picker.SetTitleText("Choose sync folder")
	for _, path := range []string{s.folder, s.store.Home} {
		if path != "" {
			if location, err := storage.ListerForURI(storage.NewFileURI(path)); err == nil {
				picker.SetLocation(location)
				break
			}
		}
	}
	picker.Resize(fyne.NewSize(620, 480))
	picker.Show()
}

func (s *setup) refreshKeys(selected string) error {
	keys, err := s.store.ManagedKeys()
	if err != nil {
		return err
	}
	s.keyList.UnselectAll()
	s.keys = keys
	s.index = -1
	if len(keys) == 0 {
		s.keyList.Hide()
		s.emptyKeys.Show()
	} else {
		s.emptyKeys.Hide()
		s.keyList.Show()
	}
	s.keyList.Refresh()
	for index, key := range keys {
		if key == selected {
			s.keyList.Select(index)
			break
		}
	}
	s.updateButtons()
	return nil
}

func (s *setup) updateSSH(status pares.SSHStatus) {
	s.ssh = status
	s.sshPort.SetText(fmt.Sprintf("Port %d", status.Port))
	s.sshStatus.SetText(status.Message)
	switch status.State {
	case pares.SSHMissing:
		s.configure.SetText("Install OpenSSH")
		s.configureAction.Show()
	case pares.SSHDependency:
		s.configure.SetText("Install rsync")
		s.configureAction.Show()
	case pares.SSHInactive:
		s.configure.SetText("Start SSH")
		s.configureAction.Show()
	default:
		s.configureAction.Hide()
	}
}

func (s *setup) startWork() {
	s.busy = true
	s.updateButtons()
}

func (s *setup) finishWork(update func()) {
	if s.ctx.Err() == nil {
		fyne.Do(func() {
			s.busy = false
			update()
			s.updateButtons()
		})
	}
}

func (s *setup) checkSSH() {
	s.startWork()
	s.sshStatus.SetText("Checking SSH…")
	go func() {
		status := pares.CheckSSH(s.ctx)
		s.finishWork(func() { s.updateSSH(status) })
	}()
}

func (s *setup) copyHostKey() {
	key, err := pares.HostKey()
	if err != nil {
		s.report("Could not read the SSH host key. " + err.Error())
		return
	}
	s.window.Clipboard().SetContent(key)
	s.report("Copied the workstation’s default Ed25519 host key. Custom SSH services may use another key.")
}

func (s *setup) configureSSH() {
	state, title := s.ssh.State, s.configure.Text
	message := "Install OpenSSH Server and rsync using your system package manager?"
	if state == pares.SSHInactive {
		message = "Ask the system to start the OpenSSH service?"
	}
	dialog.ShowConfirm(title, message, func(confirmed bool) {
		if !confirmed {
			return
		}
		s.startWork()
		s.report("Waiting for system authorization…")
		go func() {
			err := pares.ConfigureSSH(s.ctx, state)
			status := pares.CheckSSH(s.ctx)
			s.finishWork(func() {
				s.updateSSH(status)
				if err != nil {
					s.report("System action canceled or failed. " + err.Error())
				} else {
					s.report("System action completed.")
				}
			})
		}()
	}, s.window)
}

func (s *setup) installKey() {
	root, value := s.folder, s.publicKey.Text
	s.startWork()
	s.report("Checking SSH before installing the phone key…")
	go func() {
		status := pares.CheckSSH(s.ctx)
		var key string
		var err error
		if status.State == pares.SSHListening && s.ctx.Err() == nil {
			key, err = s.store.InstallKey(root, value)
		}
		s.finishWork(func() {
			s.updateSSH(status)
			switch {
			case err != nil:
				s.report("Could not install the phone key. " + err.Error())
			case status.State != pares.SSHListening:
				s.report("Check SSH availability before installing a phone key.")
			default:
				s.publicKey.SetText("")
				if err := s.refreshKeys(key); err != nil {
					s.report("Phone key installed. Could not refresh managed keys. " + err.Error())
					return
				}
				s.report("Phone key installed. Verify both directions in Android Setup.")
			}
		})
	}()
}

func (s *setup) removeKey() {
	if s.index < 0 || s.index >= len(s.keys) {
		return
	}
	key := s.keys[s.index]
	dialog.ShowConfirm("Remove phone key", "Revoke new connections from this phone?", func(confirmed bool) {
		if !confirmed {
			return
		}
		s.startWork()
		go func() {
			err := s.store.RemoveKey(key)
			s.finishWork(func() {
				if err != nil {
					s.report("Could not remove the phone key. " + err.Error())
					return
				}
				if err := s.refreshKeys(""); err != nil {
					s.report("Phone key removed. Could not refresh managed keys. " + err.Error())
					return
				}
				s.report("Phone key removed.")
			})
		}()
	}, s.window)
}
