package com.local.tgphotosync

import android.content.ActivityNotFoundException
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.local.tgphotosync.ui.SafeIntents
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** 增强通道设置页：应用编号与密钥、连接方式（跟随网络设置 / MTProxy）、测试连接。 */
internal class TdlibActivity : AppCompatActivity() {
    private lateinit var apiId: EditText
    private lateinit var apiHash: EditText
    private lateinit var apiStatus: TextView
    private lateinit var modes: RadioGroup
    private lateinit var mtLink: EditText
    private lateinit var mtServer: EditText
    private lateinit var mtPort: EditText
    private lateinit var mtSecret: EditText
    private lateinit var routeStatus: TextView
    private lateinit var test: Button
    private lateinit var testResult: TextView
    private var hasSavedMtSecret = false

    private val scanner = registerForActivityResult(ScanContract()) { result ->
        result.contents?.let { fillFromLink(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AdvancedToolsGate.enabled) {
            finish()
            return
        }
        Appearance.applyThemeOverlay(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setRecentsScreenshotEnabled(false)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_tdlib)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            findViewById<View>(android.R.id.content).importantForContentCapture =
                View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        GlassWindowHelper.enableEdgeToEdge(this)
        bindPageNavigation(R.id.btnTdlibBack, R.id.tdlibContent)
        apiId = findViewById(R.id.tdlibApiId)
        apiHash = findViewById(R.id.tdlibApiHash)
        apiStatus = findViewById(R.id.tdlibApiStatus)
        modes = findViewById(R.id.tdlibRouteModes)
        mtLink = findViewById(R.id.tdlibMtLink)
        mtServer = findViewById(R.id.tdlibMtServer)
        mtPort = findViewById(R.id.tdlibMtPort)
        mtSecret = findViewById(R.id.tdlibMtSecret)
        routeStatus = findViewById(R.id.tdlibRouteStatus)
        test = findViewById(R.id.btnTdlibTest)
        testResult = findViewById(R.id.tdlibTestResult)

        if (!TdlibEngine.available()) {
            findViewById<TextView>(R.id.tdlibIntro).setText(R.string.tdlib_unsupported)
            test.isEnabled = false
        } else {
            test.isEnabled = !testInFlight.get()
        }
        findViewById<Button>(R.id.btnTdlibOpenSite).setOnClickListener {
            if (!SafeIntents.openExternalUrl(this, "https://my.telegram.org")) {
                apiStatus.renderFieldFeedback(getString(R.string.locked_open_failed), FieldFeedback.ERROR)
            }
        }
        findViewById<Button>(R.id.btnTdlibSaveApi).setOnClickListener { saveApi() }
        modes.check(if (TdlibSettings.proxyMode(applicationContext) == TdlibProxyMode.MTPROXY) R.id.tdlibRouteMtproxy else R.id.tdlibRouteFollow)
        modes.setOnCheckedChangeListener { _, _ -> renderMode() }
        // 仅回填非敏感的服务器与端口，密钥采用只写模式，不把解密后的密文回显到输入框。
        TdlibSettings.mtProxy(applicationContext)?.let {
            mtServer.setText(it.server)
            mtPort.setText(it.port.toString())
            hasSavedMtSecret = true
            mtSecret.hint = getString(R.string.tdlib_mt_secret_saved_hint)
        }
        findViewById<Button>(R.id.btnTdlibMtImport).setOnClickListener { fillFromLink(mtLink.text.toString()) }
        findViewById<Button>(R.id.btnTdlibMtScan).setOnClickListener {
            try {
                scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setPrompt(getString(R.string.clash_scan_prompt)).setBeepEnabled(false).setOrientationLocked(false))
            } catch (_: ActivityNotFoundException) {
                routeStatus.renderFieldFeedback(getString(R.string.clash_camera_missing), FieldFeedback.ERROR)
            }
        }
        findViewById<Button>(R.id.btnTdlibSaveRoute).setOnClickListener { saveRoute() }
        test.setOnClickListener { runTest() }
        renderApi()
        renderMode()
        // 从 MTProxy 链接打开（例如内置代理页识别到 MTProxy 后跳转过来）。
        intent?.getStringExtra(EXTRA_LINK)?.let { link ->
            modes.check(R.id.tdlibRouteMtproxy)
            fillFromLink(link)
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        GlassWindowHelper.dismissKeyboardOnOutsideTap(this, event)
        return super.dispatchTouchEvent(event)
    }

    private fun renderApi() {
        val id = TdlibSettings.apiId(applicationContext)
        if (TdlibSettings.configured(applicationContext)) {
            apiId.setText(id.toString())
            apiStatus.renderFieldFeedback(getString(R.string.tdlib_api_saved, id), FieldFeedback.SUCCESS)
        } else {
            apiStatus.renderFieldFeedback(getString(R.string.tdlib_api_missing), FieldFeedback.INFO)
        }
    }

    private fun renderMode() {
        findViewById<View>(R.id.tdlibMtFields).isVisible = modes.checkedRadioButtonId == R.id.tdlibRouteMtproxy
    }

    private fun saveApi() {
        val problem = TdlibSettings.saveCredentials(applicationContext, apiId.text.toString(), apiHash.text.toString())
        if (problem != null) {
            apiStatus.renderFieldFeedback(problem, FieldFeedback.ERROR)
            return
        }
        apiHash.text = null
        renderApi()
    }

    private fun fillFromLink(raw: String) {
        val proxy = parseMtProxyLink(raw)
        if (proxy == null) {
            routeStatus.renderFieldFeedback(getString(R.string.tdlib_mt_not_link), FieldFeedback.ERROR)
            return
        }
        val validationError = validateMtProxy(proxy)
        if (validationError != null) {
            routeStatus.renderFieldFeedback(validationError, FieldFeedback.ERROR)
            return
        }
        modes.check(R.id.tdlibRouteMtproxy)
        mtServer.setText(proxy.server)
        mtPort.setText(proxy.port.toString())
        mtSecret.setText(proxy.secret)
        mtLink.text = null
        routeStatus.renderFieldFeedback(getString(R.string.tdlib_mt_filled), FieldFeedback.SUCCESS)
    }

    private fun resolveDraftMtProxy(): MtProxy {
        val server = mtServer.text.toString().trim()
        val port = mtPort.text.toString().trim().toIntOrNull() ?: 0
        val typedSecret = mtSecret.text.toString().trim()
        val effectiveSecret = if (typedSecret.isNotEmpty()) {
            typedSecret
        } else if (hasSavedMtSecret) {
            TdlibSettings.mtProxy(applicationContext)?.secret.orEmpty()
        } else {
            ""
        }
        return MtProxy(server, port, effectiveSecret)
    }

    private fun saveRoute() {
        val problem = saveRouteChoice()
        if (problem == null && modes.checkedRadioButtonId == R.id.tdlibRouteMtproxy) {
            clearMtSecretInput()
        }
        routeStatus.renderFieldFeedback(problem ?: getString(R.string.tdlib_route_saved),
            if (problem == null) FieldFeedback.SUCCESS else FieldFeedback.ERROR)
    }

    private fun clearMtSecretInput() {
        hasSavedMtSecret = true
        mtSecret.text = null
        mtSecret.hint = getString(R.string.tdlib_mt_secret_saved_hint)
    }

    /** 按页面上当前选中的连接方式保存。返回问题说明；null 表示已保存。 */
    private fun saveRouteChoice(): String? = if (modes.checkedRadioButtonId == R.id.tdlibRouteMtproxy) {
        TdlibSettings.saveMtProxy(applicationContext, resolveDraftMtProxy())
    } else if (TdlibSettings.saveFollowNetwork(applicationContext)) {
        null
    } else {
        getString(R.string.sources_save_failed)
    }

    private fun runTest() {
        if (!testInFlight.compareAndSet(false, true)) return
        val app = applicationContext
        val draftApiIdText = apiId.text.toString().trim()
        if (apiHash.text.isNotBlank()) {
            TdlibSettings.saveCredentials(app, draftApiIdText, apiHash.text.toString())?.let {
                testInFlight.set(false)
                testResult.renderFieldFeedback(it, FieldFeedback.ERROR)
                return
            }
            apiHash.text = null
            renderApi()
        } else if (draftApiIdText.isNotEmpty()) {
            val savedConfigured = TdlibSettings.configured(app)
            val savedId = TdlibSettings.apiId(app)
            val draftId = draftApiIdText.toIntOrNull()
            if (!savedConfigured || draftId != savedId) {
                testInFlight.set(false)
                testResult.renderFieldFeedback(getString(R.string.tdlib_api_id_requires_hash), FieldFeedback.ERROR)
                return
            }
        }

        // 记录测试前的已保存路线：若本次只是临时测试未保存的路线且测试失败，自动回滚，避免静默覆盖原配置。
        val previousMode = TdlibSettings.proxyMode(app)
        val previousMtProxy = TdlibSettings.mtProxy(app)
        val selectedMode = if (modes.checkedRadioButtonId == R.id.tdlibRouteMtproxy) {
            TdlibProxyMode.MTPROXY
        } else {
            TdlibProxyMode.FOLLOW_NETWORK
        }
        val draftMtProxy = if (selectedMode == TdlibProxyMode.MTPROXY) resolveDraftMtProxy() else null
        val routeChanged = selectedMode != previousMode ||
            (selectedMode == TdlibProxyMode.MTPROXY && draftMtProxy != previousMtProxy)

        saveRouteChoice()?.let {
            testInFlight.set(false)
            testResult.renderFieldFeedback(it, FieldFeedback.ERROR)
            return
        }

        test.isEnabled = false
        testResult.renderFieldFeedback(getString(R.string.tdlib_testing), FieldFeedback.INFO)
        val activityRef = WeakReference(this)
        tdlibTestExecutor.execute {
            val (message, tone, succeeded) = try {
                val result = TdlibEngine.connect(app)
                val ok = if (result.pingMs != null) {
                    app.getString(R.string.tdlib_test_ok_ping, result.bot, result.route, result.pingMs)
                } else {
                    app.getString(R.string.tdlib_test_ok, result.bot, result.route)
                }
                Triple(ok, FieldFeedback.SUCCESS, true)
            } catch (error: IOException) {
                Triple(error.message ?: app.getString(R.string.network_unknown_error), FieldFeedback.ERROR, false)
            } catch (_: Exception) {
                Triple(app.getString(R.string.network_unknown_error), FieldFeedback.ERROR, false)
            }

            if (!succeeded && routeChanged) {
                restoreSavedRoute(app, previousMode, previousMtProxy)
            }

            testInFlight.set(false)
            val host = activityRef.get() ?: return@execute
            host.runOnUiThread {
                if (host.isFinishing || host.isDestroyed) return@runOnUiThread
                host.test.isEnabled = TdlibEngine.available()
                if (succeeded && selectedMode == TdlibProxyMode.MTPROXY) {
                    host.clearMtSecretInput()
                }
                host.testResult.renderFieldFeedback(message, tone)
            }
        }
    }

    companion object {
        const val EXTRA_LINK = "mtproxy_link"
        private val testInFlight = AtomicBoolean(false)
        private val tdlibTestExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "TgPhotoLy-tdlib-test").apply { isDaemon = true }
        }

        private fun restoreSavedRoute(app: android.content.Context, mode: TdlibProxyMode, mtProxy: MtProxy?) {
            runCatching { TdlibSettings.restoreRoute(app, mode, mtProxy) }
        }
    }
}
