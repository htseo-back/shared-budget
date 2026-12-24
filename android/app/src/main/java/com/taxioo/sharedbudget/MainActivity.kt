package com.taxioo.sharedbudget

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.taxioo.sharedbudget.core.InputError
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private val app get() = App.of(this)
    private lateinit var ledger: WebView
    private lateinit var panel: WebView
    private lateinit var connector: PhoneConnector
    private lateinit var tabs: Map<String, View>
    private var tab = LEDGER
    private var ledgerLoading = false
    private var ledgerReady = false
    private var ledgerFailed = false
    private var panelReady = false
    private val pendingActions = mutableListOf<String>()
    private var unregisterBack: (() -> Unit)? = null
    private var removeInsetsListener: (() -> Unit)? = null
    @Volatile private var closed = false
    private val handler = Handler(Looper.getMainLooper())
    private val refreshQueued = AtomicBoolean()
    private val onChange: () -> Unit = {
        if (!closed && refreshQueued.compareAndSet(false, true)) {
            handler.postDelayed({
                refreshQueued.set(false)
                if (!closed) {
                    updateBadge()
                    panelScript("window.onAppData?.()")
                }
            }, 150)
        }
    }

    private fun <T : View> view(id: Int): T = checkNotNull(findViewById<T>(id))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main)
        applyInsets()
        ledger = view(R.id.ledger)
        panel = view(R.id.panel)
        tabs = mapOf(LEDGER to view(R.id.tab_ledger), PAYMENTS to view(R.id.tab_payments), SETTINGS to view(R.id.tab_settings))
        tabs.forEach { (name, button) -> button.setOnClickListener { select(name) } }
        view<View>(R.id.ledger_retry).setOnClickListener { loadLedger() }
        if (Build.VERSION.SDK_INT >= 33) {
            val callback = OnBackInvokedCallback { back() }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
            unregisterBack = { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback) }
        }

        connector = PhoneConnector(ledger, app) { ok, message ->
            if (message == "login") select(LEDGER)
            onAction("connect", ok, message)
        }
        ledger.configurePage()
        ledger.settings.domStorageEnabled = true
        ledger.settings.userAgentString += " SharedBudgetApp/${app.version}"
        ledger.webViewClient = LedgerClient()
        panel.configurePage()
        panel.settings.blockNetworkLoads = true
        panel.webViewClient = PanelClient(assets) {
            if (!closed && !panelReady) {
                panelReady = true
                showPanelTab()
                pendingActions.forEach(::panelScript)
                pendingActions.clear()
            }
        }
        panel.addJavascriptInterface(Bridge(), "PhoneApp")
        val start = savedInstanceState?.getString(STATE_TAB)?.takeIf { it in tabs } ?: when {
            intent.getBooleanExtra(EXTRA_REVIEW, false) -> PAYMENTS
            app.store.status(app.device()).getBoolean("setup_done") -> LEDGER
            else -> SETTINGS
        }
        intent.removeExtra(EXTRA_REVIEW)
        app.store.addListener(onChange)
        updateBadge()
        select(start)
        panel.loadUrl(PanelClient.HOME + if (start == SETTINGS) "#settings" else "#payments")
    }

    private fun applyInsets() {
        val root = view<View>(R.id.root)
        val nav = view<View>(R.id.nav)
        if (Build.VERSION.SDK_INT >= 30) {
            @Suppress("DEPRECATION")
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val ime = insets.getInsets(WindowInsets.Type.ime())
                val typing = insets.isVisible(WindowInsets.Type.ime())
                root.setPadding(bars.left, bars.top, bars.right, if (typing) maxOf(ime.bottom, bars.bottom) else 0)
                nav.setPadding(0, 0, 0, bars.bottom)
                nav.visibility = if (typing) View.GONE else View.VISIBLE
                WindowInsets.CONSUMED
            }
            root.requestApplyInsets()
        } else {
            // 이전 버전은 시스템과 adjustResize가 여백을 맡는다.
            val frame = Rect()
            val listener = ViewTreeObserver.OnGlobalLayoutListener {
                root.getWindowVisibleDisplayFrame(frame)
                val height = root.rootView.height
                @Suppress("DEPRECATION")
                val keyboard = root.rootWindowInsets?.let { it.systemWindowInsetBottom > it.stableInsetBottom } == true
                nav.visibility = if (keyboard || height - frame.bottom > height / 5) View.GONE else View.VISIBLE
            }
            root.viewTreeObserver.addOnGlobalLayoutListener(listener)
            removeInsetsListener = { root.viewTreeObserver.removeOnGlobalLayoutListener(listener) }
        }
    }

    private fun updateBadge() {
        val count = app.store.reviewCount()
        view<TextView>(R.id.badge_payments).apply {
            text = if (count > 99) "99+" else count.toString()
            visibility = if (count == 0) View.GONE else View.VISIBLE
        }
    }

    private fun select(name: String) {
        tab = name
        tabs.forEach { (key, button) -> button.isSelected = key == tab }
        showPage()
        if (tab != LEDGER) showPanelTab()
        else if (!ledgerReady && !ledgerLoading && !ledgerFailed) loadLedger()
    }

    private fun showPage() {
        panel.visibility = if (tab == LEDGER) View.GONE else View.VISIBLE
        ledger.visibility = if (tab == LEDGER && !ledgerFailed) View.VISIBLE else View.GONE
        view<View>(R.id.ledger_error).visibility = if (tab == LEDGER && ledgerFailed) View.VISIBLE else View.GONE
    }

    private fun showPanelTab() {
        if (tab != LEDGER) {
            panelScript("if (location.hash === '#$tab') window.onTab?.('$tab'); else location.hash = '#$tab';")
        }
    }

    private fun panelScript(script: String) {
        if (!closed && panelReady) panel.evaluateJavascript(script, null)
    }

    private fun onAction(name: String, ok: Boolean, message: String) {
        if (closed) return
        val script = "window.onAction?.(${JSONObject.quote(name)}, $ok, ${JSONObject.quote(message)})"
        if (panelReady) panelScript(script) else pendingActions.add(script)
    }

    private fun loadLedger() {
        if (ledgerLoading) return
        ledgerFailed = false
        ledgerReady = false
        ledgerLoading = true
        showPage()
        ledger.loadUrl(LedgerAddress.HOME)
    }

    private fun failLedger() {
        if (closed) return
        ledgerFailed = true
        ledgerReady = false
        ledgerLoading = false
        connector.pageFailed()
        showPage()
    }

    private inner class LedgerClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (!request.isForMainFrame || LedgerAddress.allows(request.url.toString())) return false
            if (request.hasGesture() && ShopSearchAddress.allows(request.url.toString())) openShop(request.url)
            return true
        }

        private fun openShop(address: Uri) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, address).addCategory(Intent.CATEGORY_BROWSABLE))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this@MainActivity, "이 주소를 열 앱이 없어요.", Toast.LENGTH_SHORT).show()
            }
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            if (request.isForMainFrame && !LedgerAddress.allows(request.url.toString())) notFound() else null

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            if (closed) return
            connector.pageStarted()
            if (!LedgerAddress.allows(url)) {
                view.stopLoading()
                return failLedger()
            }
            ledgerLoading = true
            ledgerReady = false
            ledgerFailed = false
            showPage()
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            if (!closed) connector.addressChanged(url)
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (closed || ledgerFailed) return
            if (!LedgerAddress.allows(url) || !LedgerAddress.allows(view.url)) return failLedger()
            ledgerLoading = false
            ledgerReady = true
            connector.pageReady()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) failLedger()
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
            if (request.isForMainFrame) failLedger()
        }
    }

    /** 열린 창을 먼저 닫고, 다음은 장부 탭, 마지막은 홈 화면으로 간다. */
    private fun back() {
        val onLedger = tab == LEDGER
        if (!(if (onLedger) ledgerReady else panelReady)) return leave()
        val script = if (onLedger) CLOSE_DIALOG else "window.onBack?.() === true"
        (if (onLedger) ledger else panel).evaluateJavascript(script) { handled ->
            if (!closed && handled != "true") leave()
        }
    }

    private fun leave() {
        when {
            tab != LEDGER -> select(LEDGER)
            ledgerReady && ledger.canGoBack() -> ledger.goBack()
            else -> moveTaskToBack(true)
        }
    }

    @Deprecated("API 32 이하에서 사용해요.")
    override fun onBackPressed() = back()

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_REVIEW, false)) {
            intent.removeExtra(EXTRA_REVIEW)
            select(PAYMENTS)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_TAB, tab)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        app.requestSync()
        panelScript("window.onAppResume?.()")
    }

    override fun onDestroy() {
        closed = true
        app.store.removeListener(onChange)
        handler.removeCallbacksAndMessages(null)
        unregisterBack?.invoke()
        removeInsetsListener?.invoke()
        connector.close()
        panel.removeJavascriptInterface("PhoneApp")
        for (web in listOf(panel, ledger)) {
            web.stopLoading()
            (web.parent as? ViewGroup)?.removeView(web)
            web.destroy()
        }
        super.onDestroy()
    }

    private fun open(intent: Intent): Boolean = runCatching { startActivity(intent) }.isSuccess

    private fun appDetails() {
        open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }

    private fun notificationAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, ComponentName(this, CaptureService::class.java).flattenToString(),
            )
            if (open(detail)) return
        }
        if (!open(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))) appDetails()
    }

    private fun permission(name: String, code: Int) {
        if (app.granted(name)) {
            panelScript("window.onAppResume?.()")
            return
        }
        val prefs = getPreferences(MODE_PRIVATE)
        if (prefs.getBoolean(name, false) && !shouldShowRequestPermissionRationale(name)) {
            Toast.makeText(this, "앱 정보의 권한에서 직접 허용해 주세요.", Toast.LENGTH_SHORT).show()
            appDetails()
        } else {
            prefs.edit().putBoolean(name, true).apply()
            requestPermissions(arrayOf(name), code)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        panelScript("window.onAppResume?.()")
    }

    private fun chooseBackup() {
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        runCatching { startActivityForResult(pick, REQ_IMPORT) }.onFailure {
            onAction("import_file", false, "파일 선택 화면을 열지 못했어요.")
        }
    }

    @Deprecated("Activity 기본 결과 처리")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_IMPORT) return
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return onAction("import_file", false, "")
        app.worker.execute {
            val error = try {
                val text = contentResolver.openInputStream(uri)?.use(::readBackup)
                    ?: throw InputError("파일을 열지 못했어요. 백업 파일을 다시 골라 주세요.")
                if (closed) return@execute
                app.store.loadImport(text)
                ""
            } catch (e: InputError) {
                e.message ?: "백업 파일을 확인해 주세요."
            } catch (_: Exception) {
                "파일을 읽지 못했어요. 백업 파일을 다시 골라 주세요."
            }
            handler.post { onAction("import_file", error.isEmpty(), error) }
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun request(method: String?, path: String?, body: String?): String {
            val response = app.api.handle(method.orEmpty(), path.orEmpty(), body)
            return JSONObject().put("status", response.status).put("body", response.body).toString()
        }

        @JavascriptInterface
        fun action(name: String?) {
            handler.post {
                if (closed) return@post
                when (name) {
                    "notification_access" -> notificationAccess()
                    "post_notifications" -> if (Build.VERSION.SDK_INT >= 33 && !app.granted(Manifest.permission.POST_NOTIFICATIONS)) {
                        permission(Manifest.permission.POST_NOTIFICATIONS, REQ_POST)
                    } else {
                        if (!open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))) appDetails()
                    }
                    "calendar" -> permission(Manifest.permission.READ_CALENDAR, REQ_CALENDAR)
                    "sms" -> permission(Manifest.permission.RECEIVE_SMS, REQ_SMS)
                    "app_details" -> appDetails()
                    "connect" -> connector.connect(ledgerReady, ::loadLedger)
                    "import_file" -> chooseBackup()
                    "open_ledger" -> select(LEDGER)
                }
            }
        }
    }

    companion object {
        const val EXTRA_REVIEW = "com.taxioo.sharedbudget.REVIEW"
        private const val STATE_TAB = "tab"
        private const val CLOSE_DIALOG =
            "(() => { const box = [...document.querySelectorAll('dialog[open]')].pop(); box?.close(); return !!box; })()"
        private const val LEDGER = "ledger"
        private const val PAYMENTS = "payments"
        private const val SETTINGS = "settings"
        private const val REQ_SMS = 1
        private const val REQ_POST = 2
        private const val REQ_CALENDAR = 3
        private const val REQ_IMPORT = 4
    }
}
