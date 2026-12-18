@file:OptIn(ExperimentalDesignUiApi::class, ExperimentalOneConfigUiApi::class)

package org.polyfrost.oneclient.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.polyfrost.compose.backend.asComposeImageBitmap
import org.polyfrost.compose.render.PolyBitmap
import org.polyfrost.design.ui.ExperimentalDesignUiApi
import org.polyfrost.design.ui.components.ModalDialog
import org.polyfrost.design.ui.components.ScrollContainer
import org.polyfrost.design.ui.components.Text
import org.polyfrost.design.ui.theme.PolyTheme
import org.polyfrost.oneclient.api.BundleService.FileView
import org.polyfrost.oneclient.api.BundleService.UpdateMode
import org.polyfrost.oneconfig.api.ui.v1.ExperimentalOneConfigUiApi
import org.polyfrost.oneconfig.api.ui.v1.platform.OneConfigComposeScreen
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

internal fun FileView.displayName(): String = name().takeUnless { it.isNullOrBlank() } ?: path().substringAfterLast('/')

internal fun UpdateMode.label(): String = tr("oneclient.ui.update_mode.${name.lowercase()}")

@Composable
internal fun Dialog(onDismiss: () -> Unit, width: Dp = 520.dp, content: @Composable ColumnScope.() -> Unit) {
    ModalDialog(onDismiss = onDismiss, width = width, dismissOnScrim = false, scrollBody = false, content = content)
}

@Composable
internal fun ColumnScope.ScrollBody(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    ScrollContainer(rememberScrollState(), modifier.weight(1f, fill = false), scrollbar = true) {
        Column(Modifier.fillMaxWidth().padding(end = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
internal fun Secondary(text: String, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) {
    Text(
        text,
        modifier,
        color = PolyTheme.current.textColorSecondary,
        style = PolyTheme.current.typography.small,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun Heading(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = PolyTheme.current.typography.body.copy(fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxWidth().clip(PolyTheme.current.shapes.medium).background(PolyTheme.current.componentBackground)
            .border(1.dp, PolyTheme.current.borderColor, PolyTheme.current.shapes.medium).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
internal fun Buttons(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically, content = content)
}

@Composable
internal fun FileRow(file: FileView, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (!file.icon().isNullOrBlank()) RemoteIcon(file.icon(), 32.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Heading(file.displayName())
            val tags = buildList {
                if (!file.authors().isNullOrEmpty()) add(tr("oneclient.ui.file.by", file.authors().joinToString(", ")))
                if (file.optional()) add(tr("oneclient.ui.file.optional"))
                if (file.advanced()) add(tr("oneclient.ui.file.advanced"))
            }
            if (tags.isNotEmpty()) Secondary(tags.joinToString(" · "), maxLines = 1)
            if (!file.description().isNullOrBlank()) Secondary(file.description(), maxLines = 2)
        }
        trailing()
    }
}

@Composable
internal fun RemoteIcon(url: String?, size: Dp) {
    val bitmap = produceState(url?.let(IconCache::peek), url) {
        if (url != null && value == null) value = withContext(Dispatchers.IO) { IconCache.load(url) }
    }.value
    val frame = Modifier.size(size).clip(PolyTheme.current.shapes.small)
    if (bitmap != null) Image(bitmap, null, frame) else Box(frame.background(PolyTheme.current.componentBackground))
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
