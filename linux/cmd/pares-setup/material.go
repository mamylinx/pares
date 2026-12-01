package main

import (
	_ "embed"
	"image"
	"image/color"
	"math"

	"fyne.io/fyne/v2"
	"fyne.io/fyne/v2/canvas"
	"fyne.io/fyne/v2/container"
	"fyne.io/fyne/v2/layout"
	"fyne.io/fyne/v2/theme"
	"fyne.io/fyne/v2/widget"
)

//go:embed assets/pares.png
var logoPNG []byte

var paresLogo = fyne.NewStaticResource("pares.png", logoPNG)

const (
	pageBackground = 0x111114
	cardBackground = 0x1b1b20
	controlSurface = 0x26262d
	outlineColor   = 0x2b2b2f
	textColor      = 0xf2f2f5
	secondaryText  = 0xaaaab6
	mutedText      = 0x9494a1
	accentColor    = 0xbbaaff
	folderSurface  = 0x343143
	successColor   = 0x55d88b
	successSurface = 0x253830
	warningColor   = 0xf0c682
	warningSurface = 0x40362a
)

type materialTheme struct{ fyne.Theme }

func (t materialTheme) Color(name fyne.ThemeColorName, _ fyne.ThemeVariant) color.Color {
	switch name {
	case theme.ColorNameBackground:
		return rgb(pageBackground)
	case theme.ColorNameForeground:
		return rgb(textColor)
	case theme.ColorNamePlaceHolder, theme.ColorNameDisabled:
		return rgb(mutedText)
	case theme.ColorNamePrimary, theme.ColorNameHyperlink:
		return rgb(accentColor)
	case theme.ColorNameForegroundOnPrimary:
		return rgb(0x241b3d)
	case theme.ColorNameButton, theme.ColorNameDisabledButton, theme.ColorNameInputBackground, theme.ColorNameOverlayBackground:
		return rgb(controlSurface)
	case theme.ColorNameInputBorder:
		return color.Transparent
	case theme.ColorNameSeparator:
		return rgb(outlineColor)
	case theme.ColorNameHeaderBackground, theme.ColorNameMenuBackground:
		return rgb(cardBackground)
	case theme.ColorNameHover:
		return color.NRGBA{R: 242, G: 242, B: 245, A: 18}
	case theme.ColorNameFocus, theme.ColorNamePressed:
		return color.NRGBA{R: 187, G: 170, B: 255, A: 60}
	default:
		return t.Theme.Color(name, theme.VariantDark)
	}
}

func (t materialTheme) Size(name fyne.ThemeSizeName) float32 {
	switch name {
	case theme.SizeNameText:
		return 15
	case theme.SizeNameInnerPadding, theme.SizeNameInputRadius:
		return 14
	default:
		return t.Theme.Size(name)
	}
}

func rgb(value uint32) color.Color {
	return color.NRGBA{R: uint8(value >> 16), G: uint8(value >> 8), B: uint8(value), A: 255}
}

type buttonTheme struct {
	fyne.Theme
	strong bool
}

func (t buttonTheme) Font(style fyne.TextStyle) fyne.Resource {
	style.Bold = t.strong
	return t.Theme.Font(style)
}

func (t buttonTheme) Size(name fyne.ThemeSizeName) float32 {
	switch name {
	case theme.SizeNameInputRadius:
		return 24
	case theme.SizeNameInnerPadding:
		return 12
	case theme.SizeNamePadding:
		return 8
	default:
		return t.Theme.Size(name)
	}
}

func pill(button *widget.Button, width, height float32) fyne.CanvasObject {
	styled := container.NewThemeOverride(button, buttonTheme{
		Theme: fyne.CurrentApp().Settings().Theme(), strong: button.Importance == widget.HighImportance,
	})
	return sized(width, height, styled)
}

type transparentInputTheme struct{ fyne.Theme }

func (t transparentInputTheme) Color(name fyne.ThemeColorName, variant fyne.ThemeVariant) color.Color {
	if name == theme.ColorNameInputBackground {
		return color.Transparent
	}
	return t.Theme.Color(name, variant)
}

type labelTheme struct {
	fyne.Theme
	shade uint32
}

func (t labelTheme) Color(name fyne.ThemeColorName, variant fyne.ThemeVariant) color.Color {
	if name == theme.ColorNameForeground {
		return rgb(t.shade)
	}
	return t.Theme.Color(name, variant)
}

func (t labelTheme) Size(name fyne.ThemeSizeName) float32 {
	switch name {
	case theme.SizeNameInnerPadding:
		return 0
	case theme.SizeNameText:
		return 14
	default:
		return t.Theme.Size(name)
	}
}

func compactLabel(label *widget.Label, shade uint32) fyne.CanvasObject {
	return container.NewThemeOverride(label, labelTheme{Theme: fyne.CurrentApp().Settings().Theme(), shade: shade})
}

func textLabel(text string, size float32, shade uint32, bold bool) *canvas.Text {
	label := canvas.NewText(text, rgb(shade))
	label.TextSize = size
	label.TextStyle.Bold = bold
	return label
}

func setText(label *canvas.Text, text string) {
	label.Text = text
	label.Refresh()
}

func sized(width, height float32, content fyne.CanvasObject) *fyne.Container {
	minimum := canvas.NewRectangle(color.Transparent)
	minimum.SetMinSize(fyne.NewSize(width, height))
	return container.NewStack(minimum, content)
}

func inset(content fyne.CanvasObject, top, bottom, left, right float32) *fyne.Container {
	return container.New(layout.NewCustomPaddedLayout(top, bottom, left, right), content)
}

func column(gap float32, objects ...fyne.CanvasObject) *fyne.Container {
	return container.New(layout.NewCustomPaddedVBoxLayout(gap), objects...)
}

func row(gap float32, objects ...fyne.CanvasObject) *fyne.Container {
	return container.New(layout.NewCustomPaddedHBoxLayout(gap), objects...)
}

func rounded(fill uint32, radius float32, bordered bool) *canvas.Rectangle {
	back := canvas.NewRectangle(rgb(fill))
	back.CornerRadius = radius
	if bordered {
		back.StrokeColor = rgb(outlineColor)
		back.StrokeWidth = 1
	}
	return back
}

func cardShadow(radius float64) fyne.CanvasObject {
	const spread, blur, drop = 20, 16, 4
	var shadow *canvas.Raster
	shadow = canvas.NewRaster(func(width, height int) image.Image {
		mask := image.NewNRGBA(image.Rect(0, 0, width, height))
		size := shadow.Size()
		halfWidth, halfHeight := float64(size.Width)/2, float64(size.Height)/2
		xScale, yScale := float64(size.Width)/float64(width), float64(size.Height)/float64(height)
		for y := range height {
			dy := max(0, math.Abs((float64(y)+0.5)*yScale-halfHeight-drop)-(halfHeight-spread-radius))
			for x := range width {
				dx := max(0, math.Abs((float64(x)+0.5)*xScale-halfWidth)-(halfWidth-spread-radius))
				distance := max(0, math.Hypot(dx, dy)-radius)
				fade := max(0, 1-distance/blur)
				mask.Pix[mask.PixOffset(x, y)+3] = uint8(180 * fade * fade)
			}
		}
		return mask
	})
	return inset(shadow, -spread, -spread, -spread, -spread)
}

func section(title string, content fyne.CanvasObject) fyne.CanvasObject {
	label := inset(textLabel(title, 14, secondaryText, true), 0, 0, 6, 0)
	return column(9, label, container.NewStack(rounded(cardBackground, 20, true), content))
}

func divider() fyne.CanvasObject {
	line := canvas.NewRectangle(rgb(outlineColor))
	line.SetMinSize(fyne.NewSize(0, 1))
	return line
}

func badge(content fyne.CanvasObject, fill uint32, height, padding float32, bordered bool) fyne.CanvasObject {
	center := container.NewCenter(inset(content, 0, 0, padding, padding))
	return sized(0, height, container.NewStack(rounded(fill, height/2, bordered), center))
}

func graphic(width, height float32, objects ...fyne.CanvasObject) fyne.CanvasObject {
	return sized(width, height, container.NewWithoutLayout(objects...))
}

func stroke(shade color.Color, x1, y1, x2, y2 float32) *canvas.Line {
	line := canvas.NewLine(shade)
	line.StrokeWidth = 1.65
	line.Position1 = fyne.NewPos(x1, y1)
	line.Position2 = fyne.NewPos(x2, y2)
	return line
}

func symbolTile(back *canvas.Rectangle, size float32, symbol fyne.CanvasObject) fyne.CanvasObject {
	return sized(size, size, container.NewStack(back, container.NewCenter(symbol)))
}

func folderSymbol() fyne.CanvasObject {
	shade := rgb(accentColor)
	body := canvas.NewRectangle(color.Transparent)
	body.StrokeColor, body.StrokeWidth, body.CornerRadius = shade, 1.65, 2.5
	body.Move(fyne.NewPos(2, 6))
	body.Resize(fyne.NewSize(16, 11.5))
	tab := canvas.NewRectangle(rgb(folderSurface))
	tab.Move(fyne.NewPos(3, 5))
	tab.Resize(fyne.NewSize(5, 2))
	return graphic(20, 20, body, tab,
		stroke(shade, 2.5, 6, 3.5, 3.5),
		stroke(shade, 3.5, 3.5, 7.5, 3.5),
		stroke(shade, 7.5, 3.5, 9.5, 6))
}

func terminalSymbol() (*canvas.Rectangle, *canvas.Rectangle, []*canvas.Line, fyne.CanvasObject) {
	back := rounded(successSurface, 14, false)
	frame := canvas.NewRectangle(color.Transparent)
	frame.StrokeColor, frame.StrokeWidth, frame.CornerRadius = rgb(successColor), 1.65, 2.5
	frame.Move(fyne.NewPos(2, 3))
	frame.Resize(fyne.NewSize(16, 14))
	lines := []*canvas.Line{
		stroke(rgb(successColor), 5.5, 7, 8.5, 10),
		stroke(rgb(successColor), 8.5, 10, 5.5, 13),
		stroke(rgb(successColor), 10, 13, 14, 13),
	}
	tile := symbolTile(back, 44, graphic(20, 20, frame, lines[0], lines[1], lines[2]))
	return back, frame, lines, tile
}

func keySymbol() fyne.CanvasObject {
	shade := rgb(mutedText)
	ring := canvas.NewCircle(color.Transparent)
	ring.StrokeColor, ring.StrokeWidth = shade, 1.65
	ring.Move(fyne.NewPos(2, 10))
	ring.Resize(fyne.NewSize(7, 7))
	return graphic(20, 20, ring,
		stroke(shade, 8, 11, 17, 2),
		stroke(shade, 14, 5, 17, 8),
		stroke(shade, 11.5, 7.5, 14, 10))
}
