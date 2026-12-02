// Card, badge, and chip components adapted from github.com/mohsenm4/downloader (MIT).
package main

import (
	_ "embed"
	"image/color"

	"fyne.io/fyne/v2"
	"fyne.io/fyne/v2/canvas"
	"fyne.io/fyne/v2/container"
	"fyne.io/fyne/v2/layout"
	"fyne.io/fyne/v2/theme"
	"fyne.io/fyne/v2/widget"
)

//go:embed assets/pares.png
var logoPNG []byte

//go:embed assets/qr.svg
var qrSVG []byte

var (
	paresLogo = fyne.NewStaticResource("pares.png", logoPNG)
	paresQR   = fyne.NewStaticResource("qr.svg", qrSVG)
)

func inset(content fyne.CanvasObject, top, bottom, left, right float32) *fyne.Container {
	return container.New(layout.NewCustomPaddedLayout(top, bottom, left, right), content)
}

func androidButton(button *widget.Button, tonal bool) fyne.CanvasObject {
	colors := androidButtonTheme{Theme: fyne.CurrentApp().Settings().Theme(), tonal: tonal}
	return container.NewThemeOverride(button, colors)
}

// colorFn reads a color when the widget refreshes, so light/dark changes apply.
type colorFn func() color.Color

func named(n fyne.ThemeColorName) colorFn {
	return func() color.Color { return theme.Color(n) }
}

func tint(n fyne.ThemeColorName, alpha uint8) colorFn {
	return func() color.Color { return themeColor(n, alpha) }
}

// panel is a rounded background.
type panel struct {
	widget.BaseWidget
	fill, stroke colorFn
	strokeWidth  float32
	radius       float32
	rect         *canvas.Rectangle
}

func newPanel(fill, stroke colorFn, radius float32) *panel {
	p := &panel{fill: fill, stroke: stroke, strokeWidth: 1, radius: radius, rect: canvas.NewRectangle(color.Transparent)}
	p.ExtendBaseWidget(p)
	p.applyColors()
	return p
}

func (p *panel) applyColors() {
	p.rect.FillColor = color.Transparent
	if p.fill != nil {
		p.rect.FillColor = p.fill()
	}
	p.rect.StrokeColor = color.Transparent
	p.rect.StrokeWidth = 0
	if p.stroke != nil {
		p.rect.StrokeColor = p.stroke()
		p.rect.StrokeWidth = p.strokeWidth
	}
	p.rect.CornerRadius = p.radius
}

func (p *panel) Refresh() {
	p.applyColors()
	p.BaseWidget.Refresh()
}

func (p *panel) CreateRenderer() fyne.WidgetRenderer {
	return widget.NewSimpleRenderer(p.rect)
}

// card is a raised box that groups one part of the screen.
func card(content fyne.CanvasObject) fyne.CanvasObject {
	return container.NewStack(
		newPanel(named(colorSurface), named(colorSurfaceBorder), 16),
		container.New(layout.NewCustomPaddedLayout(14, 16, 18, 18), content),
	)
}

// tight removes most of a label's top and bottom space.
func tight(o fyne.CanvasObject) fyne.CanvasObject {
	return container.New(layout.NewCustomPaddedLayout(-5, -5, 0, 0), o)
}

func label(text string, size fyne.ThemeSizeName, bold bool, imp widget.Importance) *widget.Label {
	l := widget.NewLabelWithStyle(text, fyne.TextAlignLeading, fyne.TextStyle{Bold: bold})
	l.SizeName = size
	l.Importance = imp
	return l
}

// iconBadge is an icon on a soft rounded square.
type iconBadge struct {
	widget.BaseWidget
	bg      *panel
	icon    *widget.Icon
	content fyne.CanvasObject
}

func newIconBadge(size, iconSize float32) *iconBadge {
	b := &iconBadge{bg: newPanel(nil, nil, size/3.2), icon: widget.NewIcon(nil)}
	b.content = container.NewGridWrap(fyne.NewSize(size, size),
		container.NewStack(b.bg, container.NewCenter(container.NewGridWrap(fyne.NewSize(iconSize, iconSize), b.icon))))
	b.ExtendBaseWidget(b)
	return b
}

func (b *iconBadge) set(icon fyne.Resource, c fyne.ThemeColorName) {
	b.bg.fill = tint(c, 0x2c)
	b.bg.Refresh()
	b.icon.SetResource(icon)
}

func (b *iconBadge) CreateRenderer() fyne.WidgetRenderer {
	return widget.NewSimpleRenderer(b.content)
}

// chip is a small colored status pill.
type chip struct {
	widget.BaseWidget
	bg      *panel
	label   *widget.Label
	content fyne.CanvasObject
}

func newChip() *chip {
	c := &chip{bg: newPanel(nil, nil, 11), label: label("", theme.SizeNameCaptionText, true, widget.MediumImportance)}
	c.content = container.NewStack(c.bg, container.New(layout.NewCustomPaddedLayout(-7, -7, 2, 2), c.label))
	c.ExtendBaseWidget(c)
	return c
}

func (c *chip) set(text string, col fyne.ThemeColorName, imp widget.Importance) {
	c.label.Text = text
	c.label.Importance = imp
	c.label.Refresh()
	c.bg.fill = tint(col, 0x2c)
	c.bg.Refresh()
}

func (c *chip) CreateRenderer() fyne.WidgetRenderer {
	return widget.NewSimpleRenderer(c.content)
}
