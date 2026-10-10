package dev.parthd.android.chat.markdown

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color as AndroidColor
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.parthd.android.R
import dev.parthd.android.ui.theme.FactoryColors
import dev.parthd.android.ui.theme.FactoryTheme
import java.io.ByteArrayInputStream

/** Desktop's Core UI v2 mermaid palettes. */
private fun mermaidTheme(colors: FactoryColors): String = if (colors.isDark) {
    """{"fg":"#fdfcfb","textOnLightFill":"#1d1a18","textOnDarkFill":"#fdfcfb","line":"#6b615c","nodeFill":"#1d1a18","nodeBorder":"#38322f","subtleFill":"#151311","subtleBorder":"#2e2926","accent":"#ff5a00","accentText":"#ffa675","accentDim":"#210b00","accentBorder":"#7a2b00"}"""
} else {
    """{"fg":"#1d1a18","textOnLightFill":"#1d1a18","textOnDarkFill":"#fdfcfb","line":"#80756f","nodeFill":"#ffffff","nodeBorder":"#b5ada7","subtleFill":"#f4f1ef","subtleBorder":"#d2ccc7","accent":"#ff5a00","accentText":"#b34000","accentDim":"#fff3ed","accentBorder":"#ffc9ad"}"""
}

/** Heights of rendered diagrams, so a row scrolled back into view does not jump while it re-renders. */
private val renderedHeights = object : LinkedHashMap<String, Int>(32, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?) = size > 64
}

private const val ASSET_BASE = "file:///android_asset/mermaid/"

private class DiagramBridge(
    private val source: String,
    private val theme: String,
    private val zoomable: Boolean,
    private val onRendered: (Int) -> Unit,
    private val onFailed: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())

    @JavascriptInterface fun source(): String = source

    @JavascriptInterface fun theme(): String = theme

    @JavascriptInterface fun zoomable(): Boolean = zoomable

    @JavascriptInterface fun rendered(height: Float) {
        main.post { onRendered(height.toInt()) }
    }

    @JavascriptInterface fun failed(message: String) {
        main.post { onFailed(message) }
    }
}

/** Only the bundled mermaid page loads; every other request gets an empty answer. */
private class AssetsOnly : WebViewClient() {
    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
        if (request.url.toString().startsWith(ASSET_BASE)) null else WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
}

// JavaScript runs only the bundled mermaid page, and the client refuses any other URL.
@SuppressLint("SetJavaScriptEnabled")
private fun diagramView(context: Context, bridge: DiagramBridge, zoomable: Boolean): WebView = WebView(context).apply {
    setBackgroundColor(AndroidColor.TRANSPARENT)
    settings.javaScriptEnabled = true
    settings.blockNetworkLoads = true
    settings.allowContentAccess = false
    settings.setSupportZoom(zoomable)
    settings.builtInZoomControls = zoomable
    settings.displayZoomControls = false
    isVerticalScrollBarEnabled = zoomable
    isHorizontalScrollBarEnabled = zoomable
    webViewClient = AssetsOnly()
    addJavascriptInterface(bridge, "Diagram")
    loadUrl(ASSET_BASE + "index.html")
}

/**
 * A mermaid fence drawn by the bundled mermaid in a WebView, styled with desktop's palette. While
 * the fence streams, or when the diagram does not parse, it shows as a code block. Tap opens a
 * zoomable full-screen view, like desktop's diagram viewer.
 */
@Composable
fun MermaidBlock(source: String, closed: Boolean) {
    val colors = FactoryTheme.colors
    val theme = mermaidTheme(colors)
    val width = LocalWindowInfo.current.containerSize.width
    // The diagram's height depends on the width it was laid out at, so rotation renders it again.
    val cacheKey = "${colors.isDark}\n$width\n$source"
    var height by remember(cacheKey) { mutableStateOf(renderedHeights[cacheKey]) }
    var failed by remember(cacheKey) { mutableStateOf(false) }
    var zoomed by remember { mutableStateOf(false) }
    if (!closed || failed) {
        CodeBlock("mermaid", source)
        return
    }
    val shape = FactoryTheme.shapes.surface
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, colors.borderOuter, shape)
            .padding(8.dp),
    ) {
        key(cacheKey) {
            AndroidView(
                factory = { context ->
                    val bridge = DiagramBridge(
                        source,
                        theme,
                        zoomable = false,
                        onRendered = { renderedHeights[cacheKey] = it; height = it },
                        onFailed = { failed = true },
                    )
                    diagramView(context, bridge, zoomable = false)
                },
                onRelease = { it.destroy() },
                modifier = Modifier.fillMaxWidth().height((height ?: 120).dp),
            )
        }
        // The WebView would eat the tap, so a transparent layer on top takes it.
        Box(
            Modifier.matchParentSize().clickable(role = Role.Button, onClickLabel = stringResource(R.string.chat_mermaid_open)) { zoomed = true },
        )
    }
    if (zoomed) {
        Dialog(onDismissRequest = { zoomed = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Column(Modifier.fillMaxSize().background(colors.surface).safeDrawingPadding()) {
                Box(Modifier.fillMaxWidth().padding(4.dp), contentAlignment = Alignment.CenterEnd) {
                    Box(
                        Modifier.size(48.dp).clickable(role = Role.Button) { zoomed = false },
                        contentAlignment = Alignment.Center,
                    ) {
                        Image(
                            painter = painterResource(R.drawable.ic_x),
                            contentDescription = stringResource(R.string.chat_mermaid_close),
                            modifier = Modifier.size(18.dp),
                            colorFilter = ColorFilter.tint(colors.textSecondary),
                        )
                    }
                }
                AndroidView(
                    factory = { context ->
                        diagramView(context, DiagramBridge(source, theme, zoomable = true, onRendered = {}, onFailed = {}), zoomable = true)
                    },
                    onRelease = { it.destroy() },
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
            }
        }
    }
}
