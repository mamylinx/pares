package main

import (
	"path/filepath"
	"strings"
	"testing"

	"fyne.io/fyne/v2"
	"fyne.io/fyne/v2/container"
	"fyne.io/fyne/v2/test"
	"fyne.io/fyne/v2/theme"
	"fyne.io/fyne/v2/widget"
	"github.com/mamylinx/pares/linux/internal/pares"
)

func TestInfoButtonOpensAboutPares(t *testing.T) {
	app := test.NewTempApp(t)
	app.Settings().SetTheme(downloaderTheme{})
	window := app.NewWindow("Pares Setup")
	t.Cleanup(window.Close)
	home := t.TempDir()
	newSetup(window, pares.Store{
		Home:       home,
		Config:     filepath.Join(home, ".config", "pares"),
		Authorized: filepath.Join(home, ".ssh", "authorized_keys"),
	})
	window.Resize(fyne.NewSize(setupWidth, setupHeight))

	button := findInfoButton(window.Content())
	if button == nil {
		t.Fatal("the setup header does not show an info button")
	}
	position := app.Driver().AbsolutePositionForObject(button)
	test.TapCanvas(window.Canvas(), position.AddXY(button.Size().Width/2, button.Size().Height/2))
	popup := window.Canvas().Overlays().Top()
	if popup == nil {
		t.Fatal("the info button did not open a dialog")
	}
	markup := test.RenderObjectToMarkup(popup)
	for _, text := range []string{"About Pares", buildVersion(), "License", "Open-source licenses"} {
		if !strings.Contains(markup, text) {
			t.Errorf("the About dialog does not show %q", text)
		}
	}
}

func TestDownloaderNoticeIsUnderOpenSourceLicenses(t *testing.T) {
	app := test.NewTempApp(t)
	app.Settings().SetTheme(downloaderTheme{})
	if !strings.Contains(paresLicense, "Pares contributors") || strings.Contains(paresLicense, "mohsenm4") {
		t.Fatal("the Pares license must contain only the Pares copyright notice")
	}

	page := openSourceLicenses()
	var chooser *widget.Select
	var scroll *container.Scroll
	for _, object := range page.Objects {
		switch item := object.(type) {
		case *widget.Select:
			chooser = item
		case *container.Scroll:
			scroll = item
		}
	}
	if chooser == nil || scroll == nil {
		t.Fatal("the open-source licenses page is missing its chooser or license text")
	}
	chooser.SetSelected("Downloader UI components")
	notice, ok := scroll.Content.(*widget.Label)
	if !ok || !strings.Contains(notice.Text, "Mohsen (mohsenm4)") || strings.Contains(notice.Text, "Pares contributors") {
		t.Fatal("the Downloader entry must show its own copyright notice")
	}
}

func findInfoButton(object fyne.CanvasObject) *widget.Button {
	if !object.Visible() {
		return nil
	}
	var children []fyne.CanvasObject
	switch item := object.(type) {
	case *widget.Button:
		if item.Icon == theme.InfoIcon() && item.Text == "" {
			return item
		}
	case *fyne.Container:
		children = item.Objects
	case fyne.Widget:
		children = test.WidgetRenderer(item).Objects()
	}
	for _, child := range children {
		if button := findInfoButton(child); button != nil {
			return button
		}
	}
	return nil
}
