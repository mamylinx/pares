package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"os/user"
	"strconv"
	"time"

	"fyne.io/fyne/v2"
	"fyne.io/fyne/v2/canvas"
	"fyne.io/fyne/v2/container"
	"fyne.io/fyne/v2/dialog"
	"fyne.io/fyne/v2/layout"
	"fyne.io/fyne/v2/storage"
	"fyne.io/fyne/v2/theme"
	"fyne.io/fyne/v2/widget"
	"github.com/mamylinx/pares/linux/internal/pares"
	qrcode "github.com/skip2/go-qrcode"
)

const (
	setupSpacing = 26
	pairingQRTTL = 180 * time.Second
)

type setup struct {
	statusArea fyne.CanvasObject
	window     fyne.Window
	store      pares.Store
	ctx        context.Context

	folder      string
	keys        []string
	index       int
	ssh         pares.SSHStatus
	busy        bool
	qrSessionID string
	qrCancel    context.CancelFunc

	folderPath, sshStatus, status, qrMeta             *widget.Label
	phoneStatus, sshTitle, sshPort, keyCount          *canvas.Text
	phoneStatusDot                                    *canvas.Circle
	sshTile, sshIconFrame                             *canvas.Rectangle
	sshIconLines                                      []*canvas.Line
	qrImage                                           *canvas.Image
	qrDialog                                          dialog.Dialog
	keyList                                           *widget.List
	choose, check, configure, showQR, regenQR, remove *widget.Button
	emptyKeys, keyListArea, configureAction           fyne.CanvasObject
}

func newSetup(window fyne.Window, store pares.Store) *setup {
	ctx, cancel := context.WithCancel(context.Background())
	s := &setup{window: window, store: store, ctx: ctx, index: -1, folder: store.SelectedFolder()}
	window.SetOnClosed(func() {
		s.stopQRSession()
		cancel()
	})

	s.status = wrappedLabel("")
	closeButton := widget.NewButtonWithIcon("", theme.CancelIcon(), func() {
		s.statusArea.Hide()
	})
	closeButton.Importance = widget.LowImportance
	message := container.NewBorder(nil, nil, nil, container.NewVBox(closeButton), s.status)
	const notificationRadius = 14
	card := sized(320, 0, container.NewStack(
		cardShadow(notificationRadius),
		rounded(cardBackground, notificationRadius, false),
		inset(message, 8, 8, 12, 8),
	))
	bottomRight := container.NewHBox(
		layout.NewSpacer(),
		inset(card, 0, setupSpacing, 0, setupSpacing),
	)
	s.statusArea = container.NewBorder(nil, bottomRight, nil, nil)
	s.statusArea.Hide()

	panels := column(setupSpacing, s.header(), s.folderPanel(), s.sshPanel(), s.phonePanel())
	content := container.NewVScroll(inset(panels, setupSpacing, setupSpacing, 41, 41))
	window.SetPadded(false)
	window.SetContent(container.NewStack(content, s.statusArea))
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

func (s *setup) header() fyne.CanvasObject {
	logo := canvas.NewImageFromResource(paresLogo)
	logo.FillMode = canvas.ImageFillContain
	logo.CornerRadius = 17
	logo.SetMinSize(fyne.NewSquareSize(60))
	title := textLabel("Pares Setup", 29, textColor, true)
	subtitle := textLabel("Sync a folder with your Android phone over SSH.", 14, secondaryText, false)
	s.phoneStatus = textLabel("Waiting for phone", 14, secondaryText, false)
	s.phoneStatusDot = canvas.NewCircle(rgb(mutedText))
	s.phoneStatusDot.Resize(fyne.NewSquareSize(8))
	dot := container.NewCenter(graphic(8, 8, s.phoneStatusDot))
	status := badge(row(8, dot, s.phoneStatus), cardBackground, 34, 11, true)

	return container.NewBorder(nil, nil,
		inset(logo, 0, 0, 0, 12),
		container.NewCenter(status),
		container.NewVBox(column(2, title, subtitle)),
	)
}

func (s *setup) folderPanel() fyne.CanvasObject {
	s.folderPath = widget.NewLabel("")
	s.folderPath.TextStyle.Monospace = true
	s.folderPath.Truncation = fyne.TextTruncateEllipsis
	s.choose = widget.NewButton("Choose folder", s.chooseFolder)
	symbol := symbolTile(rounded(folderSurface, 14, false), 44, folderSymbol())
	caption := textLabel("Selected folder", 14, mutedText, false)
	description := inset(column(2, caption, compactLabel(s.folderPath, textColor)), 2, 0, 0, 0)

	content := container.NewBorder(nil, nil,
		inset(symbol, 0, 0, 0, 12),
		pill(s.choose, 134, 44),
		container.NewVBox(description),
	)
	return section("Sync folder", inset(content, 19, 19, 21, 21))
}

func (s *setup) sshPanel() fyne.CanvasObject {
	s.sshTitle = textLabel("Checking SSH…", 16, textColor, false)
	s.sshStatus = wrappedLabel("")
	s.sshPort = textLabel("Port —", 13, secondaryText, false)
	s.sshPort.TextStyle.Monospace = true
	var tile fyne.CanvasObject
	s.sshTile, s.sshIconFrame, s.sshIconLines, tile = terminalSymbol()
	port := badge(s.sshPort, controlSurface, 28, 12, false)
	details := inset(column(2, s.sshTitle, compactLabel(s.sshStatus, secondaryText)), 2, 0, 0, 0)
	connection := container.NewBorder(nil, nil,
		inset(container.NewCenter(tile), 0, 0, 0, 12),
		container.NewCenter(port),
		details,
	)
	s.check = widget.NewButtonWithIcon("Check SSH", theme.ViewRefreshIcon(), s.checkSSH)
	s.configure = widget.NewButton("Install OpenSSH", s.configureSSH)
	s.configureAction = pill(s.configure, 0, 44)
	s.configureAction.Hide()
	actions := row(10, pill(s.check, 137, 44), s.configureAction)

	return section("SSH connection", inset(column(15, connection, divider(), actions), 18, 16, 21, 21))
}

func (s *setup) phonePanel() fyne.CanvasObject {
	s.showQR = widget.NewButton("Show Pairing QR", s.startQRPairing)
	s.showQR.Importance = widget.HighImportance
	s.regenQR = widget.NewButtonWithIcon("Regenerate QR", theme.ViewRefreshIcon(), s.startQRPairing)
	s.remove = widget.NewButtonWithIcon("Remove selected key", theme.DeleteIcon(), s.removeKey)
	s.remove.Importance = widget.LowImportance

	s.qrImage = &canvas.Image{FillMode: canvas.ImageFillContain, ScaleMode: canvas.ImageScalePixels}
	s.qrImage.SetMinSize(fyne.NewSquareSize(260))
	s.qrMeta = wrappedLabel("")
	s.qrMeta.TextStyle.Monospace = true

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
	emptyCopy := column(4,
		centeredLabel("No phone keys installed", 15, textColor),
		centeredLabel("Keys you install will appear here.", 14, mutedText),
	)
	empty := column(12,
		container.NewCenter(symbolTile(rounded(controlSurface, 26, false), 52, keySymbol())),
		emptyCopy,
	)
	s.emptyKeys = sized(0, 145, container.NewCenter(empty))
	s.keyListArea = sized(0, 145, s.keyList)
	s.keyListArea.Hide()

	form := column(10,
		pill(s.showQR, 180, 44),
		textLabel("Scan the QR code in the Pares app on your phone to pair over SSH.", 13, mutedText, false),
	)
	s.keyCount = textLabel("0", 12, secondaryText, false)
	managedLabel := container.NewCenter(textLabel("Managed keys", 15, textColor, true))
	managedTitle := row(10, managedLabel, badge(s.keyCount, controlSurface, 20, 9, false))
	left := container.NewHBox(container.NewCenter(managedTitle), layout.NewSpacer())
	managed := container.NewBorder(nil, nil, nil, pill(s.remove, 0, 44), left)
	keys := column(15, managed, container.NewStack(s.emptyKeys, s.keyListArea))
	return section("Pair your phone", column(0,
		inset(form, 20, 18, 21, 21),
		divider(),
		inset(keys, 14, 10, 21, 21),
	))
}

func centeredLabel(value string, size float32, shade uint32) *canvas.Text {
	label := textLabel(value, size, shade, false)
	label.Alignment = fyne.TextAlignCenter
	return label
}

func (s *setup) report(text string) {
	s.status.SetText(text)
	s.statusArea.Show()
	s.window.Content().Refresh()
}

func (s *setup) updateButtons() {
	setEnabled(s.choose, !s.busy)
	setEnabled(s.check, !s.busy)
	setEnabled(s.configure, !s.busy)
	setEnabled(s.showQR, !s.busy && s.folder != "" && s.ssh.State == pares.SSHListening)
	setEnabled(s.regenQR, !s.busy && s.folder != "" && s.ssh.State == pares.SSHListening)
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
	setText(s.keyCount, strconv.Itoa(len(keys)))
	if len(keys) == 0 {
		s.keyListArea.Hide()
		s.emptyKeys.Show()
		s.phoneStatusDot.FillColor = rgb(mutedText)
		setText(s.phoneStatus, "Waiting for phone")
	} else {
		s.emptyKeys.Hide()
		s.keyListArea.Show()
		s.phoneStatusDot.FillColor = rgb(successColor)
		setText(s.phoneStatus, "Phone key installed")
		if len(keys) > 1 {
			setText(s.phoneStatus, fmt.Sprintf("%d phone keys installed", len(keys)))
		}
	}
	s.phoneStatusDot.Refresh()
	s.window.Content().Refresh()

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
	setText(s.sshPort, fmt.Sprintf("Port %d", status.Port))
	s.sshStatus.SetText(status.Message)
	title := "SSH unavailable"
	var shade, background uint32 = warningColor, warningSurface
	switch status.State {
	case pares.SSHListening:
		title = "SSH is listening"
		shade, background = successColor, successSurface
		s.configureAction.Hide()
	case pares.SSHMissing:
		title = "OpenSSH Server is missing"
		s.configure.SetText("Install OpenSSH")
		s.configureAction.Show()
	case pares.SSHDependency:
		title = "rsync is missing"
		s.configure.SetText("Install rsync")
		s.configureAction.Show()
	case pares.SSHInactive:
		title = "SSH is stopped"
		s.configure.SetText("Start SSH")
		s.configureAction.Show()
	default:
		s.configureAction.Hide()
	}
	setText(s.sshTitle, title)
	s.styleSSH(shade, background)
	s.window.Content().Refresh()
}

func (s *setup) styleSSH(shade, background uint32) {
	s.sshTile.FillColor = rgb(background)
	s.sshTile.Refresh()
	s.sshIconFrame.StrokeColor = rgb(shade)
	s.sshIconFrame.Refresh()
	for _, line := range s.sshIconLines {
		line.StrokeColor = rgb(shade)
		line.Refresh()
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
	setText(s.sshTitle, "Checking SSH…")
	s.sshStatus.SetText("")
	s.styleSSH(mutedText, controlSurface)
	go func() {
		status := pares.CheckSSH(s.ctx)
		s.finishWork(func() { s.updateSSH(status) })
	}()
}

func (s *setup) stopQRSession() {
	if s.qrCancel != nil {
		s.qrCancel()
		s.qrCancel = nil
	}
	if s.qrSessionID != "" {
		_ = s.store.RemoveTempPairingKey(s.qrSessionID)
		s.qrSessionID = ""
	}
}

func (s *setup) closeQRDialog() {
	if s.qrDialog != nil {
		d := s.qrDialog
		s.qrDialog = nil
		d.Hide()
	}
}

func (s *setup) showQRDialog() {
	if s.qrDialog != nil {
		return
	}
	content := column(12,
		textLabel("Scan this QR code in the Pares Android app.", 14, secondaryText, false),
		container.NewCenter(s.qrImage),
		s.qrMeta,
		container.NewCenter(pill(s.regenQR, 170, 40)),
	)
	d := dialog.NewCustom("Pair your phone", "Close", inset(content, 8, 8, 12, 12), s.window)
	d.SetOnClosed(func() {
		s.qrDialog = nil
		s.stopQRSession()
	})
	s.qrDialog = d
	d.Show()
}

func (s *setup) startQRPairing() {
	s.stopQRSession()
	s.startWork()
	//s.report("Generating pairing QR code…")
	go func() {
		status := pares.CheckSSH(s.ctx)
		if status.State != pares.SSHListening {
			s.finishWork(func() {
				s.updateSSH(status)
				s.closeQRDialog()
				s.report("Check SSH availability before showing a pairing QR code.")
			})
			return
		}
		host, hostErr := pares.PrimaryAddress()
		fp, fpErr := pares.HostKeyFingerprint()
		account, userErr := user.Current()
		var session pares.TempPairingSession
		var sessErr error
		if hostErr == nil && fpErr == nil && userErr == nil {
			session, sessErr = s.store.CreateTempPairingKey(pairingQRTTL)
		}
		var qrErr error
		var payloadBytes []byte
		var qr *qrcode.QRCode
		if hostErr == nil && fpErr == nil && userErr == nil && sessErr == nil {
			payload := struct {
				V  int    `json:"v"`
				H  string `json:"h"`
				P  int    `json:"p"`
				U  string `json:"u"`
				FP string `json:"fp"`
				K  string `json:"k"`
			}{
				V:  1,
				H:  host,
				P:  status.Port,
				U:  account.Username,
				FP: fp,
				K:  base64.RawURLEncoding.EncodeToString(session.PrivateKey),
			}
			payloadBytes, qrErr = json.Marshal(payload)
			if qrErr == nil {
				qr, qrErr = qrcode.New(string(payloadBytes), qrcode.Medium)
			}
		}

		s.finishWork(func() {
			s.updateSSH(status)
			for _, err := range []error{hostErr, fpErr, userErr, sessErr, qrErr} {
				if err != nil {
					if session.SessionID != "" {
						_ = s.store.RemoveTempPairingKey(session.SessionID)
					}
					s.closeQRDialog()
					s.report("Could not generate pairing QR code. " + err.Error())
					return
				}
			}
			qrCtx, qrCancel := context.WithCancel(s.ctx)
			s.qrSessionID = session.SessionID
			s.qrCancel = qrCancel
			s.qrImage.Image = qr.Image(300)
			s.qrImage.Refresh()
			s.qrMeta.SetText(fmt.Sprintf("Session %s — expires in 180s", session.SessionID[:8]))
			s.showQRDialog()
			//s.report("Scan the QR code in the Pares Android app.")
			go s.watchQRSession(qrCtx, session)
		})
	}()
}

func (s *setup) watchQRSession(qrCtx context.Context, session pares.TempPairingSession) {
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-qrCtx.Done():
			return
		case <-ticker.C:
			present, err := s.store.HasTempPairingKey(session.SessionID)
			if err == nil && !present {
				fyne.Do(func() {
					if s.qrSessionID != session.SessionID {
						return
					}
					s.qrSessionID = ""
					if s.qrCancel != nil {
						s.qrCancel()
						s.qrCancel = nil
					}
					s.closeQRDialog()
					if err := s.refreshKeys(""); err != nil {
						s.report("Phone paired, but could not refresh managed keys. " + err.Error())
						return
					}
					s.report("Phone paired over SSH.")
				})
				return
			}
			remaining := int(time.Until(session.ExpiresAt).Seconds())
			if remaining <= 0 {
				_ = s.store.RemoveTempPairingKey(session.SessionID)
				fyne.Do(func() {
					if s.qrSessionID != session.SessionID {
						return
					}
					s.qrSessionID = ""
					if s.qrCancel != nil {
						s.qrCancel()
						s.qrCancel = nil
					}
					s.closeQRDialog()
					s.report("Pairing QR code expired. Generate a new one to pair.")
				})
				return
			}
			fyne.Do(func() {
				if s.qrSessionID == session.SessionID {
					s.qrMeta.SetText(fmt.Sprintf("Session %s — expires in %ds", session.SessionID[:8], remaining))
				}
			})
		}
	}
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
