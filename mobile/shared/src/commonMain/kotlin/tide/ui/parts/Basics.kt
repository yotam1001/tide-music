package tide.ui.parts

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import tide.ui.state.TideUi
import tide.ui.theme.Icons
import tide.ui.theme.Tide

val LocalUi = staticCompositionLocalOf<TideUi> { error("TideUi is missing") }

/** Space the status bar, the tab bar and the mini player take from a page that draws behind them. */
data class Edges(val top: Dp = 0.dp, val bottom: Dp = 0.dp, val side: Dp = 16.dp)
val LocalEdges = compositionLocalOf { Edges() }

/** Stands in for the phone's bars in renders, where there is no phone. */
internal val LocalBars = staticCompositionLocalOf<PaddingValues?> { null }

/** What the status bar, the navigation bar and the camera cut-out cover. */
@Composable
internal fun screenInsets(): PaddingValues = LocalBars.current ?: WindowInsets.systemBars.union(WindowInsets.displayCutout).asPaddingValues()

/**
 * Text that lines up with the page, whatever language it is in: a Hebrew title in an English page
 * still starts at the page's edge, with its own words in their own order.
 */
@Composable
fun Words(
    text: String, style: TextStyle, modifier: Modifier = Modifier, color: Color = Tide.colors.text, lines: Int = 1,
    align: TextAlign = if (LocalLayoutDirection.current == LayoutDirection.Ltr) TextAlign.Left else TextAlign.Right,
) = Text(text, modifier, color = color, style = style, maxLines = lines, overflow = TextOverflow.Ellipsis, textAlign = align)

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier, action: String? = null, onAction: () -> Unit = {}) {
    Row(modifier.fillMaxWidth().padding(start = LocalEdges.current.side, end = LocalEdges.current.side - if (action != null) 12.dp else 0.dp), verticalAlignment = Alignment.CenterVertically) {
        Words(text, Tide.type.section, Modifier.weight(1f).semantics { heading() }, lines = 2)
        if (action != null) TextAction(action, onClick = onAction)
    }
}

@Composable
fun TextAction(text: String, modifier: Modifier = Modifier, color: Color = Tide.colors.accentInk, onClick: () -> Unit) {
    Box(modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 12.dp), Alignment.Center) {
        Words(text, Tide.type.label, color = color)
    }
}

/** True where buttons lie on a picture; they then bring ground of their own and show on any of them. */
val LocalOverPhoto = compositionLocalOf { false }

@Composable
fun IconAction(
    icon: ImageVector, label: String, modifier: Modifier = Modifier, tint: Color = Tide.colors.text, glyph: Dp = 23.dp, enabled: Boolean = true,
    /** What holding it does, and how a screen reader calls that. */
    onLong: Pair<String, () -> Unit>? = null, onClick: () -> Unit,
) {
    val over = LocalOverPhoto.current
    Box(
        modifier.size(48.dp).then(if (over) Modifier.drawBehind { drawCircle(Color.Black.copy(alpha = .46f), 20.dp.toPx()); drawCircle(Color.White.copy(alpha = .14f), 20.dp.toPx(), style = Stroke(1.dp.toPx())) } else Modifier)
            .combinedClickable(remember { MutableInteractionSource() }, ripple(bounded = false, radius = 24.dp), enabled, role = Role.Button, onLongClickLabel = onLong?.first, onLongClick = onLong?.second, onClick = onClick)
            .semantics { contentDescription = label }.alpha(if (enabled) 1f else .35f),
        Alignment.Center,
    ) { Icon(icon, null, Modifier.size(glyph), tint) }
}

/** The berry button. One per view, for the thing the listener came to do. */
@Composable
fun MainButton(text: String, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true, onClick: () -> Unit) =
    Pill(text, modifier, icon, Tide.colors.accent, Tide.colors.onAccent, null, enabled, onClick)

/** The one large button on a page about music. It squares off while its music plays, as the player's does. */
@Composable
fun PlayCircle(playing: Boolean, modifier: Modifier = Modifier, side: Dp = 60.dp, enabled: Boolean = true, label: String = "Play", onClick: () -> Unit) {
    val c = Tide.colors
    val corner by animateDpAsState(if (playing) side * .32f else side / 2, if (Tide.motion) tween(220) else snap())
    Box(
        modifier.size(side).alpha(if (enabled) 1f else .45f).clip(RoundedCornerShape(corner)).background(c.accent).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = if (playing) "Pause" else label },
        Alignment.Center,
    ) { Icon(if (playing) Icons.Pause else Icons.Play, null, Modifier.size(side * .46f), c.onAccent) }
}

@Composable
fun QuietButton(text: String, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true, onClick: () -> Unit) =
    Pill(text, modifier, icon, Tide.colors.text.copy(alpha = .07f), Tide.colors.text, BorderStroke(1.dp, Tide.colors.text.copy(alpha = .10f)), enabled, onClick)

@Composable
private fun Pill(text: String, modifier: Modifier, icon: ImageVector?, ground: Color, ink: Color, edge: BorderStroke?, enabled: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(24.dp)
    Row(
        modifier.heightIn(min = 48.dp).alpha(if (enabled) 1f else .45f).clip(shape).background(ground).then(if (edge != null) Modifier.border(edge, shape) else Modifier)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(start = if (icon == null) 22.dp else 17.dp, end = 22.dp, top = 8.dp, bottom = 8.dp),
        Arrangement.Center, Alignment.CenterVertically,
    ) {
        if (icon != null) { Icon(icon, null, Modifier.size(20.dp), ink); Spacer(Modifier.width(8.dp)) }
        Words(text, Tide.type.strong, color = ink)
    }
}

@Composable
fun Chip(text: String, selected: Boolean, modifier: Modifier = Modifier, icon: ImageVector? = null, onClick: () -> Unit) {
    val c = Tide.colors
    // 36dp to look at, 48dp to touch.
    Box(modifier.heightIn(min = 48.dp).selectable(selected, remember { MutableInteractionSource() }, null, role = Role.Tab, onClick = onClick), Alignment.Center) {
        Row(
            Modifier.heightIn(min = 36.dp).clip(RoundedCornerShape(18.dp)).background(if (selected) c.accent else c.text.copy(alpha = .08f)).padding(horizontal = 15.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) { Icon(icon, null, Modifier.size(17.dp), if (selected) c.onAccent else c.muted); Spacer(Modifier.width(7.dp)) }
            Words(text, Tide.type.label, color = if (selected) c.onAccent else c.text)
        }
    }
}

/** One choice out of a few, in a row that keeps the chosen one in sight. */
@Composable
fun ChipRow(names: List<String>, chosen: Int, modifier: Modifier = Modifier, onChoose: (Int) -> Unit) {
    val list = rememberLazyListState((chosen - 1).coerceAtLeast(0))
    LaunchedEffect(chosen) {
        val seen = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == chosen }
        if (chosen >= 0 && (seen == null || seen.offset < 0 || seen.offset + seen.size > list.layoutInfo.viewportEndOffset)) list.animateScrollToItem((chosen - 1).coerceAtLeast(0))
    }
    LazyRow(modifier, list, PaddingValues(horizontal = LocalEdges.current.side), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        itemsIndexed(names, key = { _, name -> name }) { i, name -> Chip(name, i == chosen) { onChoose(i) } }
    }
}

@Composable
fun Switch(checked: Boolean, modifier: Modifier = Modifier) {
    val c = Tide.colors
    val x by animateDpAsState(if (checked) 22.dp else 3.dp, if (Tide.motion) tween(120) else snap())
    Box(modifier.size(46.dp, 27.dp).clip(CircleShape).background(if (checked) c.accent else c.rail)) {
        Box(Modifier.offset(x, 3.dp).size(21.dp).clip(CircleShape).background(c.onAccent))
    }
}

/** A labelled switch whose whole row is the target. */
@Composable
fun SwitchRow(title: String, detail: String? = null, checked: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        modifier.fillMaxWidth().alpha(if (enabled) 1f else .45f).toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange).heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Words(title, Tide.type.row, lines = 3)
            if (detail != null) Words(detail, Tide.type.meta, Modifier.padding(top = 2.dp), Tide.colors.muted, lines = 6)
        }
        Switch(checked)
    }
}

@Composable
fun MenuRow(icon: ImageVector, text: String, detail: String? = null, modifier: Modifier = Modifier, tint: Color = Tide.colors.muted, ink: Color = Tide.colors.text, trailing: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    Row(
        modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 52.dp).padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(22.dp), tint)
        Spacer(Modifier.width(18.dp))
        Column(Modifier.weight(1f)) {
            Words(text, Tide.type.row, color = ink, lines = 2)
            if (detail != null) Words(detail, Tide.type.meta, color = Tide.colors.muted, lines = 2)
        }
        trailing?.invoke()
    }
}

@Composable
fun Field(
    value: String, onChange: (String) -> Unit, hint: String, modifier: Modifier = Modifier, icon: ImageVector? = null, ime: ImeAction = ImeAction.Done,
    capitals: KeyboardCapitalization = KeyboardCapitalization.None, onDone: () -> Unit = {}, leading: (@Composable () -> Unit)? = null, trailing: (@Composable () -> Unit)? = null,
    /** Anything but plain text is a code or an address, which the keyboard must leave as it is typed. */
    keyboard: KeyboardType = KeyboardType.Text,
) {
    val c = Tide.colors
    BasicTextField(
        value = value, onValueChange = onChange, modifier = modifier.holdsCursor().semantics { contentDescription = hint }, singleLine = true, textStyle = Tide.type.row.copy(color = c.text), cursorBrush = SolidColor(c.accentInk),
        visualTransformation = if (keyboard == KeyboardType.Password) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(imeAction = ime, capitalization = capitals, keyboardType = keyboard, autoCorrectEnabled = if (keyboard == KeyboardType.Text) null else false), keyboardActions = KeyboardActions { onDone() },
        decorationBox = { inner ->
            Row(Modifier.heightIn(min = 50.dp).clip(RoundedCornerShape(25.dp)).background(if (c.light) c.window.mixText(c.text) else c.raised).border(1.dp, c.outline, RoundedCornerShape(25.dp)), verticalAlignment = Alignment.CenterVertically) {
                if (leading != null) leading() else if (icon != null) Icon(icon, null, Modifier.padding(start = 16.dp).size(20.dp), c.muted)
                Box(Modifier.weight(1f).padding(start = if (leading != null) 0.dp else 12.dp, end = 12.dp), Alignment.CenterStart) {
                    if (value.isEmpty()) Words(hint, Tide.type.row, color = c.muted)
                    inner()
                }
                trailing?.invoke()
            }
        },
    )
}

private fun Color.mixText(text: Color) = Color(red * .96f + text.red * .04f, green * .96f + text.green * .04f, blue * .96f + text.blue * .04f)

/** A page's coloured top, fading into the window as on desktop. */
fun Modifier.glow(color: Color, window: Color, height: Dp): Modifier = drawBehind {
    val h = minOf(height.toPx(), size.height)
    // On into what shows while an iPhone lets the page bounce.
    drawRect(color, Offset(0f, -size.width), Size(size.width, size.width))
    drawRect(Brush.verticalGradient(0f to color, .45f to color.copy(alpha = .55f), 1f to color.copy(alpha = 0f), startY = 0f, endY = h), size = size.copy(height = h))
}

fun Modifier.tap(onClick: () -> Unit, onLong: (() -> Unit)? = null, label: String? = null) =
    combinedClickable(onClickLabel = label, onLongClickLabel = if (onLong != null) "More options" else null, onLongClick = onLong, onClick = onClick)

@Composable
fun Hairline(modifier: Modifier = Modifier) = Box(modifier.fillMaxWidth().height(1.dp).background(Tide.colors.divider))

@Composable
fun Explicit(modifier: Modifier = Modifier) {
    val c = Tide.colors
    Box(modifier.semantics { contentDescription = "Explicit" }.clip(RoundedCornerShape(3.dp)).background(c.muted.copy(alpha = .8f)).padding(horizontal = 4.dp), Alignment.Center) {
        Words("E", Tide.type.tiny, color = c.window)
    }
}
