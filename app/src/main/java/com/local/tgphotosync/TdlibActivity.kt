package com.local.tgphotosync

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.io.IOException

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
    @Volatile private var testing: Thread? = null

    private val scanner = registerForActivityResult(ScanContract()) { result ->
        result.contents?.let { fillFromLink(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_tdlib)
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
        }
        findViewById<Button>(R.id.btnTdlibOpenSite).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://my.telegram.org")))
            } catch (_: ActivityNotFoundException) {
                apiStatus.renderFieldFeedback(getString(R.string.locked_open_failed), FieldFeedback.ERROR)
            }
        }
        findViewById<Button>(R.id.btnTdlibSaveApi).setOnClickListener { saveApi() }
        modes.check(if (TdlibSettings.proxyMode(this) == TdlibProxyMode.MTPROXY) R.id.tdlibRouteMtproxy else R.id.tdlibRouteFollow)
        modes.setOnCheckedChangeListener { _, _ -> renderMode() }
        TdlibSettings.mtProxy(this)?.let {
            mtServer.setText(it.server)
            mtPort.setText(it.port.toString())
            mtSecret.setText(it.secret)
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


    private fun renderApi() {
        val id = TdlibSettings.apiId(this)
        if (TdlibSettings.configured(this)) {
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
        val problem = TdlibSettings.saveCredentials(this, apiId.text.toString(), apiHash.text.toString())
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
        modes.check(R.id.tdlibRouteMtproxy)
        mtServer.setText(proxy.server)
        mtPort.setText(proxy.port.toString())
        mtSecret.setText(proxy.secret)
        mtLink.text = null
        routeStatus.renderFieldFeedback(getString(R.string.tdlib_mt_filled), FieldFeedback.SUCCESS)
    }

    private fun saveRoute() {
        val problem = saveRouteChoice()
        routeStatus.renderFieldFeedback(problem ?: getString(R.string.tdlib_route_saved),
            if (problem == null) FieldFeedback.SUCCESS else FieldFeedback.ERROR)
    }

    /** 按页面上当前选中的连接方式保存。返回问题说明；null 表示已保存。 */
    private fun saveRouteChoice(): String? = if (modes.checkedRadioButtonId == R.id.tdlibRouteMtproxy) {
            val port = mtPort.text.toString().trim().toIntOrNull() ?: 0
            TdlibSettings.saveMtProxy(this, MtProxy(mtServer.text.toString().trim(), port, mtSecret.text.toString().trim()))
        } else if (TdlibSettings.saveFollowNetwork(this)) null else getString(R.string.sources_save_failed)

    private fun runTest() {
        if (testing != null) return
        // 测试的是页面上看到的设置：先保存填了但没点保存的应用密钥和连接方式，避免测的是旧设置。
        if (apiHash.text.isNotBlank()) {
            TdlibSettings.saveCredentials(this, apiId.text.toString(), apiHash.text.toString())?.let {
                testResult.renderFieldFeedback(it, FieldFeedback.ERROR)
                return
            }
            apiHash.text = null
            renderApi()
        }
        saveRouteChoice()?.let {
            testResult.renderFieldFeedback(it, FieldFeedback.ERROR)
            return
        }
        test.isEnabled = false
        testResult.renderFieldFeedback(getString(R.string.tdlib_testing), FieldFeedback.INFO)
        testing = Thread({
            val (message, tone) = try {
                val result = TdlibEngine.connect(applicationContext)
                (if (result.pingMs != null) getString(R.string.tdlib_test_ok_ping, result.bot, result.route, result.pingMs)
                else getString(R.string.tdlib_test_ok, result.bot, result.route)) to FieldFeedback.SUCCESS
            } catch (error: IOException) {
                (error.message ?: error.javaClass.simpleName) to FieldFeedback.ERROR
            } catch (error: Exception) {
                (error.message ?: error.javaClass.simpleName) to FieldFeedback.ERROR
            }
            // 页面关闭后测试仍在后台完成（连接本身可复用），只是不再显示结果；不能打断，否则会在后台线程抛出异常导致闪退。
            runOnUiThread {
                testing = null
                if (isFinishing || isDestroyed) return@runOnUiThread
                test.isEnabled = true
                testResult.renderFieldFeedback(message, tone)
            }
        }, "TgPhotoLy-tdlib-test").apply { start() }
    }

    companion object {
        const val EXTRA_LINK = "mtproxy_link"
    }
}
