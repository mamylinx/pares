package main

import (
	_ "embed"
	"runtime/debug"
	"strings"

	"fyne.io/fyne/v2"
	"fyne.io/fyne/v2/container"
	"fyne.io/fyne/v2/dialog"
	"fyne.io/fyne/v2/theme"
	"fyne.io/fyne/v2/widget"
)

// version is supplied by the Debian and RPM builds.
var version string

//go:embed assets/licenses/pares-mit.txt
var paresLicense string

//go:embed assets/licenses/downloader.txt
var downloaderLicense string

//go:embed assets/licenses/fyne.txt
var fyneLicense string

//go:embed assets/licenses/go-qrcode.txt
var qrLicense string

//go:embed assets/licenses/go-sys.txt
var sysLicense string

func buildVersion() string {
	if version != "" {
		return "Version " + version
	}
	if info, ok := debug.ReadBuildInfo(); ok && info.Main.Version != "" && info.Main.Version != "(devel)" {
		return "Version " + info.Main.Version
	}
	return "Development build"
}

func (s *setup) showInfo() {
	about := container.NewVBox(
		label(buildVersion(), theme.SizeNameSubHeadingText, true, widget.MediumImportance),
		wrappedLabel("Sync a folder between your Android phone and Linux workstation over Wi-Fi."),
	)
	license := container.NewVScroll(wrappedLabel(strings.TrimSpace(paresLicense)))
	license.SetMinSize(fyne.NewSize(0, 180))
	tabs := container.NewAppTabs(
		container.NewTabItem("About", about),
		container.NewTabItem("License", license),
		container.NewTabItem("Open-source licenses", openSourceLicenses()),
	)
	info := dialog.NewCustom("About Pares", "Close", tabs, s.window)
	info.Resize(fyne.NewSize(560, 460))
	info.Show()
}

func openSourceLicenses() *fyne.Container {
	choices := []string{"Fyne", "go-qrcode", "Go system packages (golang.org/x/sys)", "Downloader UI components"}
	notices := map[string]string{
		choices[0]: fyneLicense,
		choices[1]: qrLicense,
		choices[2]: sysLicense,
		choices[3]: downloaderLicense,
	}
	body := wrappedLabel("")
	scroll := container.NewVScroll(body)
	scroll.SetMinSize(fyne.NewSize(0, 180))
	chooser := widget.NewSelect(choices, func(name string) {
		body.SetText(strings.TrimSpace(notices[name]))
		scroll.ScrollToTop()
		scroll.Refresh()
	})
	chooser.SetSelectedIndex(0)
	return container.NewBorder(chooser, nil, nil, nil, scroll)
}
