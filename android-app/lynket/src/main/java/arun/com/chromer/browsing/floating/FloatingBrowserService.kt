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
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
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

        override fun onPageFinished(view: WebView?, url: String?) {
          super.onPageFinished(view, url)
          view?.let { applyConfiguredZoom(it, injectCss = true) }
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

  private fun handleDownload(
    webView: WebView,
    url: String?,
    userAgent: String?,
    contentDisposition: String?,
    mimeType: String?
  ) {
    if (url.isNullOrBlank()) return
    val downloadId = nextDownloadId.getAndIncrement()
    val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
      .replace(Regex("[\\\\/:*?\"<>|]"), "_")
      .ifBlank { "download" }
    val jsUrl = org.json.JSONObject.quote(url)
    val jsName = org.json.JSONObject.quote(fileName)
    val jsMime = org.json.JSONObject.quote(mimeType ?: "application/octet-stream")
    val jsUserAgent = org.json.JSONObject.quote(userAgent ?: "")
    val jsContentDisposition = org.json.JSONObject.quote(contentDisposition ?: "")

    // ChatGPT's generated-file links are resolver endpoints, not always raw file bytes.
    // Mirror the web client/scraper flow inside the already-authenticated page:
    // 1) obtain the short-lived bearer token from /api/auth/session,
    // 2) resolve interpreter/files endpoints to download_url,
    // 3) follow same-origin estuary or signed CDN URLs,
    // 4) fall back to the older download_from_sandbox/v2 route for sandbox outputs,
    // 5) stream the final bytes to Android in bounded chunks.
    webView.evaluateJavascript(
      """
      (async function() {
        const id = $downloadId;
        const initialUrl = $jsUrl;
        let bearer = null;

        function isChatGptHost(url) {
          try {
            const host = new URL(url, location.href).hostname;
            return host === location.hostname || host.endsWith('.openai.com');
          } catch (_) {
            return false;
          }
        }

        function isResolverUrl(url) {
          try {
            const p = new URL(url, location.href).pathname;
            return /\/backend-api\/conversation\/[^/]+\/interpreter\/download$/.test(p) ||
              /\/backend-api\/conversation\/[^/]+\/download_from_sandbox\/v2$/.test(p) ||
              /\/backend-api\/files\/download\/[^/]+$/.test(p) ||
              /\/backend-api\/files\/[^/]+\/download$/.test(p) ||
              /\/backend-api\/conversation\/[^/]+\/attachment\/[^/]+\/download$/.test(p);
          } catch (_) {
            return false;
          }
        }

        function legacySandboxFallback(url) {
          try {
            const u = new URL(url, location.href);
            const m = u.pathname.match(/^\/backend-api\/conversation\/([^/]+)\/interpreter\/download$/);
            if (!m) return null;
            const messageId = u.searchParams.get('message_id');
            const sandboxPath = u.searchParams.get('sandbox_path');
            if (!messageId || !sandboxPath) return null;
            const q = new URLSearchParams({
              message_id: messageId,
              sandbox_path: sandboxPath
            });
            return '/backend-api/conversation/' + encodeURIComponent(m[1]) +
              '/download_from_sandbox/v2?' + q.toString();
          } catch (_) {
            return null;
          }
        }

        async function getBearer() {
          if (bearer !== null) return bearer;
          bearer = '';
          try {
            const r = await fetch('/api/auth/session', {
              credentials: 'include',
              headers: { 'Accept': 'application/json' }
            });
            if (r.ok) {
              const data = await r.json();
              bearer = data.accessToken || data.access_token || '';
            }
          } catch (_) {}
          return bearer;
        }

        async function request(url) {
          const resolved = new URL(url, location.href);
          const headers = { 'Accept': '*/*' };
          if (isChatGptHost(resolved.href)) {
            const token = await getBearer();
            if (token) headers['Authorization'] = 'Bearer ' + token;
          }
          return fetch(resolved.href, {
            method: 'GET',
            credentials: resolved.origin === location.origin ? 'include' : 'omit',
            headers
          });
        }

        function parseConversationContext(url) {
          try {
            const u = new URL(url, location.href);
            const m = u.pathname.match(/^\/backend-api\/conversation\/([^/]+)\/interpreter\/download$/);
            if (!m) return null;
            return {
              conversationId: decodeURIComponent(m[1]),
              messageId: u.searchParams.get('message_id') || '',
              sandboxPath: u.searchParams.get('sandbox_path') || ''
            };
          } catch (_) {
            return null;
          }
        }

        function normalizeFileId(value) {
          if (typeof value !== 'string') return null;
          let v = value.trim();
          v = v.replace(/^sediment:\/\//, '')
            .replace(/^file-service:\/\//, '');
          return /^file[_-][A-Za-z0-9]+$/.test(v) ? v : null;
        }

        function collectCandidateFileIds(root, targetPath, messageId) {
          const exact = [];
          const nearby = [];
          const global = [];
          const targetName = (targetPath || '').split('/').pop() || '';

          function add(bucket, raw) {
            const id = normalizeFileId(raw);
            if (id && !bucket.includes(id)) bucket.push(id);
          }

          function walk(node, affinity) {
            if (!node) return;
            if (typeof node === 'string') return;
            if (Array.isArray(node)) {
              for (const item of node) walk(item, affinity);
              return;
            }
            if (typeof node !== 'object') return;

            let localAffinity = affinity;
            for (const [key, value] of Object.entries(node)) {
              if (typeof value === 'string') {
                const sameMessage =
                  (key === 'id' || key === 'message_id') && value === messageId;
                const samePath = targetPath && value === targetPath;
                const sameName = targetName &&
                  (value === targetName || value.endsWith('/' + targetName));
                if (sameMessage || samePath || sameName) localAffinity = true;
              }
            }

            for (const [key, value] of Object.entries(node)) {
              if (typeof value === 'string') {
                if (/file[_-]id|attachment[_-]id|asset_pointer|^id$/i.test(key)) {
                  if (localAffinity) add(exact, value);
                  else add(global, value);
                } else {
                  const id = normalizeFileId(value);
                  if (id) {
                    if (localAffinity) add(nearby, id);
                    else add(global, id);
                  }
                }
              } else if (value && typeof value === 'object') {
                walk(value, localAffinity);
              }
            }
          }

          walk(root, false);
          return [...exact, ...nearby, ...global];
        }

        function findStringByKeys(root, wantedKeys) {
          const queue = [root];
          while (queue.length) {
            const node = queue.shift();
            if (!node || typeof node !== 'object') continue;
            if (Array.isArray(node)) {
              queue.push(...node);
              continue;
            }
            for (const [key, value] of Object.entries(node)) {
              if (wantedKeys.includes(key) && typeof value === 'string' && value) {
                return value;
              }
              if (value && typeof value === 'object') queue.push(value);
            }
          }
          return null;
        }

        async function tryFileIdResolvers(context) {
          if (!context) return null;

          const convResponse = await request(
            '/backend-api/conversation/' + encodeURIComponent(context.conversationId)
          );
          if (!convResponse.ok) return null;

          const conversation = await convResponse.json();
          const candidates = collectCandidateFileIds(
            conversation,
            context.sandboxPath,
            context.messageId
          );
          if (!candidates.length) return null;

          const gizmoId = findStringByKeys(
            conversation,
            ['gizmo_id', 'conversation_template_id']
          );

          for (const fileId of candidates.slice(0, 24)) {
            const encodedFile = encodeURIComponent(fileId);
            const encodedConv = encodeURIComponent(context.conversationId);
            const routes = [];

            if (gizmoId) {
              routes.push(
                '/backend-api/files/download/' + encodedFile +
                '?gizmo_id=' + encodeURIComponent(gizmoId) +
                '&check_context_scopes_for_conversation_id=' + encodedConv +
                '&download_intent=true'
              );
            }

            routes.push(
              '/backend-api/files/download/' + encodedFile +
              '?conversation_id=' + encodedConv +
              '&inline=false&download_intent=true',
              '/backend-api/conversation/' + encodedConv +
              '/attachment/' + encodedFile + '/download',
              '/backend-api/files/' + encodedFile + '/download'
            );

            for (const route of routes) {
              try {
                const response = await request(route);
                if (!response.ok) continue;
                const text = await response.text();
                let payload = null;
                try { payload = JSON.parse(text); } catch (_) {}
                if (!payload) continue;
                const next = payload.download_url || payload.downloadUrl ||
                  payload.signed_url || payload.url;
                if (next) return next;
              } catch (_) {}
            }
          }
          return null;
        }

        async function resolveFile(url, depth, usedLegacy, context) {
          if (depth > 8) throw new Error('Too many download redirects');
          context = context || parseConversationContext(url);

          const response = await request(url);
          if (!response.ok) {
            const errorText = await response.text().catch(() => '');

            if (!usedLegacy && response.status === 404) {
              const fallback = legacySandboxFallback(url);
              if (fallback) {
                try {
                  return await resolveFile(fallback, depth + 1, true, context);
                } catch (_) {}
              }
            }

            if (context && (response.status === 403 || response.status === 404)) {
              const fileResolver = await tryFileIdResolvers(context);
              if (fileResolver) {
                return resolveFile(fileResolver, depth + 1, true, context);
              }
            }

            throw new Error(
              'HTTP ' + response.status +
              (errorText ? ' ' + errorText.slice(0, 180) : '')
            );
          }

          if (isResolverUrl(url)) {
            const text = await response.text();
            let payload = null;
            try { payload = JSON.parse(text); } catch (_) {}
            if (payload) {
              const next = payload.download_url || payload.downloadUrl ||
                payload.signed_url || payload.url;
              if (next) return resolveFile(next, depth + 1, usedLegacy, context);

              const reason = payload.error_code || payload.detail ||
                payload.error_message;
              if (reason) {
                if (context) {
                  const fileResolver = await tryFileIdResolvers(context);
                  if (fileResolver) {
                    return resolveFile(fileResolver, depth + 1, true, context);
                  }
                }
                throw new Error(String(reason));
              }
            }

            if (context) {
              const fileResolver = await tryFileIdResolvers(context);
              if (fileResolver) {
                return resolveFile(fileResolver, depth + 1, true, context);
              }
            }
            throw new Error('Resolver returned no download URL');
          }

          return response.blob();
        }

        try {
          const blob = await resolveFile(initialUrl, 0, false, null);
          const bytes = new Uint8Array(await blob.arrayBuffer());
          const chunkSize = 131072;
          LynketDownloadBridge.begin(id, $jsName, blob.type || $jsMime);
          for (let offset = 0; offset < bytes.length; offset += chunkSize) {
            const part = bytes.subarray(offset, Math.min(offset + chunkSize, bytes.length));
            let binary = '';
            for (let i = 0; i < part.length; i += 0x8000) {
              binary += String.fromCharCode.apply(
                null,
                part.subarray(i, Math.min(i + 0x8000, part.length))
              );
            }
            LynketDownloadBridge.chunk(id, btoa(binary));
          }
          LynketDownloadBridge.finish(id);
        } catch (e) {
          LynketDownloadBridge.fail(
            id,
            String(e),
            initialUrl,
            $jsUserAgent,
            $jsContentDisposition,
            $jsMime
          );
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
          Toast.makeText(this@FloatingBrowserService, "Download failed", Toast.LENGTH_SHORT).show()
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
