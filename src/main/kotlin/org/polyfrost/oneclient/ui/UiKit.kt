@file:OptIn(ExperimentalDesignUiApi::class, ExperimentalOneConfigUiApi::class)

package org.polyfrost.oneclient.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.polyfrost.compose.backend.asComposeImageBitmap
import org.polyfrost.compose.render.PolyBitmap
import org.polyfrost.design.ui.ExperimentalDesignUiApi
import org.polyfrost.design.ui.a11y.A11yRole
import org.polyfrost.design.ui.a11y.Motion
import org.polyfrost.design.ui.components.Card
import org.polyfrost.design.ui.components.DialogTitle
import org.polyfrost.design.ui.components.Divider
import org.polyfrost.design.ui.components.Icon
import org.polyfrost.design.ui.components.IconButton
import org.polyfrost.design.ui.components.ModalDialog
import org.polyfrost.design.ui.components.ScrollContainer
import org.polyfrost.design.ui.components.Switch
import org.polyfrost.design.ui.components.Text
import org.polyfrost.design.ui.components.TooltipBox
import org.polyfrost.design.ui.components.control
import org.polyfrost.design.ui.components.polyGlassSurface
import org.polyfrost.design.ui.theme.PolyTheme
import org.polyfrost.design.ui.theme.ProvidePolyTheme
import org.polyfrost.design.ui.theme.ThemeStyle
import org.polyfrost.oneclient.api.BundleService.FileRef
import org.polyfrost.oneclient.api.BundleService.FileView
import org.polyfrost.oneclient.api.BundleService.UpdateMode
import org.polyfrost.oneconfig.api.ui.v1.ExperimentalOneConfigUiApi
import org.polyfrost.oneconfig.api.ui.v1.platform.OneConfigComposeScreen

private val WindowWidth = 900.dp
private val WindowHeight = 620.dp
private const val PAGE_OPACITY = 0.88f
private const val GLOW_OPACITY = 0.25f
private const val GLOW_RADIUS = 500f

internal val PageGutter = 25.dp
private val CardGap = 12.dp

internal fun FileView.displayName(): String = name().takeUnless { it.isNullOrBlank() } ?: path().substringAfterLast('/')

internal fun UpdateMode.label(): String = tr("oneclient.ui.update_mode.${name.lowercase()}")

@Composable
internal fun Line(text: String, modifier: Modifier = Modifier, style: TextStyle = PolyTheme.typography.bodyMedium, color: Color = Color.Unspecified) {
    Text(text, modifier, color, style, 1, TextOverflow.Ellipsis)
}

@Composable
internal fun Secondary(text: String, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE, style: TextStyle = PolyTheme.typography.small, align: TextAlign? = null) {
    Text(text, modifier, PolyTheme.current.textColorSecondary, style, maxLines, TextOverflow.Ellipsis, textAlign = align)
}

@Composable
internal fun Window(
    onClose: () -> Unit,
    header: @Composable RowScope.() -> Unit,
    footer: (@Composable RowScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val fade = remember { Animatable(0f) }
    LaunchedEffect(Unit) { fade.animateTo(1f, Motion.tweenSpec()) }
    ProvidePolyTheme(scaleToUi = true) {
        val theme = PolyTheme.current
        val shape = theme.backgroundShape
        val accent = PolyTheme.accent
        val shadow = Shadow(50.dp, theme.shadowColor, 4.dp, DpOffset(0.dp, 13.dp), 0.42f)
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                Modifier.padding(16.dp).sizeIn(maxWidth = WindowWidth, maxHeight = WindowHeight).fillMaxSize().graphicsLayer { this.alpha = fade.value }
                    .then(if (theme.shadowEnabled) Modifier.dropShadow(shape, shadow) else Modifier)
                    .polyGlassSurface(shape).clip(shape)
                    .drawBehind { if (theme.style == ThemeStyle.Flat) cornerGlows(accent) }
                    .background(if (theme.style == ThemeStyle.Glass) theme.pageBackground else theme.pageBackground.copy(alpha = PAGE_OPACITY))
                    .border(1.dp, theme.borderColor, shape),
            ) {
                Row(
                    Modifier.fillMaxWidth().height(68.dp).padding(horizontal = PageGutter),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    header()
                    IconButton("close", tr("oneclient.ui.close"), onClose)
                }
                Divider()
                Column(Modifier.weight(1f).fillMaxWidth().padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp), content = content)
                if (footer != null) {
                    Divider()
                    Row(
                        Modifier.fillMaxWidth().height(60.dp).padding(horizontal = PageGutter),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        content = footer,
                    )
                }
            }
        }
    }
}

@Composable
internal fun Logo() {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon("/assets/oneclient/ui/logo.svg", null, Modifier.size(28.dp), PolyTheme.current.textColor)
        Icon("/assets/oneclient/ui/oneclient.svg", "OneClient", Modifier.size(117.dp, 24.dp), PolyTheme.current.textColor)
    }
}

@Composable
internal fun RowScope.Title(text: String, onBack: (() -> Unit)? = null) {
    if (onBack != null) IconButton("left-arrow", tr("oneclient.ui.back"), onBack, tint = PolyTheme.current.textColor)
    Line(text, Modifier.weight(1f), PolyTheme.typography.title)
}

private fun DrawScope.cornerGlows(accent: Color) {
    for (center in listOf(Offset(size.width * 0.1f, -size.height * 0.28f), Offset(size.width * 0.64f, size.height * 1.05f))) {
        val radius = GLOW_RADIUS.dp.toPx()
        drawCircle(
            Brush.radialGradient(
                0f to accent.copy(alpha = GLOW_OPACITY),
                0.5f to accent.copy(alpha = GLOW_OPACITY * 0.3f),
                1f to Color.Transparent,
                center = center,
                radius = radius,
            ),
            radius,
            center,
        )
    }
}

@Composable
internal fun ColumnScope.PageList(resetKey: Any? = null, content: LazyListScope.() -> Unit) {
    val state = remember(resetKey) { LazyListState() }
    ScrollContainer(state, Modifier.weight(1f).fillMaxWidth(), gutter = PageGutter) {
        LazyColumn(Modifier.fillMaxSize(), state, PaddingValues(horizontal = PageGutter), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

private fun FileView.about(): String? = listOfNotNull(
    authors()?.takeIf { it.isNotEmpty() }?.let { tr("oneclient.ui.file.by", it.joinToString(", ")) },
    description()?.takeIf { it.isNotBlank() },
).joinToString("\n").takeIf { it.isNotEmpty() }

@Composable
internal fun ModRow(
    file: FileView,
    on: Boolean,
    onToggle: () -> Unit,
    enabled: Boolean = true,
    badge: (@Composable () -> Unit)? = null,
    trailing: @Composable () -> Unit = {},
) {
    ListRow(Modifier.alpha(if (enabled) 1f else PolyTheme.current.disabledAlpha)) {
        RemoteIcon(file.icon(), 36.dp)
        TooltipBox(file.about(), Modifier.weight(1f)) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Line(file.displayName(), Modifier.weight(1f, fill = false))
                    badge?.invoke()
                }
                if (!file.description().isNullOrBlank()) Secondary(file.description(), maxLines = 1)
            }
        }
        Switch(on, { onToggle() }, enabled = enabled, label = file.displayName(), stateLabel = false)
        trailing()
    }
}

@Composable
internal fun ModCards(files: List<FileView>, ticked: MutableMap<FileRef, Boolean>) {
    Column(verticalArrangement = Arrangement.spacedBy(CardGap)) {
        files.chunked(3).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(CardGap)) {
                row.forEach { file -> ModCard(file, ticked[file.ref()] == true, { ticked[file.ref()] = ticked[file.ref()] != true }, Modifier.weight(1f)) }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun ModCard(file: FileView, on: Boolean, onToggle: () -> Unit, modifier: Modifier) {
    val theme = PolyTheme.current
    val title = file.displayName()
    val strength by Motion.animateFloatAsState(if (on) 1f else 0f)
    val accent = PolyTheme.accent
    TooltipBox(file.about(), modifier) {
        Card(Modifier.fillMaxWidth().height(150.dp), onToggle, title) {
            Column(Modifier.fillMaxSize()) {
                Column(
                    Modifier.weight(1f).fillMaxWidth()
                        .drawBehind {
                            drawRect(Brush.verticalGradient(0.5f to accent.copy(alpha = 0f), 1f to accent.copy(alpha = 0.2f * strength)))
                        }.padding(12.dp, 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    RemoteIcon(file.icon(), 44.dp)
                    if (!file.description().isNullOrBlank()) Secondary(file.description(), maxLines = 2, style = theme.typography.caption, align = TextAlign.Center)
                }
                Box(
                    Modifier.fillMaxWidth().height(36.dp).background(theme.textColor.copy(alpha = 0.08f * (1f - strength))).background(theme.accentBrush, alpha = strength)
                        .control(title, onToggle, A11yRole.Switch, checked = on, indication = false).padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Line(title, style = theme.typography.body, color = lerp(theme.textColor.copy(alpha = 0.75f), theme.accentTextColor, strength))
                }
            }
        }
    }
}

@Composable
internal fun Dialog(onDismiss: () -> Unit, title: String, width: Dp, buttons: @Composable RowScope.() -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ProvidePolyTheme(scaleToUi = true) {
        ModalDialog(onDismiss, width = width, title = { DialogTitle(title) }, buttons = buttons, dismissOnScrim = false, scrollBody = false, content = content)
    }
}

@Composable
internal fun ColumnScope.ScrollList(maxHeight: Dp, gap: Dp = 8.dp, content: @Composable ColumnScope.() -> Unit) {
    ScrollContainer(rememberScrollState(), Modifier.weight(1f, fill = false).heightIn(max = maxHeight)) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(gap), content = content)
    }
}

@Composable
internal fun ListRow(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    val theme = PolyTheme.current
    Row(
        modifier.fillMaxWidth().background(theme.chipBackground, theme.shapes.medium).border(1.dp, theme.borderColor, theme.shapes.medium).padding(12.dp, 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
internal fun RemoteIcon(url: String?, size: Dp) {
    val present = !url.isNullOrBlank()
    val bitmap = produceState(url?.let(IconCache::peek), url) {
        if (url != null && present && value == null) value = withContext(Dispatchers.IO) { IconCache.load(url) }
    }.value
    if (bitmap != null) Image(bitmap, null, Modifier.size(size).clip(PolyTheme.shapes.medium))
    else Box(Modifier.size(size), contentAlignment = Alignment.Center) { Icon("dots-grid", null, Modifier.size(size * 0.7f), PolyTheme.current.textColorSecondary) }
}

private object IconCache {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build()
    private val cache = ConcurrentHashMap<String, ImageBitmap>()
    private val failed = ConcurrentHashMap.newKeySet<String>()

    fun peek(url: String): ImageBitmap? = cache[url]

    fun load(url: String): ImageBitmap? {
        cache[url]?.let { return it }
        if (url in failed) return null
        val bitmap = runCatching {
            val request = HttpRequest.newBuilder(URI.create(url)).header("User-Agent", "Polyfrost/oneclient").timeout(Duration.ofSeconds(15)).build()
            val response = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
            if (response.statusCode() != 200) null else PolyBitmap.decode(response.body())?.asComposeImageBitmap()
        }.getOrNull()
        if (bitmap == null) failed += url else cache[url] = bitmap
        return bitmap
    }
}

@Composable
internal fun OneConfigComposeScreen.CloseNow() {
    LaunchedEffect(Unit) { dismiss() }
}
