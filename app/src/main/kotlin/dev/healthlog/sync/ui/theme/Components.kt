package dev.healthlog.sync.ui.theme

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp

object Space {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val gutter = 20.dp
}

private val CardShape = RoundedCornerShape(20.dp)
private val ControlShape = RoundedCornerShape(14.dp)

/** A scrolling page on the page colour, with the system bars kept clear. */
@Composable
fun Page(content: @Composable ColumnScope.() -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(HL.colors.page),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.gutter, vertical = Space.lg),
            verticalArrangement = Arrangement.spacedBy(Space.lg),
            content = content,
        )
    }
}

/** Screen title and at most one sentence below it. */
@Composable
fun PageHeader(title: String, subtitle: String? = null) {
    Column(Modifier.padding(top = Space.lg, bottom = Space.xs), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        Text(title, style = MaterialTheme.typography.headlineSmall, color = HL.colors.textPrimary, modifier = Modifier.semantics { heading() })
        if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodyLarge, color = HL.colors.textSecondary)
    }
}

@Composable
fun HLCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(HL.colors.card)
            .padding(Space.lg),
        verticalArrangement = Arrangement.spacedBy(Space.md),
        content = content,
    )
}

/** A card's title and at most one sentence. Warning and error tint the title only. */
@Composable
fun CardTitle(title: String, text: String? = null, tone: Tone = Tone.Neutral) {
    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = tone.color(), modifier = Modifier.semantics { heading() })
        if (text != null) Text(text, style = MaterialTheme.typography.bodyLarge, color = HL.colors.textSecondary)
    }
}

/** [content] is read out when it appears or changes, for an answer that comes without the user moving to it. */
@Composable
fun Announced(content: @Composable () -> Unit) {
    Box(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) { content() }
}

@Composable
fun Tone.color(): Color = when (this) {
    Tone.Neutral -> HL.colors.textPrimary
    Tone.Warning -> HL.colors.warning
    Tone.Error -> HL.colors.error
}

/** The main action: tinted with the ink, label semibold, no border. */
@Composable
fun PrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val c = HL.colors
    FlatButton(
        text = text,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        container = c.ink.copy(alpha = if (c.isDark) 0.22f else 0.17f),
        content = c.ink,
        weight = FontWeight.SemiBold,
    )
}

/** The second action, or "later": grey fill, regular label, no border. */
@Composable
fun SecondaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val c = HL.colors
    FlatButton(
        text = text,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        container = c.sunken,
        content = c.textPrimary,
        weight = FontWeight.Normal,
    )
}

/**
 * Two actions side by side, same width: the secondary on the left, the
 * primary on the right. When a label does not fit its half in one line, they
 * stack instead, the primary on top.
 */
@Composable
fun ButtonPair(
    secondary: String,
    onSecondary: () -> Unit,
    primary: String,
    onPrimary: () -> Unit,
    enabled: Boolean = true,
) {
    Layout(
        content = {
            SecondaryButton(secondary, onSecondary, enabled = enabled)
            PrimaryButton(primary, onPrimary, enabled = enabled)
        },
        modifier = Modifier.fillMaxWidth(),
    ) { buttons, constraints ->
        val gap = Space.sm.roundToPx()
        val width = constraints.maxWidth
        val half = (width - gap) / 2
        val stacked = buttons.any { it.maxIntrinsicWidth(Constraints.Infinity) > half }
        val (left, right) = buttons.map { it.measure(Constraints.fixedWidth(if (stacked) width else half)) }
        if (stacked) {
            layout(width, right.height + gap + left.height) {
                right.place(0, 0)
                left.place(0, right.height + gap)
            }
        } else {
            layout(width, maxOf(left.height, right.height)) {
                left.placeRelative(0, 0)
                right.placeRelative(half + gap, 0)
            }
        }
    }
}

@Composable
private fun FlatButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    container: Color,
    content: Color,
    weight: FontWeight,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        shape = ControlShape,
        elevation = null,
        contentPadding = PaddingValues(horizontal = Space.md, vertical = Space.sm),
        colors = ButtonDefaults.buttonColors(
            containerColor = container,
            contentColor = content,
            disabledContainerColor = HL.colors.sunken.copy(alpha = 0.6f),
            disabledContentColor = HL.colors.textSecondary,
        ),
    ) {
        // As many lines as the label needs: a large system font must not cut it off.
        Text(text, style = MaterialTheme.typography.labelLarge, fontWeight = weight, textAlign = TextAlign.Center)
    }
}

/** A label and its value in one line, as in a settings list. */
@Composable
fun ValueRow(label: String, value: String, tone: Tone = Tone.Neutral) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 28.dp)
            // Read out as one: the value says nothing without its label.
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, color = HL.colors.textPrimary, modifier = Modifier.weight(1f))
        Text(
            value,
            style = MaterialTheme.typography.bodyLarge,
            color = if (tone == Tone.Neutral) HL.colors.textSecondary else tone.color(),
        )
    }
}

/** A tappable line that leads somewhere, with a chevron. */
@Composable
fun NavRow(label: String, onClick: () -> Unit, tone: Tone = Tone.Neutral) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.lg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, color = tone.color(), modifier = Modifier.weight(1f))
        Chevron(HL.colors.textSecondary)
    }
}

/** A setting that is on or off, with a line below it when [text] says what it covers; the whole row toggles it. */
@Composable
fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit, text: String? = null) {
    val c = HL.colors
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = Space.lg, vertical = if (text == null) 0.dp else Space.md),
        horizontalArrangement = Arrangement.spacedBy(Space.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Text(label, style = MaterialTheme.typography.bodyLarge, color = c.textPrimary)
            if (text != null) Text(text, style = MaterialTheme.typography.bodySmall, color = c.textSecondary)
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = c.card,
                checkedTrackColor = c.ink,
                checkedBorderColor = c.ink,
                uncheckedThumbColor = c.textSecondary,
                uncheckedTrackColor = c.sunken,
                uncheckedBorderColor = c.textSecondary,
            ),
        )
    }
}

/** Rows grouped in one card, divided by hairlines. */
@Composable
fun RowGroup(vararg rows: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(HL.colors.card),
    ) {
        rows.forEachIndexed { i, row ->
            if (i > 0) HorizontalDivider(Modifier.padding(start = Space.lg), thickness = 0.5.dp, color = HL.colors.separator)
            row()
        }
    }
}

@Composable
fun Progress(fraction: Float) {
    LinearProgressIndicator(
        progress = { fraction.coerceIn(0f, 1f) },
        modifier = Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(RoundedCornerShape(3.dp)),
        color = HL.colors.ink,
        trackColor = HL.colors.sunken,
        strokeCap = StrokeCap.Round,
        gapSize = 0.dp,
        drawStopIndicator = {},
    )
}

/** A text field on the sunken surface, without outline or underline. */
@Composable
fun Field(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
) {
    val c = HL.colors
    TextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = keyboardOptions,
        shape = ControlShape,
        textStyle = MaterialTheme.typography.bodyLarge,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = c.sunken,
            unfocusedContainerColor = c.sunken,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            focusedLabelColor = c.textSecondary,
            unfocusedLabelColor = c.textSecondary,
            focusedTextColor = c.textPrimary,
            unfocusedTextColor = c.textPrimary,
            cursorColor = c.ink,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
fun Chevron(color: Color) {
    Canvas(Modifier.size(width = 8.dp, height = 14.dp)) {
        val w = size.width
        val h = size.height
        val stroke = 1.8.dp.toPx()
        drawLine(color, Offset(stroke, stroke), Offset(w - stroke, h / 2), stroke, StrokeCap.Round)
        drawLine(color, Offset(w - stroke, h / 2), Offset(stroke, h - stroke), stroke, StrokeCap.Round)
    }
}

/** A drawn check mark, for something that is done. Decorative: the row it sits in says "done". */
@Composable
fun Tick(color: Color) {
    Canvas(Modifier.size(width = 14.dp, height = 11.dp)) {
        val w = size.width
        val h = size.height
        val stroke = 1.8.dp.toPx()
        drawLine(color, Offset(stroke, h * 0.55f), Offset(w * 0.38f, h - stroke), stroke, StrokeCap.Round)
        drawLine(color, Offset(w * 0.38f, h - stroke), Offset(w - stroke, stroke), stroke, StrokeCap.Round)
    }
}

/** A drawn QR code, as a hint to scan the one HealthLog shows. Not a real code. */
@Composable
fun QrGlyph(modifier: Modifier = Modifier) {
    val ink = HL.colors.ink
    Box(
        modifier
            .size(88.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(HL.colors.sunken),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(56.dp)) { drawQr(ink) }
    }
}

private fun DrawScope.drawQr(ink: Color) {
    val n = 21
    val cell = size.width / n
    fun finder(x: Int, y: Int) {
        drawRoundRect(
            ink, Offset(x * cell, y * cell), Size(7 * cell, 7 * cell),
            CornerRadius(cell * 1.4f), style = Stroke(cell),
        )
        drawRoundRect(ink, Offset((x + 2) * cell, (y + 2) * cell), Size(3 * cell, 3 * cell), CornerRadius(cell * 0.6f))
    }
    finder(0, 0)
    finder(14, 0)
    finder(0, 14)
    // A fixed scatter of modules, so the glyph reads as a code.
    val modules = listOf(
        8 to 1, 10 to 2, 9 to 4, 11 to 5, 8 to 6, 12 to 8, 9 to 9, 14 to 9, 17 to 8, 19 to 10, 1 to 9,
        3 to 10, 5 to 8, 10 to 11, 12 to 12, 15 to 12, 18 to 13, 9 to 14, 11 to 16, 13 to 15, 16 to 16,
        19 to 16, 8 to 18, 10 to 19, 14 to 18, 17 to 19, 19 to 19, 12 to 20, 6 to 11, 20 to 7,
    )
    for ((x, y) in modules) {
        drawRoundRect(ink, Offset(x * cell, y * cell), Size(cell, cell), CornerRadius(cell * 0.3f))
    }
}
