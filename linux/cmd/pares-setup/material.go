package main

import (
	"image/color"

	"fyne.io/fyne/v2"
	"fyne.io/fyne/v2/canvas"
	"fyne.io/fyne/v2/container"
	"fyne.io/fyne/v2/layout"
	"fyne.io/fyne/v2/theme"
	"fyne.io/fyne/v2/widget"
)

const (
	surfaceContainer fyne.ThemeColorName = "materialSurfaceContainer"
	onSurfaceVariant fyne.ThemeColorName = "materialOnSurfaceVariant"
)

type materialTheme struct{ fyne.Theme }

func (t materialTheme) Color(name fyne.ThemeColorName, variant fyne.ThemeVariant) color.Color {
	var light, dark uint32
	switch name {
	case theme.ColorNameBackground:
		light, dark = 0xFFFBFE, 0x141218
	case theme.ColorNameForeground:
		light, dark = 0x1D1B20, 0xE6E0E9
	case onSurfaceVariant, theme.ColorNamePlaceHolder:
		light, dark = 0x49454F, 0xCAC4D0
	case theme.ColorNamePrimary, theme.ColorNameHyperlink:
		light, dark = 0x6750A4, 0xD0BCFF
	case theme.ColorNameForegroundOnPrimary:
		light, dark = 0xFFFFFF, 0x381E72
	case theme.ColorNameButton:
		light, dark = 0xE8DEF8, 0x4A4458
	case theme.ColorNameInputBackground:
		light, dark = 0xF3EDF7, 0x2B2930
	case theme.ColorNameInputBorder:
		light, dark = 0x79747E, 0x938F99
	case theme.ColorNameSeparator:
		light, dark = 0xCAC4D0, 0x49454F
	case theme.ColorNameError:
		light, dark = 0xBA1A1A, 0xFFB4AB
	case theme.ColorNameForegroundOnError:
		light, dark = 0xFFFFFF, 0x690005
	case theme.ColorNameSelection:
		light, dark = 0xEADDFF, 0x4F378B
	case surfaceContainer, theme.ColorNameHeaderBackground, theme.ColorNameMenuBackground:
		light, dark = 0xF3EDF7, 0x211F26
	case theme.ColorNameOverlayBackground:
		light, dark = 0xECE6F0, 0x2B2930
	case theme.ColorNameDisabled:
		light, dark = 0x615C65, 0xAAA4AD
	case theme.ColorNameDisabledButton:
		light, dark = 0xE7E0E9, 0x39353D
	case theme.ColorNameHover:
		return stateLayer(variant, 20)
	case theme.ColorNameFocus, theme.ColorNamePressed:
		return stateLayer(variant, 31)
	default:
		return t.Theme.Color(name, variant)
	}
	if variant == theme.VariantDark {
		light = dark
	}
	return color.NRGBA{R: uint8(light >> 16), G: uint8(light >> 8), B: uint8(light), A: 255}
}

func stateLayer(variant fyne.ThemeVariant, opacity uint8) color.Color {
	if variant == theme.VariantDark {
		return color.NRGBA{R: 230, G: 224, B: 233, A: opacity}
	}
	return color.NRGBA{R: 29, G: 27, B: 32, A: opacity}
}

func (t materialTheme) Size(name fyne.ThemeSizeName) float32 {
	switch name {
	case theme.SizeNameText:
		return 14
	case theme.SizeNameHeadingText:
		return 32
	case theme.SizeNameSubHeadingText:
		return 20
	case theme.SizeNameCaptionText:
		return 12
	case theme.SizeNameInnerPadding:
		return 10
	case theme.SizeNameInputRadius:
		return 4
	case theme.SizeNameSelectionRadius:
		return 8
	default:
		return t.Theme.Size(name)
	}
}

type buttonTheme struct{ fyne.Theme }

func (t buttonTheme) Size(name fyne.ThemeSizeName) float32 {
	switch name {
	case theme.SizeNameInputRadius:
		return 20
	case theme.SizeNameInnerPadding:
		return 12
	default:
		return t.Theme.Size(name)
	}
}

func pill(button *widget.Button) fyne.CanvasObject {
	return container.NewThemeOverride(button, buttonTheme{Theme: fyne.CurrentApp().Settings().Theme()})
}

func heading(text string, size fyne.ThemeSizeName) *widget.RichText {
	return widget.NewRichText(&widget.TextSegment{
		Text: text, Style: widget.RichTextStyle{SizeName: size},
	})
}

type outlinedEntryTheme struct{ fyne.Theme }

func (t outlinedEntryTheme) Color(name fyne.ThemeColorName, variant fyne.ThemeVariant) color.Color {
	if name == theme.ColorNameInputBackground {
		name = surfaceContainer
	}
	return t.Theme.Color(name, variant)
}

type outlinedField struct {
	widget.BaseWidget
	entry  *widget.Entry
	label  string
	action fyne.CanvasObject
}

func outlineEntry(entry *widget.Entry, label string, action fyne.CanvasObject) *outlinedField {
	field := &outlinedField{entry: entry, label: label, action: action}
	field.ExtendBaseWidget(field)
	return field
}

func (f *outlinedField) CreateRenderer() fyne.WidgetRenderer {
	entry := container.NewThemeOverride(f.entry, outlinedEntryTheme{Theme: f.Theme()})
	background := canvas.NewRectangle(color.Transparent)
	label := canvas.NewText(f.label, color.Transparent)
	content := container.New(
		outlinedFieldLayout{},
		entry,
		background,
		label,
		f.action,
	)
	renderer := &outlinedFieldRenderer{
		WidgetRenderer: widget.NewSimpleRenderer(content),
		background:     background,
		label:          label,
	}
	renderer.Refresh()
	return renderer
}

type outlinedFieldRenderer struct {
	fyne.WidgetRenderer
	background *canvas.Rectangle
	label      *canvas.Text
}

func (r *outlinedFieldRenderer) Refresh() {
	r.background.FillColor = theme.Color(surfaceContainer)
	r.label.Color = theme.Color(onSurfaceVariant)
	r.label.TextSize = theme.Size(theme.SizeNameCaptionText)
	r.WidgetRenderer.Refresh()
}

type outlinedFieldLayout struct{}

const (
	outlinedLabelInset   = 12
	outlinedLabelPadding = 4
)

func (outlinedFieldLayout) Layout(objects []fyne.CanvasObject, size fyne.Size) {
	entry, background, label, action := objects[0], objects[1], objects[2], objects[3]
	caption := label.MinSize()
	top := caption.Height / 2
	height := size.Height - top
	actionWidth := action.MinSize().Width
	entryWidth := size.Width - actionWidth - theme.Padding()
	entry.Move(fyne.NewPos(0, top))
	entry.Resize(fyne.NewSize(entryWidth, height))
	action.Move(fyne.NewPos(size.Width-actionWidth, top))
	action.Resize(fyne.NewSize(actionWidth, height))
	// Cover the top stroke with the card surface behind the caption.
	background.Move(fyne.NewPos(outlinedLabelInset-outlinedLabelPadding, 0))
	background.Resize(caption.AddWidthHeight(2*outlinedLabelPadding, 0))
	label.Move(fyne.NewPos(outlinedLabelInset, 0))
	label.Resize(caption)
}

func (outlinedFieldLayout) MinSize(objects []fyne.CanvasObject) fyne.Size {
	entry := objects[0].MinSize()
	caption := objects[2].MinSize()
	action := objects[3].MinSize()
	entryWidth := max(entry.Width, caption.Width+2*outlinedLabelInset)
	return fyne.NewSize(
		entryWidth+theme.Padding()+action.Width,
		max(entry.Height, action.Height)+caption.Height/2,
	)
}

type surface struct {
	widget.BaseWidget
	content fyne.CanvasObject
}

func panel(content fyne.CanvasObject) *surface {
	card := &surface{content: container.New(layout.NewCustomPaddedLayout(14, 14, 20, 20), content)}
	card.ExtendBaseWidget(card)
	return card
}

func (s *surface) CreateRenderer() fyne.WidgetRenderer {
	background := canvas.NewRectangle(color.Transparent)
	background.CornerRadius = 16
	content := container.NewStack(background, s.content)
	renderer := &surfaceRenderer{WidgetRenderer: widget.NewSimpleRenderer(content), background: background}
	renderer.Refresh()
	return renderer
}

type surfaceRenderer struct {
	fyne.WidgetRenderer
	background *canvas.Rectangle
}

func (r *surfaceRenderer) Refresh() {
	r.background.FillColor = theme.Color(surfaceContainer)
	r.WidgetRenderer.Refresh()
}
