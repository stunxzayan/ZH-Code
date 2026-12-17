package dev.zhcode.app.engine

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.HttpAuthHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/** The engine owns chat/session state. Recomposition and tab switches never reload it. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun EngineWebView(
    token: String,
    connectUrl: String,
    visible: Boolean,
    modifier: Modifier,
    chooseFile: (WebChromeClient.FileChooserParams, ValueCallback<Array<Uri>>) -> Unit,
    onDownload: (String, String) -> Unit,
    onMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val saved = rememberSaveable { Bundle() }
    var canGoBack by remember { mutableStateOf(false) }
    val web = remember {
        WebView(context).apply {
            setBackgroundColor(android.graphics.Color.rgb(14, 17, 23))
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = false
                safeBrowsingEnabled = true
            }
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
            webViewClient = object : WebViewClient() {
                override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String, realm: String?) {
                    if (host == "127.0.0.1" && EngineEndpoint.isLocal(view.url ?: "")) handler.proceed("opencode", token)
                    else handler.cancel()
                }
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val url = request.url.toString()
                    if (EngineEndpoint.isLocal(url)) return false
                    if (request.isForMainFrame && request.url.scheme == "https" && request.url.userInfo == null) {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, request.url).addCategory(Intent.CATEGORY_BROWSABLE)) }
                            .onFailure { onMessage("No browser is available to open this link.") }
                    }
                    return true
                }
                override fun onPageFinished(view: WebView, url: String) { canGoBack = view.canGoBack() }
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                    if (request.isForMainFrame) onMessage("The workbench lost its connection. Check the engine in Setup, then reopen Chat.")
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                    chooseFile(params, callback)
                    return true
                }
            }
            setDownloadListener { url, _, _, mime, _ ->
                if (EngineEndpoint.isLocal(url)) onDownload(url, mime ?: "application/octet-stream")
                else onMessage("Use Sessions backup in Setup to export conversations.")
            }
            if (saved.isEmpty || restoreState(saved) == null) loadUrl(connectUrl)
        }
    }
    BackHandler(enabled = visible && canGoBack) { web.goBack() }
    DisposableEffect(owner, web) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> web.onResume()
                Lifecycle.Event.ON_PAUSE -> { web.saveState(saved); web.onPause() }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            web.saveState(saved)
            web.stopLoading()
            web.destroy()
        }
    }
    AndroidView(factory = { web }, modifier = modifier, update = {
        it.visibility = if (visible) android.view.View.VISIBLE else android.view.View.INVISIBLE
    })
}
