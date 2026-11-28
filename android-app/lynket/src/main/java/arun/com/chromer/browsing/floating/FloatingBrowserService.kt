/*
 * Lynket
 * Termux:Float-style multi-window browser overlay.
 */
package arun.com.chromer.browsing.floating

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.ContentValues
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.provider.Settings
import android.view.ActionMode
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.URLUtil
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import arun.com.chromer.R
import arun.com.chromer.browsing.webview.WebViewConfigurator
import arun.com.chromer.settings.Preferences
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class FloatingBrowserService : Service() {

  companion object {
    private const val ACTION_OPEN = "arun.com.chromer.action.FLOATING_BROWSER_OPEN"
    private const val EXTRA_URL = "floating_browser_url"
    private const val CHANNEL_ID = "lynket_floating_browser"
    private const val NOTIFICATION_ID = 4242
    private const val PREFS = "floating_browser_window"
    private const val BUBBLE_SIZE_DP = 64
    private val nextWindowId = AtomicLong(1L)
    private val nextFileChooserId = AtomicLong(1L)
    private val nextDownloadId = AtomicLong(1L)
    private val fileChooserCallbacks = ConcurrentHashMap<Long, ValueCallback<Array<Uri>>>()
    @Volatile private var activeService: FloatingBrowserService? = null

    internal fun deliverFileChooserResult(requestId: Long, uris: Array<Uri>?) {
      fileChooserCallbacks.remove(requestId)?.onReceiveValue(uris)
    }

    internal fun cancelFileChooser(requestId: Long) {
      fileChooserCallbacks.remove(requestId)?.onReceiveValue(null)
    }

    internal fun setSystemPickerVisible(visible: Boolean) {
      activeService?.setSystemPickerVisibleInternal(visible)
    }

    @JvmStatic
    fun open(context: Context, url: String) {
      val intent = Intent(context, FloatingBrowserService::class.java).apply {
        action = ACTION_OPEN
        putExtra(EXTRA_URL, url)
      }
      ContextCompat.startForegroundService(context, intent)
    }
  }

  private lateinit var windowManager: WindowManager
  private val windows = LinkedHashMap<Long, FloatingWindow>()
  private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
  private val density by lazy { resources.displayMetrics.density }
  private val defaultPreferences by lazy {
    Preferences.get(this).getDefaultSharedPreferences()
  }
  private data class OverlayPickerState(val flags: Int, val alpha: Float)
  private data class DownloadSink(
    val output: OutputStream,
    val mediaStoreUri: Uri?
  )
  private val pickerOverlayStates = LinkedHashMap<Long, OverlayPickerState>()
  private val downloadSinks = ConcurrentHashMap<Long, DownloadSink>()
  private val chatGptAuthHeaders = ConcurrentHashMap<String, String>()
  private val downloadExecutor = Executors.newSingleThreadExecutor()

  private val preferenceListener =
    SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
      if (key == Preferences.FLOATING_BROWSER_ZOOM) {
        windows.values.forEach { applyConfiguredZoom(it.webView, injectCss = true) }
      }
    }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    activeService = this
    startForeground(NOTIFICATION_ID, buildNotification())
    windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    defaultPreferences.registerOnSharedPreferenceChangeListener(preferenceListener)

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
      try {
        startActivity(
          Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
          ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
      } catch (error: Exception) {
        Timber.e(error, "Unable to open overlay permission settings")
      }
      stopSelf()
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    startForeground(NOTIFICATION_ID, buildNotification())
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
      stopSelf()
      return START_NOT_STICKY
    }

    if (intent?.action == ACTION_OPEN) {
      intent.getStringExtra(EXTRA_URL)
        ?.takeIf { it.isNotBlank() }
        ?.let(::createWindow)
    }
    return START_STICKY
  }

  override fun onDestroy() {
    if (activeService === this) activeService = null
    defaultPreferences.unregisterOnSharedPreferenceChangeListener(preferenceListener)
    windows.values.toList().forEach { destroyWindow(it, stopWhenEmpty = false) }
    windows.clear()
    downloadExecutor.shutdownNow()
    downloadSinks.entries.toList().forEach { (id, sink) ->
      try { sink.output.close() } catch (_: Exception) {}
      sink.mediaStoreUri?.let { uri ->
        try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
      }
      downloadSinks.remove(id)
    }
    super.onDestroy()
  }

  private fun setSystemPickerVisibleInternal(visible: Boolean) {
    if (visible) {
      if (pickerOverlayStates.isNotEmpty()) return
      windows.values.forEach { session ->
        pickerOverlayStates[session.id] =
          OverlayPickerState(session.params.flags, session.root.alpha)
        session.params.flags = session.params.flags or
          WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
          WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        session.root.alpha = min(session.root.alpha, 0.12f)
        try {
          windowManager.updateViewLayout(session.root, session.params)
        } catch (error: Exception) {
          Timber.w(error, "Unable to suspend floating window for system picker")
        }
      }
    } else {
      if (pickerOverlayStates.isEmpty()) return
      windows.values.forEach { session ->
        val saved = pickerOverlayStates[session.id] ?: return@forEach
        session.params.flags = saved.flags
        session.root.alpha = saved.alpha
        try {
          windowManager.updateViewLayout(session.root, session.params)
        } catch (error: Exception) {
          Timber.w(error, "Unable to restore floating window after system picker")
        }
      }
      pickerOverlayStates.clear()
    }
  }

  private fun buildNotification(): Notification {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      manager.createNotificationChannel(
        NotificationChannel(
          CHANNEL_ID,
          "Floating browser",
          NotificationManager.IMPORTANCE_LOW
        )
      )
    }
    val count = windows.size
    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(R.drawable.ic_chromer_notification)
      .setContentTitle("Lynket Float")
      .setContentText(
        if (count <= 1) "Floating browser is active"
        else "$count floating browser windows are active"
      )
      .setOngoing(true)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .build()
  }

  private class SelectionAwareWebView(context: Context) : WebView(context) {
    var selectionActionModeActive: Boolean = false
      private set

    override fun startActionMode(callback: ActionMode.Callback?): ActionMode? {
      return startSelectionActionMode(callback) { super.startActionMode(it) }
    }

    override fun startActionMode(callback: ActionMode.Callback?, type: Int): ActionMode? {
      return startSelectionActionMode(callback) { super.startActionMode(it, type) }
    }

    private fun startSelectionActionMode(
      callback: ActionMode.Callback?,
      starter: (ActionMode.Callback?) -> ActionMode?
    ): ActionMode? {
      if (callback == null) return starter(null)
      selectionActionModeActive = true
      val wrapped = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode?, menu: android.view.Menu?): Boolean =
          callback.onCreateActionMode(mode, menu)

        override fun onPrepareActionMode(mode: ActionMode?, menu: android.view.Menu?): Boolean =
          callback.onPrepareActionMode(mode, menu)

        override fun onActionItemClicked(mode: ActionMode?, item: android.view.MenuItem?): Boolean =
          callback.onActionItemClicked(mode, item)

        override fun onDestroyActionMode(mode: ActionMode?) {
          selectionActionModeActive = false
          callback.onDestroyActionMode(mode)
        }
      }
      val mode = starter(wrapped)
      if (mode == null) selectionActionModeActive = false
      return mode
    }
  }

  private data class FloatingWindow(
    val id: Long,
    val root: LinearLayout,
    val titleBar: View,
    val resizeBar: View,
    val titleView: TextView,
    var webView: WebView,
    val params: WindowManager.LayoutParams,
    var currentUrl: String,
    var minimized: Boolean = false,
    var expandedX: Int = 0,
    var expandedY: Int = 0,
    var expandedWidth: Int = 0,
    var expandedHeight: Int = 0
  )

  @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
  private fun createWindow(url: String) {
    val displayWidth = resources.displayMetrics.widthPixels
    val displayHeight = resources.displayMetrics.heightPixels
    val minWidth = dp(240)
    val minHeight = dp(280)
    val defaultWidth = (displayWidth * 0.86f).toInt()
    val defaultHeight = (displayHeight * 0.56f).toInt()

    val id = nextWindowId.getAndIncrement()
    val offset = ((windows.size % 5) * dp(28))
    val width = prefs.getInt("width", defaultWidth).coerceIn(minWidth, displayWidth)
    val height = prefs.getInt("height", defaultHeight).coerceIn(minHeight, displayHeight)
    val x = (prefs.getInt("x", dp(16)) + offset).coerceIn(0, max(0, displayWidth - width))
    val y = (prefs.getInt("y", dp(72)) + offset).coerceIn(0, max(0, displayHeight - height))

    val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
      @Suppress("DEPRECATION")
      WindowManager.LayoutParams.TYPE_PHONE
    }

    val params = WindowManager.LayoutParams(
      width,
      height,
      type,
      WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
        WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
      PixelFormat.RGBA_8888
    ).apply {
      gravity = Gravity.TOP or Gravity.START
      this.x = x
      this.y = y
      softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
    }

    val container = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setBackgroundColor(Color.rgb(24, 24, 24))
      elevation = dp(8).toFloat()
    }

    val titleBar = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(8), 0, dp(4), 0)
      setBackgroundColor(Color.rgb(32, 33, 36))
    }

    val providerLabel = currentWebViewProviderLabel()
    val title = TextView(this).apply {
      text = providerLabel
      setTextColor(Color.WHITE)
      textSize = 12f
      maxLines = 1
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(4), 0, dp(8), 0)
    }
    titleBar.addView(title, LinearLayout.LayoutParams(0, dp(44), 1f))

    var session: FloatingWindow? = null

    fun control(label: String, action: () -> Unit): Button = Button(this).apply {
      text = label
      textSize = 14f
      setMinWidth(0)
      setMinimumWidth(0)
      setPadding(0, 0, 0, 0)
      setOnClickListener { action() }
    }

    val back = control("‹") {
      session?.webView?.let { if (it.canGoBack()) it.goBack() }
    }
    val reload = control("↻") {
      session?.webView?.reload()
    }
    val minimize = control("—") {
      session?.let(::minimizeToLiveBubble)
    }
    val close = control("×") {
      session?.let(::destroyWindow)
    }
    titleBar.addView(back, LinearLayout.LayoutParams(dp(42), dp(44)))
    titleBar.addView(reload, LinearLayout.LayoutParams(dp(42), dp(44)))
    titleBar.addView(minimize, LinearLayout.LayoutParams(dp(42), dp(44)))
    titleBar.addView(close, LinearLayout.LayoutParams(dp(42), dp(44)))
    container.addView(
      titleBar,
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44))
    )

    val browser = createWebView(
      onTitle = { pageTitle ->
        val current = session
        if (current != null && !pageTitle.isNullOrBlank()) {
          current.titleView.text = pageTitle
        }
      },
      onRendererGone = { deadView, deadUrl ->
        session?.let { replaceDeadWebView(it, deadView, deadUrl) }
      }
    )
    container.addView(
      browser,
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
    )

    val resizeBar = LinearLayout(this).apply {
      gravity = Gravity.END or Gravity.CENTER_VERTICAL
      setBackgroundColor(Color.rgb(32, 33, 36))
    }
    val resizeHint = TextView(this).apply {
      text = "↘"
      textSize = 22f
      setTextColor(Color.LTGRAY)
      gravity = Gravity.CENTER
    }
    resizeBar.addView(resizeHint, LinearLayout.LayoutParams(dp(48), dp(34)))
    container.addView(
      resizeBar,
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(34))
    )

    val createdSession = FloatingWindow(
      id = id,
      root = container,
      titleBar = titleBar,
      resizeBar = resizeBar,
      titleView = title,
      webView = browser,
      params = params,
      currentUrl = url,
      expandedX = x,
      expandedY = y,
      expandedWidth = width,
      expandedHeight = height
    )

    session = createdSession
    installDragHandler(createdSession, title)
    installResizeHandler(createdSession, resizeHint, minWidth, minHeight)
    installExpandedInteraction(createdSession)
    installOutsideFocusRelease(createdSession)

    try {
      windowManager.addView(container, params)
      windows[id] = createdSession
      browser.loadUrl(url)
      updateNotification()
    } catch (error: Exception) {
      Timber.e(error, "Unable to attach floating browser window")
      browser.destroy()
      if (windows.isEmpty()) stopSelf()
    }
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun createWebView(
    onTitle: (String?) -> Unit,
    onRendererGone: (WebView?, String?) -> Unit
  ): WebView {
    return SelectionAwareWebView(this).apply {
      setBackgroundColor(Color.rgb(18, 18, 18))
      WebViewConfigurator.configure(settings)
      settings.mediaPlaybackRequiresUserGesture = false
      settings.useWideViewPort = true
      settings.loadWithOverviewMode = false
      settings.setSupportZoom(true)
      settings.builtInZoomControls = true
      settings.displayZoomControls = false
      applyConfiguredZoom(this, injectCss = false)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
      }

      CookieManager.getInstance().setAcceptCookie(true)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
      }

      webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(
          view: WebView?,
          request: WebResourceRequest?
        ): Boolean = handleNavigation(request?.url)

        @Suppress("DEPRECATION")
        override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
          return handleNavigation(url?.let(Uri::parse))
        }

        override fun shouldInterceptRequest(
          view: WebView?,
          request: WebResourceRequest?
        ): WebResourceResponse? {
          request?.let(::captureChatGptRequestHeaders)
          return super.shouldInterceptRequest(view, request)
        }

        override fun onPageFinished(view: WebView?, url: String?) {
          super.onPageFinished(view, url)
          view?.let {
            applyConfiguredZoom(it, injectCss = true)
            installBlobDownloadInterceptor(it)
          }
          url?.let { finished ->
            windows.values.firstOrNull { it.webView === view }?.currentUrl = finished
          }
        }

        override fun onRenderProcessGone(
          view: WebView?,
          detail: RenderProcessGoneDetail?
        ): Boolean {
          Timber.e(
            "Floating WebView renderer gone; didCrash=%s priority=%s",
            detail?.didCrash(),
            detail?.rendererPriorityAtExit()
          )
          onRendererGone(view, view?.url)
          return true
        }
      }

      webChromeClient = object : WebChromeClient() {
        override fun onReceivedTitle(view: WebView?, title: String?) {
          super.onReceivedTitle(view, title)
          onTitle(title)
        }

        override fun onShowFileChooser(
          webView: WebView?,
          filePathCallback: ValueCallback<Array<Uri>>?,
          fileChooserParams: FileChooserParams?
        ): Boolean {
          if (filePathCallback == null || fileChooserParams == null) return false
          val requestId = nextFileChooserId.getAndIncrement()
          fileChooserCallbacks.put(requestId, filePathCallback)?.onReceiveValue(null)

          return try {
            val acceptTypes = fileChooserParams.acceptTypes
              ?.filter { it.isNotBlank() }
              ?.toTypedArray()
              ?: emptyArray()
            startActivity(
              Intent(this@FloatingBrowserService, FloatingFileChooserActivity::class.java)
                .putExtra(FloatingFileChooserActivity.EXTRA_REQUEST_ID, requestId)
                .putExtra(FloatingFileChooserActivity.EXTRA_ACCEPT_TYPES, acceptTypes)
                .putExtra(
                  FloatingFileChooserActivity.EXTRA_ALLOW_MULTIPLE,
                  fileChooserParams.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                )
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
          } catch (error: Exception) {
            Timber.e(error, "Unable to launch file chooser")
            fileChooserCallbacks.remove(requestId)?.onReceiveValue(null)
            true
          }
        }
      }

      addJavascriptInterface(FloatingDownloadBridge(), "LynketDownloadBridge")
      setDownloadListener { downloadUrl, userAgent, contentDisposition, mimeType, _ ->
        handleDownload(this, downloadUrl, userAgent, contentDisposition, mimeType)
      }
    }
  }

  private fun installBlobDownloadInterceptor(webView: WebView) {
    webView.evaluateJavascript(
      """
      (function() {
        if (window.__lynketBlobDownloadInstalled) return true;
        window.__lynketBlobDownloadInstalled = true;

        const blobStore = new Map();
        const originalCreateObjectURL = URL.createObjectURL.bind(URL);
        const originalRevokeObjectURL = URL.revokeObjectURL.bind(URL);

        URL.createObjectURL = function(value) {
          const url = originalCreateObjectURL(value);
          try {
            if (value instanceof Blob) blobStore.set(url, value);
          } catch (_) {}
          return url;
        };

        URL.revokeObjectURL = function(url) {
          try { originalRevokeObjectURL(url); } finally {
            // Keep only the Blob object briefly. ChatGPT commonly revokes its object URL
            // immediately after anchor.click(); retaining the Blob avoids the native
            // DownloadListener race while still releasing memory shortly afterwards.
            setTimeout(function() { blobStore.delete(String(url)); }, 60000);
          }
        };

        function safeName(anchor) {
          const direct = (anchor && anchor.getAttribute('download')) || '';
          if (direct && direct.trim()) return direct.trim();
          const label = (anchor && (
            anchor.getAttribute('aria-label') ||
            anchor.getAttribute('title')
          )) || '';
          return label.trim() || 'download';
        }

        async function streamBlob(url, filename) {
          const id = Date.now() * 1000 + Math.floor(Math.random() * 1000);
          try {
            let blob = blobStore.get(url);
            if (!blob) {
              const response = await fetch(url);
              blob = await response.blob();
            }
            if (!blob || (!blob.size && !String(url).startsWith('data:'))) {
              throw new Error('empty-blob');
            }

            const bytes = new Uint8Array(await blob.arrayBuffer());
            const chunkSize = 65536;
            LynketDownloadBridge.begin(
              id,
              filename || 'download',
              blob.type || 'application/octet-stream'
            );
            for (let offset = 0; offset < bytes.length; offset += chunkSize) {
              const part = bytes.subarray(offset, Math.min(offset + chunkSize, bytes.length));
              let binary = '';
              for (let i = 0; i < part.length; i += 0x4000) {
                binary += String.fromCharCode.apply(
                  null,
                  part.subarray(i, Math.min(i + 0x4000, part.length))
                );
              }
              LynketDownloadBridge.chunk(id, btoa(binary));
            }
            LynketDownloadBridge.finish(id);
            blobStore.delete(url);
          } catch (error) {
            LynketDownloadBridge.fail(
              id,
              'preclick-blob: ' + String(error),
              '',
              '',
              '',
              'application/octet-stream'
            );
          }
        }

        function maybeHandle(anchor, event) {
          if (!anchor) return false;
          const raw = anchor.getAttribute('href') || anchor.href || '';
          if (!(raw.startsWith('blob:') || raw.startsWith('data:'))) return false;

          if (event) {
            event.preventDefault();
            event.stopImmediatePropagation();
          }
          streamBlob(raw, safeName(anchor));
          return true;
        }

        // User clicks: capture before ChatGPT can revoke the object URL.
        document.addEventListener('click', function(event) {
          const target = event.target;
          const anchor = target && target.closest ? target.closest('a') : null;
          maybeHandle(anchor, event);
        }, true);

        // Programmatic downloads: ChatGPT often creates a hidden <a>, calls click(),
        // then immediately URL.revokeObjectURL(). Intercept before that happens.
        const originalAnchorClick = HTMLAnchorElement.prototype.click;
        HTMLAnchorElement.prototype.click = function() {
          if (maybeHandle(this, null)) return;
          return originalAnchorClick.call(this);
        };

        return true;
      })();
      """.trimIndent(),
      null
    )
  }

  private fun captureChatGptRequestHeaders(request: WebResourceRequest) {
    val uri = request.url ?: return
    val host = uri.host?.lowercase() ?: return
    if (host != "chatgpt.com" || !uri.path.orEmpty().startsWith("/backend-api/")) return

    val allowed = setOf(
      "authorization",
      "oai-device-id",
      "oai-session-id",
      "oai-language",
      "oai-account-id",
      "chatgpt-account-id",
      "openai-organization",
      "openai-project",
      "oai-client-version",
      "oai-client-build-number"
    )
    request.requestHeaders.forEach { (name, value) ->
      if (allowed.contains(name.lowercase()) && value.isNotBlank()) {
        chatGptAuthHeaders[name] = value
      }
    }
  }

  private fun handleDownload(
    webView: WebView,
    url: String?,
    userAgent: String?,
    contentDisposition: String?,
    mimeType: String?
  ) {
    if (url.isNullOrBlank()) return
    val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
      .replace(Regex("[\\\\/:*?\"<>|]"), "_")
      .ifBlank { "download" }

    when {
      url.startsWith("blob:") || url.startsWith("data:") ->
        downloadBlobOrData(webView, url, fileName, mimeType)

      isChatGptUrl(url) -> {
        Toast.makeText(this, "Download started", Toast.LENGTH_SHORT).show()
        val capturedHeaders = HashMap(chatGptAuthHeaders)
        downloadExecutor.execute {
          try {
            val headers = ensureChatGptAuthHeaders(capturedHeaders)
            downloadChatGptFile(url, fileName, mimeType, headers)
            mainExecutor.execute {
              Toast.makeText(this, "Saved to Downloads", Toast.LENGTH_SHORT).show()
            }
          } catch (error: Exception) {
            Timber.e(error, "ChatGPT native download failed")
            val message = error.message?.take(80)?.replace('\n', ' ') ?: "unknown"
            mainExecutor.execute {
              Toast.makeText(
                this,
                "Download failed ($message)",
                Toast.LENGTH_LONG
              ).show()
            }
          }
        }
      }

      url.startsWith("http://") || url.startsWith("https://") ->
        enqueueHttpDownload(url, userAgent, contentDisposition, mimeType)

      else -> {
        Timber.w("Unsupported floating download URL: %s", url)
        Toast.makeText(this, "Unsupported download type", Toast.LENGTH_SHORT).show()
      }
    }
  }

  private fun isChatGptUrl(value: String): Boolean = try {
    Uri.parse(value).host?.equals("chatgpt.com", ignoreCase = true) == true
  } catch (_: Exception) {
    false
  }

  private data class ChatGptFileRecord(
    val id: String,
    val name: String?,
    val mime: String?
  )

  private fun ensureChatGptAuthHeaders(
    seed: Map<String, String>
  ): Map<String, String> {
    val headers = HashMap(seed)
    val hasAuthorization = headers.keys.any { it.equals("authorization", ignoreCase = true) }
    if (hasAuthorization) return headers

    try {
      val connection = (URL("https://chatgpt.com/api/auth/session").openConnection()
        as HttpURLConnection).apply {
        requestMethod = "GET"
        instanceFollowRedirects = true
        connectTimeout = 15000
        readTimeout = 30000
        useCaches = false
        setRequestProperty("Accept", "application/json")
        setRequestProperty(
          "User-Agent",
          android.webkit.WebSettings.getDefaultUserAgent(this@FloatingBrowserService)
        )
        CookieManager.getInstance().getCookie("https://chatgpt.com")?.let { cookie ->
          if (cookie.isNotBlank()) setRequestProperty("Cookie", cookie)
        }
      }
      try {
        if (connection.responseCode in 200..299) {
          val body = connection.inputStream.bufferedReader().use { it.readText() }
          val session = org.json.JSONObject(body)
          val token = session.optString("accessToken", session.optString("access_token", ""))
          if (token.isNotBlank()) {
            headers["Authorization"] = "Bearer $token"
            extractChatGptAccountId(token)?.let { accountId ->
              headers["chatgpt-account-id"] = accountId
            }
            chatGptAuthHeaders.putAll(headers)
          }
        }
      } finally {
        connection.disconnect()
      }
    } catch (error: Exception) {
      Timber.w(error, "Unable to hydrate ChatGPT auth from session")
    }

    return headers
  }

  private fun extractChatGptAccountId(token: String): String? {
    return try {
      val parts = token.split('.')
      if (parts.size < 2) return null
      val decoded = String(
        Base64.decode(
          parts[1],
          Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        ),
        Charsets.UTF_8
      )
      val payload = org.json.JSONObject(decoded)
      val auth = payload.optJSONObject("https://api.openai.com/auth") ?: return null
      val plan = auth.optString("chatgpt_plan_type", "")
      if (plan != "team" && plan != "enterprise" && plan != "business") return null
      auth.optString("chatgpt_account_id", "").takeIf { it.isNotBlank() }
    } catch (_: Exception) {
      null
    }
  }

  private fun downloadChatGptFile(
    initialUrl: String,
    fallbackName: String,
    fallbackMime: String?,
    authHeaders: Map<String, String>
  ) {
    val initialUri = Uri.parse(initialUrl)
    val context = parseInterpreterContext(initialUri)

    try {
      downloadResolvedHttp(
        initialUrl,
        fallbackName,
        fallbackMime,
        authHeaders,
        allowAuth = true
      )
      return
    } catch (error: HttpStatusException) {
      if (context == null || (error.status != 403 && error.status != 404)) throw error
      Timber.w(error, "Inline ChatGPT download failed; trying conversation file list")
    } catch (error: ResolverException) {
      if (context == null) throw error
      Timber.w(error, "Inline ChatGPT resolver failed; trying conversation file list")
    }

    val resolvedContext = context ?: throw ResolverException("missing-interpreter-context")
    val candidates = listConversationFiles(resolvedContext.conversationId, authHeaders)
    if (candidates.isEmpty()) {
      throw ResolverException("files-list-empty")
    }

    val wanted = resolvedContext.sandboxPath.substringAfterLast('/').ifBlank { fallbackName }
    val exact = candidates.filter { record ->
      record.name?.substringAfterLast('/')?.equals(wanted, ignoreCase = true) == true
    }
    val ordered = if (exact.isNotEmpty()) exact else candidates

    var lastError: Exception? = null
    for (record in ordered.take(40)) {
      val resolver = buildString {
        append("https://chatgpt.com/backend-api/files/download/")
        append(Uri.encode(record.id))
        append("?check_context_scopes_for_conversation_id=")
        append(Uri.encode(resolvedContext.conversationId))
        append("&download_intent=true")
      }
      try {
        downloadResolvedHttp(
          resolver,
          record.name?.substringAfterLast('/') ?: wanted,
          record.mime ?: fallbackMime,
          authHeaders,
          allowAuth = true
        )
        return
      } catch (error: Exception) {
        lastError = error
      }

      val conversationScoped = buildString {
        append("https://chatgpt.com/backend-api/files/download/")
        append(Uri.encode(record.id))
        append("?conversation_id=")
        append(Uri.encode(resolvedContext.conversationId))
        append("&inline=false&download_intent=true")
      }
      try {
        downloadResolvedHttp(
          conversationScoped,
          record.name?.substringAfterLast('/') ?: wanted,
          record.mime ?: fallbackMime,
          authHeaders,
          allowAuth = true
        )
        return
      } catch (error: Exception) {
        lastError = error
      }
    }

    throw lastError ?: ResolverException("file-id-resolution-failed")
  }

  private data class InterpreterContext(
    val conversationId: String,
    val sandboxPath: String
  )

  private fun parseInterpreterContext(uri: Uri): InterpreterContext? {
    val segments = uri.pathSegments ?: return null
    val conversationIndex = segments.indexOf("conversation")
    if (conversationIndex < 0 || conversationIndex + 2 >= segments.size) return null
    if (segments.getOrNull(conversationIndex + 2) != "interpreter") return null
    val conversationId = segments.getOrNull(conversationIndex + 1) ?: return null
    val sandboxPath = uri.getQueryParameter("sandbox_path") ?: ""
    return InterpreterContext(conversationId, sandboxPath)
  }

  private fun listConversationFiles(
    conversationId: String,
    authHeaders: Map<String, String>
  ): List<ChatGptFileRecord> {
    val results = LinkedHashMap<String, ChatGptFileRecord>()
    var cursor: String? = null
    var offset: Int? = null

    repeat(20) {
      val url = buildString {
        append("https://chatgpt.com/backend-api/conversations/")
        append(Uri.encode(conversationId))
        append("/files?limit=200")
        cursor?.let {
          append("&cursor=")
          append(Uri.encode(it))
        }
        offset?.let { append("&offset=$it") }
      }

      val response = httpGetBytes(url, authHeaders, sendAuth = true)
      if (response.status != 200) throw HttpStatusException(response.status, "files-list")
      val json = org.json.JSONTokener(String(response.bytes, Charsets.UTF_8)).nextValue()
      collectFileRecords(json, results)

      val root = json as? org.json.JSONObject ?: return@repeat
      val nextCursor = findJsonString(root, "next_cursor")
      val nextOffset = findJsonInt(root, "next_offset")
      val hasMore = findJsonBoolean(root, "has_more")
        ?: findJsonBoolean(root, "has_next_page")
        ?: false

      if (!hasMore && nextCursor == null && nextOffset == null) return results.values.toList()
      if (nextCursor != null && nextCursor != cursor) {
        cursor = nextCursor
        offset = null
      } else if (nextOffset != null && nextOffset != offset) {
        offset = nextOffset
        cursor = null
      } else {
        return results.values.toList()
      }
    }
    return results.values.toList()
  }

  private fun collectFileRecords(
    value: Any?,
    out: MutableMap<String, ChatGptFileRecord>
  ) {
    when (value) {
      is org.json.JSONObject -> {
        val id = sequenceOf("file_id", "id")
          .mapNotNull { key -> value.optString(key, null) }
          .firstOrNull { it.startsWith("file_") || it.startsWith("file-") }
        if (id != null && !out.containsKey(id)) {
          val name = sequenceOf("filename", "file_name", "name")
            .mapNotNull { key -> value.optString(key, null) }
            .firstOrNull { it.isNotBlank() }
          val mime = sequenceOf("mime_type", "mimetype", "mime")
            .mapNotNull { key -> value.optString(key, null) }
            .firstOrNull { it.isNotBlank() }
          out[id] = ChatGptFileRecord(id, name, mime)
        }
        val keys = value.keys()
        while (keys.hasNext()) collectFileRecords(value.opt(keys.next()), out)
      }
      is org.json.JSONArray -> {
        for (index in 0 until value.length()) collectFileRecords(value.opt(index), out)
      }
    }
  }

  private fun findJsonString(root: org.json.JSONObject, key: String): String? {
    if (root.has(key)) return root.optString(key, null)?.takeIf { it.isNotBlank() }
    val keys = root.keys()
    while (keys.hasNext()) {
      val value = root.opt(keys.next())
      if (value is org.json.JSONObject) {
        findJsonString(value, key)?.let { return it }
      }
    }
    return null
  }

  private fun findJsonInt(root: org.json.JSONObject, key: String): Int? {
    if (root.has(key)) {
      val value = root.opt(key)
      if (value is Number) return value.toInt()
    }
    val keys = root.keys()
    while (keys.hasNext()) {
      val value = root.opt(keys.next())
      if (value is org.json.JSONObject) {
        findJsonInt(value, key)?.let { return it }
      }
    }
    return null
  }

  private fun findJsonBoolean(root: org.json.JSONObject, key: String): Boolean? {
    if (root.has(key)) {
      val value = root.opt(key)
      if (value is Boolean) return value
    }
    val keys = root.keys()
    while (keys.hasNext()) {
      val value = root.opt(keys.next())
      if (value is org.json.JSONObject) {
        findJsonBoolean(value, key)?.let { return it }
      }
    }
    return null
  }

  private data class HttpBytes(
    val status: Int,
    val contentType: String?,
    val contentDisposition: String?,
    val bytes: ByteArray
  )

  private class HttpStatusException(val status: Int, stage: String) :
    Exception("HTTP-$status-$stage")

  private class ResolverException(stage: String) : Exception(stage)

  private fun httpGetBytes(
    value: String,
    headers: Map<String, String>,
    sendAuth: Boolean
  ): HttpBytes {
    val connection = (URL(value).openConnection() as HttpURLConnection).apply {
      requestMethod = "GET"
      instanceFollowRedirects = true
      connectTimeout = 20000
      readTimeout = 60000
      useCaches = false
      setRequestProperty("Accept", "*/*")
      setRequestProperty(
        "User-Agent",
        android.webkit.WebSettings.getDefaultUserAgent(this@FloatingBrowserService)
      )
      if (sendAuth) {
        headers.forEach { (name, headerValue) ->
          setRequestProperty(name, headerValue)
        }
        CookieManager.getInstance().getCookie(value)?.let { cookie ->
          if (cookie.isNotBlank()) setRequestProperty("Cookie", cookie)
        }
      }
    }
    return try {
      val status = connection.responseCode
      val stream = if (status in 200..299) connection.inputStream else connection.errorStream
      HttpBytes(
        status = status,
        contentType = connection.contentType,
        contentDisposition = connection.getHeaderField("Content-Disposition"),
        bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
      )
    } finally {
      connection.disconnect()
    }
  }

  private fun downloadResolvedHttp(
    value: String,
    fallbackName: String,
    fallbackMime: String?,
    authHeaders: Map<String, String>,
    allowAuth: Boolean,
    depth: Int = 0
  ) {
    if (depth > 8) throw ResolverException("too-many-download-hops")
    val uri = Uri.parse(value)
    val internal = uri.host?.equals("chatgpt.com", ignoreCase = true) == true
    val connection = (URL(value).openConnection() as HttpURLConnection).apply {
      requestMethod = "GET"
      instanceFollowRedirects = true
      connectTimeout = 20000
      readTimeout = 120000
      useCaches = false
      setRequestProperty("Accept", "*/*")
      setRequestProperty(
        "User-Agent",
        android.webkit.WebSettings.getDefaultUserAgent(this@FloatingBrowserService)
      )
      if (internal && allowAuth) {
        setRequestProperty("Referer", "https://chatgpt.com/")
        authHeaders.forEach { (name, headerValue) ->
          setRequestProperty(name, headerValue)
        }
        CookieManager.getInstance().getCookie(value)?.let { cookie ->
          if (cookie.isNotBlank()) setRequestProperty("Cookie", cookie)
        }
      }
    }

    try {
      val status = connection.responseCode
      if (status !in 200..299) throw HttpStatusException(status, "download")

      val contentType = connection.contentType.orEmpty()
      val disposition = connection.getHeaderField("Content-Disposition")
      val likelyJson = contentType.contains("json", ignoreCase = true)

      if (likelyJson) {
        val text = connection.inputStream.bufferedReader().use { it.readText() }
        val json = try {
          org.json.JSONObject(text)
        } catch (_: Exception) {
          throw ResolverException("invalid-resolver-json")
        }
        val next = sequenceOf("download_url", "downloadUrl", "signed_url", "url")
          .mapNotNull { key -> json.optString(key, null) }
          .firstOrNull { it.isNotBlank() }
        if (next != null) {
          val nextName = json.optString("file_name", fallbackName).substringAfterLast('/')
          downloadResolvedHttp(
            next,
            nextName.ifBlank { fallbackName },
            fallbackMime,
            authHeaders,
            allowAuth = false,
            depth = depth + 1
          )
          return
        }
        val detail = json.optString("detail", json.optString("error_code", "resolver-error"))
        throw ResolverException(detail.take(80))
      }

      val resolvedName = URLUtil.guessFileName(value, disposition, contentType)
        .takeIf { it.isNotBlank() }
        ?: fallbackName
      val resolvedMime = contentType.substringBefore(';').takeIf { it.isNotBlank() }
        ?: fallbackMime
        ?: "application/octet-stream"
      val sink = openDownloadSink(resolvedName, resolvedMime)
      try {
        connection.inputStream.use { input ->
          val buffer = ByteArray(64 * 1024)
          while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            sink.output.write(buffer, 0, count)
          }
        }
        sink.output.flush()
        sink.output.close()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          sink.mediaStoreUri?.let { mediaUri ->
            val values = ContentValues().apply {
              put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            contentResolver.update(mediaUri, values, null, null)
          }
        }
      } catch (error: Exception) {
        try { sink.output.close() } catch (_: Exception) {}
        sink.mediaStoreUri?.let { mediaUri ->
          try { contentResolver.delete(mediaUri, null, null) } catch (_: Exception) {}
        }
        throw error
      }
    } finally {
      connection.disconnect()
    }
  }

  private fun downloadBlobOrData(
    webView: WebView,
    url: String,
    fileName: String,
    mimeType: String?
  ) {
    val downloadId = nextDownloadId.getAndIncrement()
    val jsUrl = org.json.JSONObject.quote(url)
    val jsName = org.json.JSONObject.quote(fileName)
    val jsMime = org.json.JSONObject.quote(mimeType ?: "application/octet-stream")
    webView.evaluateJavascript(
      """
      (async function() {
        const id = $downloadId;
        try {
          const response = await fetch($jsUrl, { credentials: 'include' });
          if (!response.ok && !$jsUrl.startsWith('blob:') && !$jsUrl.startsWith('data:')) {
            throw new Error('HTTP ' + response.status);
          }
          const blob = await response.blob();
          const bytes = new Uint8Array(await blob.arrayBuffer());
          const chunkSize = 65536;
          LynketDownloadBridge.begin(id, $jsName, blob.type || $jsMime);
          for (let offset = 0; offset < bytes.length; offset += chunkSize) {
            const part = bytes.subarray(offset, Math.min(offset + chunkSize, bytes.length));
            let binary = '';
            for (let i = 0; i < part.length; i += 0x4000) {
              binary += String.fromCharCode.apply(
                null,
                part.subarray(i, Math.min(i + 0x4000, part.length))
              );
            }
            LynketDownloadBridge.chunk(id, btoa(binary));
          }
          LynketDownloadBridge.finish(id);
        } catch (e) {
          LynketDownloadBridge.fail(id, String(e), "", "", "", $jsMime);
        }
      })();
      """.trimIndent(),
      null
    )
  }

  private fun enqueueHttpDownload(
    url: String,
    userAgent: String?,
    contentDisposition: String?,
    mimeType: String?
  ) {
    try {
      val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
      val request = DownloadManager.Request(Uri.parse(url)).apply {
        setTitle(fileName)
        setDescription("Downloading from Lynket Float")
        setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
        if (!mimeType.isNullOrBlank()) setMimeType(mimeType)
        if (!userAgent.isNullOrBlank()) addRequestHeader("User-Agent", userAgent)
        CookieManager.getInstance().getCookie(url)?.let { cookie ->
          if (cookie.isNotBlank()) addRequestHeader("Cookie", cookie)
        }
        setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
      }
      val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
      manager.enqueue(request)
      Toast.makeText(this, "Download started", Toast.LENGTH_SHORT).show()
    } catch (error: Exception) {
      Timber.e(error, "Floating browser HTTP fallback download failed")
      Toast.makeText(this, "Download failed", Toast.LENGTH_SHORT).show()
    }
  }

  private inner class FloatingDownloadBridge {
    @JavascriptInterface
    fun begin(downloadId: Long, fileName: String?, mimeType: String?) {
      try {
        downloadSinks.remove(downloadId)?.let { stale ->
          try { stale.output.close() } catch (_: Exception) {}
          stale.mediaStoreUri?.let { contentResolver.delete(it, null, null) }
        }
        val safeName = (fileName ?: "download")
          .replace(Regex("[\\\\/:*?\"<>|]"), "_")
          .ifBlank { "download" }
        val resolvedMime = mimeType?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
        downloadSinks[downloadId] = openDownloadSink(safeName, resolvedMime)
      } catch (error: Exception) {
        Timber.e(error, "Unable to begin floating download")
      }
    }

    @JavascriptInterface
    fun chunk(downloadId: Long, base64Chunk: String?) {
      if (base64Chunk.isNullOrEmpty()) return
      val sink = downloadSinks[downloadId] ?: return
      try {
        sink.output.write(Base64.decode(base64Chunk, Base64.DEFAULT))
      } catch (error: Exception) {
        Timber.e(error, "Unable to write floating download chunk")
        abortDownload(downloadId)
      }
    }

    @JavascriptInterface
    fun finish(downloadId: Long) {
      val sink = downloadSinks.remove(downloadId) ?: return
      try {
        sink.output.flush()
        sink.output.close()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          sink.mediaStoreUri?.let { uri ->
            val values = ContentValues().apply {
              put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            contentResolver.update(uri, values, null, null)
          }
        }
        mainExecutor.execute {
          Toast.makeText(this@FloatingBrowserService, "Saved to Downloads", Toast.LENGTH_SHORT).show()
        }
      } catch (error: Exception) {
        Timber.e(error, "Unable to finish floating download")
        sink.mediaStoreUri?.let { uri ->
          try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
        }
        mainExecutor.execute {
          Toast.makeText(this@FloatingBrowserService, "Download failed", Toast.LENGTH_SHORT).show()
        }
      }
    }

    @JavascriptInterface
    fun fail(
      downloadId: Long,
      message: String?,
      originalUrl: String?,
      userAgent: String?,
      contentDisposition: String?,
      mimeType: String?
    ) {
      abortDownload(downloadId)
      Timber.w("Renderer download failed: %s", message)
      mainExecutor.execute {
        if (!originalUrl.isNullOrBlank() &&
          (originalUrl.startsWith("http://") || originalUrl.startsWith("https://"))
        ) {
          enqueueHttpDownload(originalUrl, userAgent, contentDisposition, mimeType)
        } else {
          val detail = message
            ?.replace('\n', ' ')
            ?.take(120)
            ?.takeIf { it.isNotBlank() }
            ?: "blob-bridge"
          Toast.makeText(
            this@FloatingBrowserService,
            "Download failed ($detail)",
            Toast.LENGTH_LONG
          ).show()
        }
      }
    }
  }

  private fun openDownloadSink(fileName: String, mimeType: String): DownloadSink {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
        put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        put(MediaStore.MediaColumns.IS_PENDING, 1)
      }
      val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        ?: throw IllegalStateException("Unable to create Downloads entry")
      try {
        val output = contentResolver.openOutputStream(uri)
          ?: throw IllegalStateException("Unable to open Downloads output")
        DownloadSink(output, uri)
      } catch (error: Exception) {
        contentResolver.delete(uri, null, null)
        throw error
      }
    } else {
      @Suppress("DEPRECATION")
      val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
      if (!downloads.exists()) downloads.mkdirs()
      DownloadSink(FileOutputStream(File(downloads, fileName)), null)
    }
  }

  private fun abortDownload(downloadId: Long) {
    val sink = downloadSinks.remove(downloadId) ?: return
    try { sink.output.close() } catch (_: Exception) {}
    sink.mediaStoreUri?.let { uri ->
      try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
    }
  }

  private fun applyConfiguredZoom(webView: WebView, injectCss: Boolean) {
    val percent = Preferences.get(this)
      .floatingBrowserZoomPercent()
      .coerceIn(50, 100)

    // setInitialScale alone is commonly overridden by a page's viewport meta tag.
    // Keep it as an initial hint, then enforce a true whole-page Chromium CSS zoom
    // after load. This scales text, controls and layout together instead of text only.
    webView.setInitialScale(percent)
    if (injectCss) {
      webView.evaluateJavascript(
        "(function(){var e=document.documentElement;if(e){e.style.zoom='" +
          percent + "%';}})();",
        null
      )
    }
  }

  @SuppressLint("ClickableViewAccessibility")
  private fun installExpandedInteraction(session: FloatingWindow) {
    session.webView.setOnTouchListener { _, event ->
      if (event.actionMasked == MotionEvent.ACTION_DOWN) {
        setWindowFocusable(session, true)
      }
      false
    }
    session.webView.setOnKeyListener { _, keyCode, event ->
      if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
        if (session.webView.canGoBack()) {
          session.webView.goBack()
          true
        } else {
          false
        }
      } else {
        false
      }
    }
  }

  @SuppressLint("ClickableViewAccessibility")
  private fun installOutsideFocusRelease(session: FloatingWindow) {
    session.root.setOnTouchListener { _, event ->
      val selectionActive =
        (session.webView as? SelectionAwareWebView)?.selectionActionModeActive == true
      if (event.actionMasked == MotionEvent.ACTION_OUTSIDE &&
        !session.minimized &&
        !selectionActive
      ) {
        setWindowFocusable(session, false)
      }
      false
    }
  }

  private fun setWindowFocusable(session: FloatingWindow, focusable: Boolean) {
    val params = session.params
    val notFocusable = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
    val isNotFocusable = params.flags and notFocusable != 0
    if (focusable == !isNotFocusable) return

    if (focusable) {
      params.flags = params.flags and notFocusable.inv()
      windowManager.updateViewLayout(session.root, params)
      session.webView.isFocusableInTouchMode = true
      session.webView.requestFocus()
    } else {
      session.webView.clearFocus()
      params.flags = params.flags or notFocusable
      windowManager.updateViewLayout(session.root, params)
      val inputMethodManager =
        getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
      inputMethodManager.hideSoftInputFromWindow(session.root.windowToken, 0)
    }
  }

  private fun currentWebViewProviderLabel(): String {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val provider = WebView.getCurrentWebViewPackage()
      provider?.packageName?.substringAfterLast('.') ?: "System WebView"
    } else {
      "System WebView"
    }
  }

  private fun handleNavigation(uri: Uri?): Boolean {
    uri ?: return false
    val scheme = uri.scheme?.lowercase()
    if (scheme == "http" || scheme == "https") return false
    return try {
      startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
      true
    } catch (error: Exception) {
      Timber.e(error, "Unable to open external URL: %s", uri)
      true
    }
  }

  private fun replaceDeadWebView(session: FloatingWindow, deadView: WebView?, url: String?) {
    val index = session.root.indexOfChild(deadView).coerceAtLeast(1)
    deadView?.let {
      session.root.removeView(it)
      it.destroy()
    }
    val replacement = createWebView(
      onTitle = { title ->
        if (!title.isNullOrBlank()) session.titleView.text = title
      },
      onRendererGone = { view, deadUrl ->
        replaceDeadWebView(session, view, deadUrl)
      }
    )
    session.webView = replacement
    session.root.addView(
      replacement,
      index,
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
    )
    if (session.minimized) {
      val miniTouchListener = createMiniBubbleTouchListener(session)
      replacement.setOnTouchListener(miniTouchListener)
    } else {
      installExpandedInteraction(session)
    }
    replacement.loadUrl(url ?: session.currentUrl)
  }

  @SuppressLint("ClickableViewAccessibility")
  private fun installDragHandler(session: FloatingWindow, handle: View) {
    handle.setOnTouchListener(object : View.OnTouchListener {
      var startX = 0
      var startY = 0
      var touchX = 0f
      var touchY = 0f

      override fun onTouch(v: View?, event: MotionEvent): Boolean {
        val params = session.params
        when (event.actionMasked) {
          MotionEvent.ACTION_DOWN -> {
            startX = params.x
            startY = params.y
            touchX = event.rawX
            touchY = event.rawY
            return true
          }
          MotionEvent.ACTION_MOVE -> {
            val displayWidth = resources.displayMetrics.widthPixels
            val displayHeight = resources.displayMetrics.heightPixels
            params.x = (startX + (event.rawX - touchX).toInt())
              .coerceIn(0, max(0, displayWidth - params.width))
            params.y = (startY + (event.rawY - touchY).toInt())
              .coerceIn(0, max(0, displayHeight - params.height))
            windowManager.updateViewLayout(session.root, params)
            return true
          }
          MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
            saveGeometry(session)
            return true
          }
        }
        return false
      }
    })
  }

  @SuppressLint("ClickableViewAccessibility")
  private fun installResizeHandler(
    session: FloatingWindow,
    handle: View,
    minWidth: Int,
    minHeight: Int
  ) {
    handle.setOnTouchListener(object : View.OnTouchListener {
      var startWidth = 0
      var startHeight = 0
      var touchX = 0f
      var touchY = 0f

      override fun onTouch(v: View?, event: MotionEvent): Boolean {
        val params = session.params
        when (event.actionMasked) {
          MotionEvent.ACTION_DOWN -> {
            startWidth = params.width
            startHeight = params.height
            touchX = event.rawX
            touchY = event.rawY
            return true
          }
          MotionEvent.ACTION_MOVE -> {
            val displayWidth = resources.displayMetrics.widthPixels
            val displayHeight = resources.displayMetrics.heightPixels
            params.width = (startWidth + (event.rawX - touchX).toInt())
              .coerceIn(minWidth, max(minWidth, displayWidth - params.x))
            params.height = (startHeight + (event.rawY - touchY).toInt())
              .coerceIn(minHeight, max(minHeight, displayHeight - params.y))
            windowManager.updateViewLayout(session.root, params)
            return true
          }
          MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
            saveGeometry(session)
            return true
          }
        }
        return false
      }
    })
  }

  @SuppressLint("ClickableViewAccessibility")
  private fun minimizeToLiveBubble(session: FloatingWindow) {
    if (session.minimized) return
    val params = session.params

    session.expandedX = params.x
    session.expandedY = params.y
    session.expandedWidth = params.width
    session.expandedHeight = params.height
    saveGeometry(session)

    session.minimized = true
    session.titleBar.visibility = View.GONE
    session.resizeBar.visibility = View.GONE
    setWindowFocusable(session, false)

    val bubbleSize = dp(BUBBLE_SIZE_DP)
    params.width = bubbleSize
    params.height = bubbleSize
    params.x = min(params.x, max(0, resources.displayMetrics.widthPixels - bubbleSize))
    params.y = min(params.y, max(0, resources.displayMetrics.heightPixels - bubbleSize))
    windowManager.updateViewLayout(session.root, params)

    // Keep the live WebView attached/rendering but make the tiny bubble unobtrusive.
    // Alpha changes composition only; it does not pause/detach the renderer.
    session.root.alpha = 0.35f
    val miniTouchListener = createMiniBubbleTouchListener(session)
    session.root.setOnTouchListener(miniTouchListener)
    session.webView.setOnTouchListener(miniTouchListener)
  }

  @SuppressLint("ClickableViewAccessibility")
  private fun createMiniBubbleTouchListener(session: FloatingWindow): View.OnTouchListener {
    val touchSlop = dp(8)
    var startX = 0
    var startY = 0
    var downRawX = 0f
    var downRawY = 0f
    var moved = false

    return View.OnTouchListener { _, event ->
      val params = session.params
      when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
          startX = params.x
          startY = params.y
          downRawX = event.rawX
          downRawY = event.rawY
          moved = false
          true
        }

        MotionEvent.ACTION_MOVE -> {
          val dx = (event.rawX - downRawX).toInt()
          val dy = (event.rawY - downRawY).toInt()
          if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) moved = true
          if (moved) {
            val displayWidth = resources.displayMetrics.widthPixels
            val displayHeight = resources.displayMetrics.heightPixels
            params.x = (startX + dx).coerceIn(0, max(0, displayWidth - params.width))
            params.y = (startY + dy).coerceIn(0, max(0, displayHeight - params.height))
            windowManager.updateViewLayout(session.root, params)
          }
          true
        }

        MotionEvent.ACTION_UP -> {
          if (moved) {
            session.expandedX = params.x
            session.expandedY = params.y
          } else {
            restoreFromLiveBubble(session)
          }
          true
        }

        MotionEvent.ACTION_CANCEL -> true
        else -> true
      }
    }
  }

  @SuppressLint("ClickableViewAccessibility")
  private fun restoreFromLiveBubble(session: FloatingWindow) {
    if (!session.minimized) return
    val params = session.params

    session.minimized = false
    session.root.setOnTouchListener(null)
    session.webView.setOnTouchListener(null)
    session.root.alpha = 1f
    session.titleBar.visibility = View.VISIBLE
    session.resizeBar.visibility = View.VISIBLE

    params.width = session.expandedWidth.coerceAtLeast(dp(240))
    params.height = session.expandedHeight.coerceAtLeast(dp(280))
    val displayWidth = resources.displayMetrics.widthPixels
    val displayHeight = resources.displayMetrics.heightPixels
    params.x = session.expandedX.coerceIn(0, max(0, displayWidth - params.width))
    params.y = session.expandedY.coerceIn(0, max(0, displayHeight - params.height))
    windowManager.updateViewLayout(session.root, params)
    setWindowFocusable(session, true)
    installExpandedInteraction(session)
    installOutsideFocusRelease(session)
    saveGeometry(session)
  }

  private fun saveGeometry(session: FloatingWindow) {
    val params = session.params
    if (!session.minimized) {
      prefs.edit()
        .putInt("x", params.x)
        .putInt("y", params.y)
        .putInt("width", params.width)
        .putInt("height", params.height)
        .apply()
    }
  }

  private fun destroyWindow(session: FloatingWindow, stopWhenEmpty: Boolean = true) {
    windows.remove(session.id)
    pickerOverlayStates.remove(session.id)
    try {
      windowManager.removeView(session.root)
    } catch (error: Exception) {
      Timber.e(error, "Unable to remove floating browser window")
    }
    session.webView.apply {
      setOnTouchListener(null)
      stopLoading()
      loadUrl("about:blank")
      clearHistory()
      removeAllViews()
      destroy()
    }

    updateNotification()
    if (stopWhenEmpty && windows.isEmpty()) stopSelf()
  }

  private fun updateNotification() {
    val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    manager.notify(NOTIFICATION_ID, buildNotification())
  }

  private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}
