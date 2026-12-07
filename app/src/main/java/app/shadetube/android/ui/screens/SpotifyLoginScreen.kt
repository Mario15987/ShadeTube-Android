package app.shadetube.android.ui.screens

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.net.http.SslError
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.shadetube.android.BuildConfig
import app.shadetube.android.R
import app.shadetube.android.spotify.SpotifyAuth
import app.shadetube.android.spotify.SpotifySession
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

private const val SPOTIFY_LOGIN_URL =
    "https://accounts.spotify.com/en/login?continue=https%3A%2F%2Fopen.spotify.com%2F"

private val VERSION_UA_REGEX = Regex("""\bVersion/\d+\.\d+\s*""")

private class LoginWebViewHolder {
    var webView: WebView? = null
    var readyForCapture: Boolean = false
    var destroyed: Boolean = false
    var lastSubresourceError: String? = null
    var lastConsoleError: String? = null

    fun resetAndLoad(onStartLoad: () -> Unit) {
        val wv = webView ?: return
        readyForCapture = false
        lastSubresourceError = null
        lastConsoleError = null

        val triggered = AtomicBoolean(false)
        fun beginLoad() {
            if (!triggered.compareAndSet(false, true)) return
            wv.post {
                if (!destroyed && webView === wv) {
                    readyForCapture = true
                    onStartLoad()
                    wv.onResume()
                    wv.resumeTimers()
                    wv.loadUrl(SPOTIFY_LOGIN_URL)
                }
            }
        }

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        // Wait for WebView attach & cookie cleanup, with a safety fallback in case removeAllCookies stalls
        wv.post {
            if (destroyed || webView !== wv) return@post
            cm.removeAllCookies {
                cm.flush()
                beginLoad()
            }
            wv.postDelayed({ beginLoad() }, 1_200L)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpotifyLoginScreen(
    spotifySession: SpotifySession,
    onSuccess: () -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val webHolder = remember { LoginWebViewHolder() }

    var tabIndex by remember { mutableIntStateOf(0) }
    var cookieInput by remember { mutableStateOf("") }
    var verifying by remember { mutableStateOf(false) }
    var completed by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var lastCapturedSpDc by remember { mutableStateOf<String?>(null) }
    var rejectedSpDcs by remember { mutableStateOf<Set<String>>(emptySet()) }

    var pageProgress by remember { mutableIntStateOf(0) }
    var isPageLoading by remember { mutableStateOf(true) }
    var currentHost by remember { mutableStateOf("accounts.spotify.com") }
    var pageStartedOnce by remember { mutableStateOf(false) }
    var canGoBack by remember { mutableStateOf(false) }

    val blankPageHint = stringResource(R.string.login_error_blank_page)

    fun submitSpDc(rawCookie: String, fromWebView: Boolean) {
        if (verifying || completed) return
        scope.launch {
            verifying = true
            error = null
            spotifySession.signInWithSpDc(rawCookie)
                .onSuccess {
                    completed = true
                    onSuccess()
                }
                .onFailure { err ->
                    if (fromWebView) {
                        lastCapturedSpDc = rawCookie
                        rejectedSpDcs = rejectedSpDcs + rawCookie
                    }
                    error = err.message ?: "Sign-in failed"
                }
            verifying = false
        }
    }

    BackHandler(enabled = tabIndex == 0 && !verifying && canGoBack) {
        val wv = webHolder.webView
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
            canGoBack = wv.canGoBack()
        } else {
            onBack()
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(
                WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
            ),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            TopAppBar(
                title = { Text(stringResource(R.string.login_title)) },
                windowInsets = WindowInsets(0, 0, 0, 0),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null)
                    }
                },
                actions = {
                    if (tabIndex == 0 && !verifying) {
                        IconButton(
                            onClick = {
                                error = null
                                lastCapturedSpDc = null
                                rejectedSpDcs = emptySet()
                                pageProgress = 0
                                isPageLoading = true
                                pageStartedOnce = false
                                currentHost = "accounts.spotify.com"
                                webHolder.resetAndLoad {
                                    isPageLoading = true
                                }
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = stringResource(R.string.login_reload),
                            )
                        }
                    }
                },
            )

            SecondaryTabRow(selectedTabIndex = tabIndex) {
                Tab(
                    selected = tabIndex == 0,
                    onClick = { tabIndex = 0 },
                    text = { Text(stringResource(R.string.login_tab_web)) },
                )
                Tab(
                    selected = tabIndex == 1,
                    onClick = { tabIndex = 1 },
                    text = { Text(stringResource(R.string.login_tab_cookie)) },
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                if (tabIndex == 0) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Text(
                            text = stringResource(R.string.login_web_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )

                        // Live WebView status bar so it is never a silent blank screen
                        if (isPageLoading) {
                            val statusText = when {
                                !pageStartedOnce -> stringResource(R.string.login_status_preparing)
                                pageProgress <= 0 -> stringResource(R.string.login_status_connecting, currentHost)
                                else -> stringResource(R.string.login_status_loading, currentHost, pageProgress)
                            }
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                            )
                            if (pageProgress in 1..99) {
                                LinearProgressIndicator(
                                    progress = { pageProgress / 100f },
                                    modifier = Modifier.fillMaxWidth(),
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth(),
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }

                        if (error != null) {
                            Surface(
                                color = MaterialTheme.colorScheme.error.copy(alpha = 0.14f),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 4.dp),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = error.orEmpty(),
                                        color = MaterialTheme.colorScheme.error,
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.weight(1f),
                                    )
                                    val retryCookie = lastCapturedSpDc
                                    if (retryCookie != null) {
                                        TextButton(
                                            onClick = { submitSpDc(retryCookie, fromWebView = true) },
                                        ) {
                                            Text(stringResource(R.string.login_retry_verify))
                                        }
                                    }
                                }
                            }
                        }

                        SpotifyAuthWebView(
                            holder = webHolder,
                            blankPageHint = blankPageHint,
                            onSpDcCaptured = { spDc ->
                                if (!verifying && !completed && spDc !in rejectedSpDcs) {
                                    submitSpDc(spDc, fromWebView = true)
                                }
                            },
                            onProgressChanged = { progress ->
                                pageProgress = progress
                                if (progress >= 100) {
                                    isPageLoading = false
                                }
                            },
                            onPageLoadingChanged = { loading, host ->
                                isPageLoading = loading
                                if (loading) pageStartedOnce = true
                                if (!host.isNullOrBlank()) currentHost = host
                            },
                            onWebError = { msg ->
                                error = msg
                            },
                            onCanGoBackChanged = { canGoBack = it },
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(20.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.login_cookie_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(16.dp))
                        OutlinedTextField(
                            value = cookieInput,
                            onValueChange = { cookieInput = it },
                            label = { Text(stringResource(R.string.login_cookie_label)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (error != null) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = error.orEmpty(),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Spacer(Modifier.height(16.dp))
                        Button(
                            onClick = { submitSpDc(cookieInput, fromWebView = false) },
                            enabled = cookieInput.isNotBlank() && !verifying,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.login_verify_btn))
                        }
                    }
                }

                if (verifying) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background.copy(alpha = 0.94f),
                    ) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.padding(24.dp),
                            ) {
                                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.height(14.dp))
                                Text(
                                    text = stringResource(R.string.login_verifying),
                                    style = MaterialTheme.typography.titleMedium,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun SpotifyAuthWebView(
    holder: LoginWebViewHolder,
    blankPageHint: String,
    onSpDcCaptured: (String) -> Unit,
    onProgressChanged: (Int) -> Unit,
    onPageLoadingChanged: (Boolean, String?) -> Unit,
    onWebError: (String) -> Unit,
    onCanGoBackChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestOnCaptured by rememberUpdatedState(onSpDcCaptured)
    val latestOnProgress by rememberUpdatedState(onProgressChanged)
    val latestOnLoading by rememberUpdatedState(onPageLoadingChanged)
    val latestOnWebError by rememberUpdatedState(onWebError)
    val latestOnCanGoBack by rememberUpdatedState(onCanGoBackChanged)
    val latestBlankHint by rememberUpdatedState(blankPageHint)

    DisposableEffect(holder) {
        holder.destroyed = false
        onDispose {
            holder.destroyed = true
            holder.readyForCapture = false
            holder.webView?.apply {
                stopLoading()
                webViewClient = WebViewClient()
                webChromeClient = null
                onPause()
                destroy()
            }
            holder.webView = null
        }
    }

    // Gentle fallback poll for SPA / fetch-based sign-ins that set sp_dc without full navigation
    LaunchedEffect(holder) {
        val cookieManager = CookieManager.getInstance()
        while (true) {
            delay(1_000L)
            if (holder.readyForCapture && !holder.destroyed) {
                val spDc = readSpDcCookie(cookieManager)
                if (spDc.isNotEmpty()) {
                    latestOnCaptured(spDc)
                }
            }
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            if (BuildConfig.DEBUG) {
                WebView.setWebContentsDebuggingEnabled(true)
            }
            val webCtx = context.findActivity() ?: context
            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)

            val container = FrameLayout(webCtx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                setBackgroundColor(AndroidColor.parseColor("#121212"))
            }

            val webView = WebView(webCtx).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                clipToOutline = true
                setBackgroundColor(AndroidColor.parseColor("#121212"))
                cookieManager.setAcceptThirdPartyCookies(this, true)

                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.useWideViewPort = true
                settings.loadWithOverviewMode = true
                settings.loadsImagesAutomatically = true
                settings.javaScriptCanOpenWindowsAutomatically = true
                settings.setSupportMultipleWindows(false)
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                settings.cacheMode = WebSettings.LOAD_DEFAULT
                settings.mediaPlaybackRequiresUserGesture = false
                settings.userAgentString = cleanWebViewUserAgent(settings.userAgentString)

                webChromeClient = object : WebChromeClient() {
                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                        latestOnProgress(newProgress)
                    }

                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                        if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                            holder.lastConsoleError = consoleMessage.message()
                        }
                        return super.onConsoleMessage(consoleMessage)
                    }
                }

                webViewClient = object : WebViewClient() {
                    private fun checkNow() {
                        if (!holder.readyForCapture || holder.destroyed) return
                        val spDc = readSpDcCookie(cookieManager)
                        if (spDc.isNotEmpty()) {
                            latestOnCaptured(spDc)
                        }
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): Boolean {
                        val scheme = request?.url?.scheme?.lowercase(java.util.Locale.ROOT).orEmpty()
                        if (scheme != "http" && scheme != "https") {
                            // Prevent official Spotify app / Play Store intents from hijacking login
                            checkNow()
                            return true
                        }
                        return false
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        latestOnLoading(true, hostOf(url))
                        latestOnCanGoBack(view?.canGoBack() == true)
                        checkNow()
                    }

                    override fun onPageCommitVisible(view: WebView?, url: String?) {
                        super.onPageCommitVisible(view, url)
                        // Force surface redraw on Compose AndroidView (Samsung / Android 15)
                        view?.requestLayout()
                        view?.invalidate()
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        latestOnLoading(false, hostOf(url))
                        latestOnCanGoBack(view?.canGoBack() == true)
                        cookieManager.flush()
                        view?.requestLayout()
                        view?.invalidate()
                        checkNow()

                        // Detect blank React shell after 3s and surface any underlying error
                        val finishedUrl = url
                        view?.postDelayed({
                            if (holder.destroyed || holder.webView !== view) return@postDelayed
                            if (view.url != finishedUrl) return@postDelayed
                            view.evaluateJavascript(
                                "(function(){var b=document.body;return b?(b.innerText||'').trim().length:-1;})()",
                            ) { result ->
                                val len = result?.trim('"')?.toIntOrNull() ?: -1
                                if (len == 0 && !holder.destroyed) {
                                    val detail = holder.lastSubresourceError ?: holder.lastConsoleError
                                    val msg = if (!detail.isNullOrBlank()) {
                                        "$latestBlankHint ($detail)"
                                    } else {
                                        latestBlankHint
                                    }
                                    latestOnWebError(msg)
                                }
                            }
                        }, 3_000L)
                    }

                    override fun doUpdateVisitedHistory(
                        view: WebView?,
                        url: String?,
                        isReload: Boolean,
                    ) {
                        super.doUpdateVisitedHistory(view, url, isReload)
                        latestOnCanGoBack(view?.canGoBack() == true)
                        checkNow()
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?,
                    ) {
                        super.onReceivedError(view, request, error)
                        val desc = error?.description?.toString().orEmpty()
                        val code = error?.errorCode ?: 0
                        if (request?.isForMainFrame == true) {
                            latestOnLoading(false, hostOf(request.url?.toString()))
                            latestOnWebError("WebView error ($code): $desc")
                        } else if (holder.lastSubresourceError == null && desc.isNotBlank()) {
                            val host = request?.url?.host.orEmpty()
                            if (host.contains("spotify") || host.contains("scdn.co")) {
                                holder.lastSubresourceError = "$host: $desc"
                            }
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?,
                    ) {
                        super.onReceivedHttpError(view, request, errorResponse)
                        val status = errorResponse?.statusCode ?: return
                        if (request?.isForMainFrame == true && status >= 400) {
                            latestOnLoading(false, hostOf(request.url?.toString()))
                            latestOnWebError("Spotify HTTP $status (${hostOf(request.url?.toString()) ?: ""})")
                        } else if (status >= 400 && holder.lastSubresourceError == null) {
                            val host = request?.url?.host.orEmpty()
                            if (host.contains("spotify") || host.contains("scdn.co")) {
                                holder.lastSubresourceError = "$host HTTP $status"
                            }
                        }
                    }

                    override fun onReceivedSslError(
                        view: WebView?,
                        handler: SslErrorHandler?,
                        error: SslError?,
                    ) {
                        handler?.cancel()
                        latestOnLoading(false, hostOf(error?.url))
                        latestOnWebError("SSL error (${error?.primaryError ?: -1}) on ${hostOf(error?.url) ?: "Spotify"}")
                    }

                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: RenderProcessGoneDetail?,
                    ): Boolean {
                        latestOnLoading(false, null)
                        latestOnWebError("WebView renderer crashed — tap reload")
                        return true
                    }
                }
            }

            container.addView(webView)
            holder.destroyed = false
            holder.webView = webView
            holder.resetAndLoad {
                latestOnLoading(true, "accounts.spotify.com")
            }
            container
        },
    )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private fun hostOf(url: String?): String? =
    runCatching { Uri.parse(url.orEmpty()).host }.getOrNull()?.takeIf { it.isNotBlank() }

private fun cleanWebViewUserAgent(ua: String): String =
    ua.replace("; wv", "").replace(VERSION_UA_REGEX, "")

private fun readSpDcCookie(cookieManager: CookieManager): String {
    for (url in listOf("https://open.spotify.com", "https://accounts.spotify.com")) {
        val header = cookieManager.getCookie(url).orEmpty()
        if (header.isEmpty()) continue
        val spDc = SpotifyAuth.extractCookie(header, "sp_dc")
        if (spDc.isNotEmpty()) return spDc
    }
    return ""
}
