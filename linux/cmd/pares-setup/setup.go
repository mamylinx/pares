package main

import (
	"context"
	"fmt"
	"image/color"
	"path/filepath"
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
)

const (
	setupWidth   = 720
	setupHeight  = 766
	pairingQRTTL = 180 * time.Second
)

type setup struct {
	statusArea fyne.CanvasObject
	content    *container.Scroll
	window     fyne.Window
	store      pares.Store
	ctx        context.Context

	folder string
	keys   []string
	index  int
	ssh    pares.SSHStatus
	busy   bool
	qr     qrSession

	folderName, folderPath                     *widget.Label
	sshStatus, status, qrMeta                  *widget.Label
	phoneStatus, sshPort, keyCount             *chip
	sshBackground                              *panel
	sshIcon                                    *iconBadge
	qrImage                                    *canvas.Image
	qrDialog                                   dialog.Dialog
	keyList                                    *widget.List
	choose, configure, showQR, regenQR, remove *widget.Button
	emptyKeys                                  fyne.CanvasObject
	configureAction                            fyne.CanvasObject
}

func newSetup(window fyne.Window, store pares.Store) *setup {
	ctx, cancel := context.WithCancel(context.Background())
	s := &setup{window: window, store: store, ctx: ctx, index: -1, folder: store.SelectedFolder(), qr: qrSession{store: store}}
	window.SetOnClosed(func() {
		s.stopQRSession()
		cancel()
	})

	s.status = wrappedLabel("")
	closeButton := widget.NewButtonWithIcon("", theme.CancelIcon(), func() {
		s.statusArea.Hide()
	})
	closeButton.Importance = widget.LowImportance
	message := container.NewBorder(nil, nil, nil, closeButton, s.status)
	minimum := canvas.NewRectangle(color.Transparent)
	minimum.SetMinSize(fyne.NewSize(320, 0))
	notice := container.NewStack(minimum, card(message))
	bottomRight := container.NewHBox(layout.NewSpacer(), inset(notice, 0, 14, 0, 20))
	s.statusArea = container.NewBorder(nil, bottomRight, nil, nil)
	s.statusArea.Hide()

	//top := container.NewVBox(s.header(), s.sshBanner(), s.folderPanel(), s.phonePanel())
	//panels := container.NewBorder(top, nil, nil, nil, s.managedKeysPanel())
	const panelGap = 12
	top := container.New(
		layout.NewCustomPaddedVBoxLayout(panelGap),
		s.header(),
		s.sshBanner(),
		s.folderPanel(),
		s.phonePanel(),
	)
	panels := container.NewBorder(
		inset(top, 0, panelGap-theme.Padding(), 0, 0),
		nil,
		nil,
		nil,
		s.managedKeysPanel(),
	)
	body := &setupContent{panels: inset(panels, 14, 14, 20, 20)}
	body.ExtendBaseWidget(body)
	s.content = container.NewVScroll(body)
	window.SetPadded(false)
	window.SetContent(container.NewStack(s.content, s.statusArea))
	s.updateFolder()
	if err := s.refreshKeys(""); err != nil {
		s.report(err.Error())
	}
	s.updateButtons()
	return s
}

type setupContent struct {
	widget.BaseWidget
	panels *fyne.Container
}

func (c *setupContent) CreateRenderer() fyne.WidgetRenderer {
	return widget.NewSimpleRenderer(c.panels)
}

func (c *setupContent) Refresh() {
	// Scroll.Refresh calls this after updating the viewport. Relayout the
	// containers without asking ThemeOverride widgets to recreate their scopes.
	layoutSetupContainers(c.panels)
	canvas.Refresh(c)
}

func layoutSetupContainers(c *fyne.Container) {
	if c.Layout != nil {
		c.Layout.Layout(c.Objects, c.Size())
	}
	for _, object := range c.Objects {
		if child, ok := object.(*fyne.Container); ok && child.Visible() {
			layoutSetupContainers(child)
		}
	}
}

func wrappedLabel(text string) *widget.Label {
	label := widget.NewLabel(text)
	label.Wrapping = fyne.TextWrapWord
	return label
}

func (s *setup) header() fyne.CanvasObject {
	logo := canvas.NewImageFromResource(paresLogo)
	logo.FillMode = canvas.ImageFillContain
	logo.CornerRadius = 14
	logo.SetMinSize(fyne.NewSquareSize(46))
	title := label("Pares Setup", theme.SizeNameHeadingText, true, widget.MediumImportance)
	subtitle := label("Sync with Android over SSH.", theme.SizeNameText, false, widget.LowImportance)
	subtitle.Wrapping = fyne.TextWrapWord
	s.phoneStatus = newChip()

	header := container.NewBorder(
		nil,
		nil,
		container.NewCenter(logo),
		container.NewCenter(s.phoneStatus),
		container.New(
			layout.NewCustomPaddedVBoxLayout(0),
			tight(title),
			tight(subtitle),
		),
	)
	return inset(header, 0, 2, 0, 0)
}

func (s *setup) folderPanel() fyne.CanvasObject {
	s.folderName = label("", theme.SizeNameText, true, widget.MediumImportance)
	s.folderName.Truncation = fyne.TextTruncateEllipsis
	s.folderPath = label("", theme.SizeNameCaptionText, false, widget.LowImportance)
	s.folderPath.Truncation = fyne.TextTruncateEllipsis
	s.folderPath.Selectable = true
	s.choose = widget.NewButton("Choose folder", s.chooseFolder)

	icon := newIconBadge(34, 18)
	icon.set(theme.NewPrimaryThemedResource(theme.FolderIcon()), theme.ColorNamePrimary)
	// Offset the inset on each label to keep the name and path closely stacked.
	lineGap := 3 - 2*theme.Size(theme.SizeNameInnerPadding)
	details := container.New(layout.NewCustomPaddedVBoxLayout(lineGap), s.folderName, s.folderPath)
	centeredDetails := container.New(
		layout.NewCustomPaddedVBoxLayout(0),
		layout.NewSpacer(),
		tight(details),
		layout.NewSpacer(),
	)
	row := container.NewBorder(
		nil,
		nil,
		container.NewCenter(icon),
		container.NewCenter(androidButton(s.choose, true)),
		centeredDetails,
	)
	card := container.NewStack(newPanel(named(colorSurface), nil, 16), inset(row, 6, 6, 10, 10))
	title := label("Sync folder", theme.SizeNameSubHeadingText, true, widget.MediumImportance)
	return container.New(layout.NewCustomPaddedVBoxLayout(8), tight(title), card)
}

func (s *setup) sshBanner() fyne.CanvasObject {
	s.sshStatus = label("Checking SSH…", theme.SizeNameText, true, widget.HighImportance)
	s.sshStatus.Wrapping = fyne.TextWrapWord
	s.sshPort = newChip()
	s.sshPort.set("Port —", theme.ColorNamePrimary, widget.HighImportance)
	s.sshIcon = newIconBadge(36, 20)
	s.sshIcon.set(theme.NewPrimaryThemedResource(theme.InfoIcon()), theme.ColorNamePrimary)
	s.configure = widget.NewButton("", s.configureSSH)
	s.configureAction = container.NewHBox(s.configure)
	s.configureAction.Hide()
	line := container.NewBorder(nil, nil, nil, container.NewCenter(s.sshPort), s.sshStatus)
	body := container.NewBorder(nil, nil, container.NewCenter(s.sshIcon), nil, container.NewVBox(line, s.configureAction))

	s.sshBackground = newPanel(tint(theme.ColorNamePrimary, 0x12), tint(theme.ColorNamePrimary, 0x70), 16)
	return container.NewStack(s.sshBackground, inset(body, 10, 10, 14, 14))
}

func (s *setup) phonePanel() fyne.CanvasObject {
	qrIcon := theme.NewColoredResource(paresQR, theme.ColorNameForegroundOnPrimary)
	s.showQR = widget.NewButtonWithIcon("Show Pairing QR", qrIcon, s.startQRPairing)
	s.showQR.Importance = widget.HighImportance
	s.regenQR = widget.NewButtonWithIcon("Regenerate QR", theme.ViewRefreshIcon(), s.startQRPairing)

	s.qrImage = &canvas.Image{FillMode: canvas.ImageFillContain, ScaleMode: canvas.ImageScalePixels}
	s.qrImage.SetMinSize(fyne.NewSquareSize(260))
	s.qrMeta = wrappedLabel("")
	s.qrMeta.TextStyle.Monospace = true

	title := label("Pair your phone", theme.SizeNameSubHeadingText, true, widget.MediumImportance)
	hint := label("Scan the QR code in Pares on Android.", theme.SizeNameCaptionText, false, widget.LowImportance)
	hint.Wrapping = fyne.TextWrapWord
	return card(container.NewVBox(tight(title), tight(hint), androidButton(s.showQR, false)))
}

func (s *setup) managedKeysPanel() fyne.CanvasObject {
	s.keyList = widget.NewList(
		func() int { return len(s.keys) },
		func() fyne.CanvasObject { return newKeyRow() },
		func(index widget.ListItemID, object fyne.CanvasObject) {
			row := object.(*keyRow)
			row.clear.onTap = func() { s.keyList.Unselect(index) }
			row.update(s.keys[index], index == s.index)
		},
	)
	s.keyList.HideSeparators = true
	s.keyList.Hide()
	s.keyList.OnSelected = func(index widget.ListItemID) {
		s.index = index
		s.keyList.RefreshItem(index)
		s.updateButtons()
	}
	s.keyList.OnUnselected = func(index widget.ListItemID) {
		s.index = -1
		s.keyList.RefreshItem(index)
		s.updateButtons()
	}

	icon := widget.NewIcon(theme.NewDisabledResource(theme.AccountIcon()))
	emptyTitle := label("No phone keys installed", theme.SizeNameText, true, widget.MediumImportance)
	emptyTitle.Alignment = fyne.TextAlignCenter
	s.emptyKeys = container.NewCenter(container.NewVBox(
		container.NewCenter(container.NewGridWrap(fyne.NewSize(56, 56), icon)),
		emptyTitle,
	))

	s.keyCount = newChip()
	s.remove = widget.NewButtonWithIcon("Remove selected key", theme.DeleteIcon(), s.removeKey)
	s.remove.Importance = widget.LowImportance
	title := label("Managed keys", theme.SizeNameSubHeadingText, true, widget.MediumImportance)
	heading := container.NewHBox(title, container.NewCenter(s.keyCount))
	header := container.NewBorder(nil, nil, heading, container.NewCenter(s.remove))
	body := container.NewStack(s.keyList, s.emptyKeys)
	return card(container.NewBorder(inset(header, 0, 8, 0, 0), nil, nil, nil, body))
}

type keyRow struct {
	widget.BaseWidget
	content    fyne.CanvasObject
	background *panel
	icon       *iconBadge
	label      *widget.Label
	clear      *keySelectionClear
}

func newKeyRow() *keyRow {
	row := &keyRow{
		background: newPanel(named(colorRaised), named(colorSurfaceBorder), 12),
		icon:       newIconBadge(38, 20),
		label:      label("", theme.SizeNameText, true, widget.MediumImportance),
		clear:      &keySelectionClear{},
	}
	row.clear.ExtendBaseWidget(row.clear)
	row.clear.Hide()
	row.label.TextStyle.Monospace = true
	row.label.Truncation = fyne.TextTruncateEllipsis
	body := container.NewBorder(nil, nil, container.NewCenter(row.icon), nil, row.label)
	box := container.NewStack(row.background, inset(body, 8, 8, 12, 10))
	row.content = container.NewStack(inset(box, 3, 3, 0, 4), row.clear)
	row.ExtendBaseWidget(row)
	return row
}

func (r *keyRow) CreateRenderer() fyne.WidgetRenderer {
	return widget.NewSimpleRenderer(r.content)
}

func (r *keyRow) update(key string, selected bool) {
	r.label.SetText(key)
	if selected {
		r.background.Hide()
		r.icon.set(theme.NewPrimaryThemedResource(theme.ConfirmIcon()), theme.ColorNamePrimary)
		r.clear.Show()
	} else {
		r.background.Show()
		r.icon.set(theme.AccountIcon(), theme.ColorNamePlaceHolder)
		r.clear.Hide()
	}
}

// Only a selected row intercepts clicks. The list handles ordinary selection and keyboard focus.
type keySelectionClear struct {
	widget.BaseWidget
	onTap func()
}

func (c *keySelectionClear) CreateRenderer() fyne.WidgetRenderer {
	return widget.NewSimpleRenderer(canvas.NewRectangle(color.Transparent))
}

func (c *keySelectionClear) Tapped(*fyne.PointEvent) {
	if c.onTap != nil {
		c.onTap()
	}
}

func (s *setup) report(text string) {
	s.status.SetText(text)
	s.statusArea.Show()
	s.statusArea.Refresh()
}

func (s *setup) updateButtons() {
	setEnabled(s.choose, !s.busy)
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
		s.choose.SetText("Choose folder")
		s.folderName.SetText("No sync folder selected")
		s.folderPath.Hide()
	} else {
		s.choose.SetText("Change folder")
		s.folderName.SetText(filepath.Base(s.folder))
		s.folderPath.SetText(s.folder)
		s.folderPath.Show()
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
		s.content.Refresh()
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
	s.keyCount.set(strconv.Itoa(len(keys)), theme.ColorNamePlaceHolder, widget.MediumImportance)
	switch len(keys) {
	case 0:
		s.keyList.Hide()
		s.emptyKeys.Show()
		s.phoneStatus.set("Waiting for phone", theme.ColorNamePlaceHolder, widget.LowImportance)
	case 1:
		s.emptyKeys.Hide()
		s.keyList.Show()
		s.phoneStatus.set("Phone key installed", theme.ColorNameSuccess, widget.SuccessImportance)
	default:
		s.emptyKeys.Hide()
		s.keyList.Show()
		s.phoneStatus.set(fmt.Sprintf("%d phone keys installed", len(keys)), theme.ColorNameSuccess, widget.SuccessImportance)
	}
	s.keyList.Refresh()
	s.content.Refresh()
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
	if s.ssh == status {
		return
	}
	s.ssh = status
	s.sshPort.set(fmt.Sprintf("Port %d", status.Port), theme.ColorNamePrimary, widget.HighImportance)
	message := status.Message
	colorName, importance := theme.ColorNameWarning, widget.WarningImportance
	icon := theme.NewWarningThemedResource(theme.WarningIcon())
	fillAlpha, strokeAlpha := uint8(0x1c), uint8(0x80)
	var action string
	switch status.State {
	case pares.SSHListening:
		colorName, importance = theme.ColorNamePrimary, widget.HighImportance
		icon = theme.NewColoredResource(theme.InfoIcon(), theme.ColorNamePrimary)
		fillAlpha, strokeAlpha = 0x12, 0x70
	case pares.SSHMissing:
		message = "Install OpenSSH Server using your package manager, then reopen Pares Setup."
	case pares.SSHDependency:
		action = "Install rsync"
	case pares.SSHInactive:
		action = "Start SSH"
	}
	if action == "" {
		s.configureAction.Hide()
	} else {
		s.configure.SetText(action)
		s.configureAction.Show()
	}
	s.sshStatus.Importance = importance
	s.sshStatus.SetText(message)
	s.sshBackground.fill = tint(colorName, fillAlpha)
	s.sshBackground.stroke = tint(colorName, strokeAlpha)
	s.sshBackground.Refresh()
	s.sshIcon.set(icon, colorName)
	s.content.Refresh()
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
	go func() {
		status := pares.CheckSSH(s.ctx)
		s.finishWork(func() { s.updateSSH(status) })
	}()
}

func (s *setup) stopQRSession() {
	s.qr.stop()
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
	content := container.NewVBox(
		label("Scan this QR code in the Pares Android app.", theme.SizeNameText, false, widget.MediumImportance),
		container.NewCenter(s.qrImage),
		s.qrMeta,
		container.NewCenter(s.regenQR),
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
	go func() {
		status := pares.CheckSSH(s.ctx)
		if status.State != pares.SSHListening {
			s.finishWork(func() {
				s.updateSSH(status)
				s.closeQRDialog()
				s.report("SSH must be listening to show a pairing QR code.")
			})
			return
		}
		session, qr, err := createPairingQR(s.store, status, pairingQRTTL)
		if err == nil && s.ctx.Err() != nil {
			_ = s.store.RemoveTempPairingKey(session.SessionID)
			return
		}
		s.finishWork(func() {
			s.updateSSH(status)
			if err != nil {
				s.closeQRDialog()
				s.report("Could not generate pairing QR code. " + err.Error())
				return
			}
			qrCtx := s.qr.begin(s.ctx, session)
			s.qrImage.Image = qr.Image(300)
			s.qrImage.Refresh()
			s.qrMeta.SetText(fmt.Sprintf("Session %s — expires in 180s", session.SessionID[:8]))
			s.showQRDialog()
			go s.watchQR(qrCtx, session)
		})
	}()
}

func (s *setup) watchQR(qrCtx context.Context, session pares.TempPairingSession) {
	for event := range watchPairing(qrCtx, s.store, session) {
		fyne.Do(func() {
			switch {
			case event.Paired:
				if !s.qr.current(session.SessionID) {
					return
				}
				s.qr.release()
				s.closeQRDialog()
				if err := s.refreshKeys(""); err != nil {
					s.report("Phone paired, but could not refresh managed keys. " + err.Error())
					return
				}
				s.report("Phone paired over SSH.")
			case event.Expired:
				if !s.qr.current(session.SessionID) {
					return
				}
				s.qr.release()
				s.closeQRDialog()
				s.report("Pairing QR code expired. Generate a new one to pair.")
			default:
				if s.qr.current(session.SessionID) {
					s.qrMeta.SetText(fmt.Sprintf("Session %s — expires in %ds", session.SessionID[:8], event.Remaining))
				}
			}
		})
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
