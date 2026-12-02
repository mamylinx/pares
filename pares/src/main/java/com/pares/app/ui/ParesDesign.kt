package com.pares.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val lightColors = lightColorScheme(
    primary = Color(0xFF57479A),
    onPrimary = Color.White,
    secondary = Color(0xFF57479A),
    secondaryContainer = Color(0xFFE7DFFF),
    onSecondaryContainer = Color(0xFF302355),
    tertiary = Color(0xFF825319),
    tertiaryContainer = Color(0xFFFFEFD3),
    onTertiaryContainer = Color(0xFF482D0B),
    surface = Color(0xFFFDFAFF),
    surfaceContainerLow = Color(0xFFF5F1FB),
    surfaceContainer = Color(0xFFEFEBF7),
    surfaceContainerHigh = Color(0xFFE7E2F0),
    onSurface = Color(0xFF211E2E),
    onSurfaceVariant = Color(0xFF565068),
    outline = Color(0xFF817991),
    outlineVariant = Color(0xFFD9D2E4),
    inverseSurface = Color(0xFF332E41),
    inverseOnSurface = Color(0xFFF8F1FF),
)

private val darkColors = darkColorScheme(
    primary = Color(0xFFD0BFFF),
    onPrimary = Color(0xFF2F205C),
    secondary = Color(0xFFD0BFFF),
    secondaryContainer = Color(0xFF483971),
    onSecondaryContainer = Color(0xFFEEE5FF),
    tertiary = Color(0xFFF8CC87),
    tertiaryContainer = Color(0xFF382814),
    onTertiaryContainer = Color(0xFFFFE7C0),
    surface = Color(0xFF181620),
    surfaceContainerLow = Color(0xFF211E2B),
    surfaceContainer = Color(0xFF282433),
    surfaceContainerHigh = Color(0xFF332E41),
    onSurface = Color(0xFFEEEBF6),
    onSurfaceVariant = Color(0xFFCCC4DA),
    outline = Color(0xFFA39AB2),
    outlineVariant = Color(0xFF4C445B),
    inverseSurface = Color(0xFFEEE8F8),
    inverseOnSurface = Color(0xFF2F293C),
)

internal data class SyncPalette(
    val warningEmphasis: Color,
    val successContainer: Color,
    val onSuccessContainer: Color,
    val successEmphasis: Color,
)

private val lightSyncPalette = SyncPalette(
    Color(0xFFF9DCA8), Color(0xFFE0F3E8), Color(0xFF164333), Color(0xFFC4E8D4),
)
private val darkSyncPalette = SyncPalette(
    Color(0xFF583E1E), Color(0xFF203D32), Color(0xFFCDF3DE), Color(0xFF315444),
)
internal val LocalSyncPalette = staticCompositionLocalOf { lightSyncPalette }

private val typography = Typography().run {
    copy(
        headlineLarge = headlineLarge.copy(fontWeight = FontWeight.Medium, letterSpacing = (-0.9).sp),
        titleLarge = titleLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.4).sp),
        titleMedium = titleMedium.copy(fontWeight = FontWeight.SemiBold),
        titleSmall = titleSmall.copy(fontWeight = FontWeight.SemiBold),
    )
}

@Composable
internal fun ParesTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    CompositionLocalProvider(LocalSyncPalette provides if (dark) darkSyncPalette else lightSyncPalette) {
        MaterialTheme(
            colorScheme = if (dark) darkColors else lightColors,
            typography = typography,
            shapes = Shapes(
                extraSmall = RoundedCornerShape(6.dp),
                small = RoundedCornerShape(8.dp),
                medium = RoundedCornerShape(16.dp),
                large = RoundedCornerShape(22.dp),
                extraLarge = RoundedCornerShape(28.dp),
            ),
            content = content,
        )
    }
}

// Single-stroke versions of the symbols in the approved HTML preview.
internal enum class SyncIcon(private val path: String) {
    Sync("M20 10a8 8 0 0 0-14-3L3 10m0-5v5h5m-4 4a8 8 0 0 0 14 3l3-3m0 5v-5h-5"),
    Status("M7 4h10a4 4 0 0 1 4 4v8a4 4 0 0 1-4 4H7a4 4 0 0 1-4-4V8a4 4 0 0 1 4-4ZM6 12h3l2-4 3 8 2-4h2"),
    Setup("M4 7h4m4 0h8M4 17h8m4 0h4M8 7a2 2 0 1 0 4 0a2 2 0 1 0-4 0M12 17a2 2 0 1 0 4 0a2 2 0 1 0-4 0"),
    Info("M22 12a10 10 0 1 1-20 0a10 10 0 1 1 20 0M12 11v6m0-10h.01"),
    Wifi("M3 8a14 14 0 0 1 18 0M6 12a9 9 0 0 1 12 0m-9 4a4.5 4.5 0 0 1 6 0m-3 4h.01"),
    Offline("M4 4l16 16M3 8l2-1.4m3-1.3A14 14 0 0 1 21 8M6 12a9 9 0 0 1 3-1.6m5.5-.3A9 9 0 0 1 18 12m-9 4a4.5 4.5 0 0 1 5-1M12 20h.01"),
    Phone("M9.5 2h5A2.5 2.5 0 0 1 17 4.5v15a2.5 2.5 0 0 1-2.5 2.5h-5A2.5 2.5 0 0 1 7 19.5v-15A2.5 2.5 0 0 1 9.5 2ZM11 18.5h2"),
    Computer("M6 4h12a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2ZM2 20h20m-13-4-1 4m7-4 1 4"),
    Folder("M3 7a2 2 0 0 1 2-2h5l2 2h7a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"),
    Check("M5 12l4 4L19 6"),
    Shield("M12 2l8 4v5a11 11 0 0 1-8 10 11 11 0 0 1-8-10V6zM9 11l2 2 4-4"),
    Chevron("M7 10l5 5 5-5"),
    Search("M5 10.5a5.5 5.5 0 1 0 11 0a5.5 5.5 0 1 0-11 0M15 15l4 4"),
    Key("M4 12a4 4 0 1 0 8 0a4 4 0 1 0-8 0M12 12h9m-3 0v3m3-3v2"),
    Attention("M12 3L2.5 20h19L12 3zM12 9v4m0 3h.01");

    val vector by lazy {
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .addPath(
                pathData = PathParser().parsePathString(path).toNodes(),
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
            .build()
    }
}

@Composable
internal fun Glyph(icon: SyncIcon, size: Dp = 20.dp, modifier: Modifier = Modifier) {
    Icon(icon.vector, contentDescription = null, modifier = modifier.size(size))
}

@Composable
internal fun IconTile(
    icon: SyncIcon,
    container: Color = MaterialTheme.colorScheme.secondaryContainer,
    content: Color = MaterialTheme.colorScheme.onSecondaryContainer,
    size: Dp = 34.dp,
    iconSize: Dp = 18.dp,
    radius: Dp = 11.dp,
    border: BorderStroke? = null,
) {
    Surface(color = container, contentColor = content, shape = RoundedCornerShape(radius), border = border) {
        Box(Modifier.size(size), contentAlignment = Alignment.Center) { Glyph(icon, iconSize) }
    }
}

@Composable
internal fun ScreenHeading(title: String, subtitle: String) {
    Column(Modifier.padding(start = 3.dp, top = 6.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, style = MaterialTheme.typography.headlineLarge, modifier = Modifier.semantics { heading() })
        Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun SectionTitle(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(start = 3.dp).semantics { heading() },
    )
}

@Composable
internal fun ButtonLabel(icon: SyncIcon, label: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(icon, 18.dp)
        Text(label, modifier = Modifier.weight(1f, fill = false))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SetupField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    icon: SyncIcon? = null,
    supporting: String? = null,
    singleLine: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    enabled: Boolean = true,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    val interaction = remember { MutableInteractionSource() }
    val selection = TextSelectionColors(scheme.primary, scheme.primary.copy(alpha = 0.30f))
    val colors = OutlinedTextFieldDefaults.colors(
        focusedContainerColor = scheme.surface,
        unfocusedContainerColor = scheme.surface,
        disabledContainerColor = scheme.surface,
    )

    CompositionLocalProvider(LocalTextSelectionColors provides selection) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(top = 8.dp),
            enabled = enabled,
            singleLine = singleLine,
            minLines = if (singleLine) 1 else 3,
            maxLines = if (singleLine) 1 else 5,
            textStyle = MaterialTheme.typography.bodyLarge.copy(
                color = if (enabled) scheme.onSurface else scheme.onSurface.copy(alpha = 0.38f),
            ),
            cursorBrush = SolidColor(scheme.primary),
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            interactionSource = interaction,
            decorationBox = { innerTextField ->
                OutlinedTextFieldDefaults.DecorationBox(
                    // Keep the cutout open for empty fields while the editable value stays empty.
                    value = value.ifEmpty { " " },
                    innerTextField = innerTextField,
                    enabled = enabled,
                    singleLine = singleLine,
                    visualTransformation = VisualTransformation.None,
                    interactionSource = interaction,
                    label = { Text(label) },
                    leadingIcon = icon?.let { { Glyph(it, 18.dp) } },
                    supportingText = supporting?.let { { Text(it) } },
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                    container = {
                        OutlinedTextFieldDefaults.Container(
                            enabled = enabled,
                            isError = false,
                            interactionSource = interaction,
                            colors = colors,
                            shape = shape,
                        )
                    },
                )
            },
        )
    }
}
