package com.local.tgphotosync

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import java.util.concurrent.CancellationException

internal class TelegramNetworkActivity : AppCompatActivity() {
    private lateinit var settings: TelegramRouteSettings
    private lateinit var modes: RadioGroup
    private lateinit var nodeKinds: RadioGroup
    private lateinit var host: EditText
    private lateinit var port: EditText
    private lateinit var feedback: TextView
    private lateinit var targets: Spinner
    private lateinit var save: Button
    private lateinit var check: Button
    private lateinit var rows: Map<NetworkCheckStage, TextView>
    private var probe: DeviceTelegramProbe? = null
    private var worker: Thread? = null
    private var selectedTarget: DiagnosticChoice? = null
    private var networkCallbackRegistered = false
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val networkUpdates = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            runOnUiThread { if (!isFinishing && !isDestroyed) renderCurrentNetwork() }
        }
        override fun onLost(network: Network) {
            runOnUiThread { if (!isFinishing && !isDestroyed) renderCurrentNetwork() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AdvancedToolsGate.enabled) {
            finish()
            return
        }
        Appearance.applyThemeOverlay(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setRecentsScreenshotEnabled(false)
        setContentView(R.layout.activity_telegram_network)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            findViewById<View>(android.R.id.content).importantForContentCapture =
                View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        GlassWindowHelper.enableEdgeToEdge(this)
        bindPageNavigation(R.id.btnNetworkBack, R.id.networkContent)
        settings = TelegramRouteSettings(this)
        modes = findViewById(R.id.networkModes)
        nodeKinds = findViewById(R.id.networkNodeKind)
        host = findViewById(R.id.networkNodeHost)
        port = findViewById(R.id.networkNodePort)
        feedback = findViewById(R.id.networkSaveFeedback)
        targets = findViewById(R.id.networkTargetChoice)
        save = findViewById(R.id.btnNetworkSave)
        check = findViewById(R.id.btnNetworkCheck)
        rows = mapOf(
            NetworkCheckStage.CONNECTION to findViewById(R.id.networkCheckConnection),
            NetworkCheckStage.HTTPS to findViewById(R.id.networkCheckHttps),
            NetworkCheckStage.TOKEN to findViewById(R.id.networkCheckToken),
            NetworkCheckStage.TARGET to findViewById(R.id.networkCheckTarget)
        )
        val saved = settings.read()
        modes.check(when (saved.mode) {
            TelegramRouteMode.DIRECT_ONLY -> R.id.networkDirectOnly
            TelegramRouteMode.DIRECT_FIRST -> R.id.networkDirectFirst
            TelegramRouteMode.NODE_FIRST -> R.id.networkNodeFirst
            TelegramRouteMode.NODE_ONLY -> R.id.networkNodeOnly
        })
        host.setText(saved.host)
        port.setText(saved.port.takeIf { it > 0 }?.toString().orEmpty())
        nodeKinds.check(if (settings.nodeKind() == TelegramNodeKind.BUILTIN) R.id.networkNodeBuiltin else R.id.networkNodeHttp)
        renderMode()
        resetResults()
        modes.setOnCheckedChangeListener { _, _ -> renderMode(); onEdit() }
        nodeKinds.setOnCheckedChangeListener { _, _ -> renderMode(); onEdit() }
        findViewById<Button>(R.id.btnNetworkTdlib).setOnClickListener {
            startActivity(android.content.Intent(this, TdlibActivity::class.java))
        }
        findViewById<Button>(R.id.btnNetworkBuiltinManage).setOnClickListener {
            startActivity(android.content.Intent(this, ClashProxyActivity::class.java))
        }
        host.doAfterTextChanged { onEdit() }
        port.doAfterTextChanged { onEdit() }
        save.setOnClickListener { saveRoute() }
        check.setOnClickListener { startCheck() }
        targets.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>) = Unit
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                val current = targets.getItemAtPosition(position) as DiagnosticChoice
                if (current != selectedTarget) resetResults()
                selectedTarget = current
            }
        }
    }

    private fun mode() = when (modes.checkedRadioButtonId) {
        R.id.networkDirectFirst -> TelegramRouteMode.DIRECT_FIRST
        R.id.networkNodeFirst -> TelegramRouteMode.NODE_FIRST
        R.id.networkNodeOnly -> TelegramRouteMode.NODE_ONLY
        else -> TelegramRouteMode.DIRECT_ONLY
    }

    private fun builtin() = nodeKinds.checkedRadioButtonId == R.id.networkNodeBuiltin

    private fun renderBuiltinStatus() {
        val status = findViewById<TextView>(R.id.networkBuiltinStatus)
        status.text = when {
            !ClashCore.available(this) -> getString(R.string.network_builtin_unsupported)
            !ClashProfile.exists(this) -> getString(R.string.network_builtin_none)
            else -> getString(R.string.network_builtin_ready,
                getString(if (ClashProfile.fromSubscription(this)) R.string.clash_source_url else R.string.clash_source_inline),
                java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                    .format(java.util.Date(ClashProfile.updatedAt(this))))
        }
    }

    private fun renderMode() {
        val mode = mode()
        findViewById<View>(R.id.networkNodeFields).isVisible = mode != TelegramRouteMode.DIRECT_ONLY
        findViewById<View>(R.id.networkHttpFields).isVisible = !builtin()
        findViewById<View>(R.id.networkBuiltinFields).isVisible = builtin()
        findViewById<TextView>(R.id.networkModeDetail).setText(when (mode) {
            TelegramRouteMode.DIRECT_ONLY -> R.string.network_direct_only_detail
            TelegramRouteMode.DIRECT_FIRST -> R.string.network_direct_first_detail
            TelegramRouteMode.NODE_FIRST -> R.string.network_node_first_detail
            TelegramRouteMode.NODE_ONLY -> R.string.network_node_only_detail
        })
    }

    private fun draft(): TelegramRouteConfig? = try {
        // 内置代理不需要填写地址，保留已存的 HTTP 代理地址以便切回。
        if (builtin() && mode() != TelegramRouteMode.DIRECT_ONLY) settings.read().copy(mode = mode())
        else if (mode() == TelegramRouteMode.DIRECT_ONLY) {
            // Retain a usable optional node, but allow direct even after an incomplete node edit.
            try { parseTelegramRouteConfig(mode(), host.text.toString(), port.text.toString()) }
            catch (_: IllegalArgumentException) { parseTelegramRouteConfig(mode(), "", "") }
        } else parseTelegramRouteConfig(mode(), host.text.toString(), port.text.toString())
    } catch (e: IllegalArgumentException) {
        showValidationError(e.message)
        null
    }

    private fun showValidationError(message: String?) {
        feedback.renderFieldFeedback(message, FieldFeedback.ERROR)
        feedback.post {
            feedback.requestRectangleOnScreen(android.graphics.Rect(0, 0, feedback.width, feedback.height))
        }
    }

    private fun onEdit() {
        resetResults()
        feedback.renderFieldFeedback(null)
    }

    private fun saveRoute() {
        val config = draft() ?: return
        if (builtin() && config.mode != TelegramRouteMode.DIRECT_ONLY) {
            if (!ClashCore.available(this)) return showValidationError(getString(R.string.network_builtin_unsupported))
            if (!ClashProfile.exists(this)) return showValidationError(getString(R.string.clash_need_profile))
            settings.saveBuiltin(config.mode)
            feedback.renderFieldFeedback(getString(R.string.network_saved), FieldFeedback.SUCCESS)
            return
        }
        try {
            settings.save(config)
        } catch (_: Exception) {
            feedback.renderFieldFeedback(getString(R.string.network_save_error), FieldFeedback.ERROR)
            return
        }
        host.setText(config.host)
        port.setText(config.port.takeIf { it > 0 }?.toString().orEmpty())
        feedback.renderFieldFeedback(getString(R.string.network_saved), FieldFeedback.SUCCESS)
    }

    private fun resetResults() {
        rows.forEach { (stage, _) -> render(stage, getString(R.string.network_pending), FieldFeedback.INFO) }
        check.setText(R.string.network_check_action)
    }

    private fun render(stage: NetworkCheckStage, message: String, tone: FieldFeedback) {
        rows.getValue(stage).renderFieldFeedback(getString(R.string.network_check_row, getString(stage.title), message), tone)
    }

    private fun setChecking(running: Boolean) {
        for (i in 0 until modes.childCount) modes.getChildAt(i).isEnabled = !running
        for (i in 0 until nodeKinds.childCount) nodeKinds.getChildAt(i).isEnabled = !running
        host.isEnabled = !running
        port.isEnabled = !running
        save.isEnabled = !running
        targets.isEnabled = !running
        check.isEnabled = !running
        check.setText(if (running) R.string.network_check_busy else R.string.network_check_again)
    }

    private fun startCheck() {
        if (probe != null) return
        val config = draft() ?: return
        val kindChanged = config.mode != TelegramRouteMode.DIRECT_ONLY &&
            builtin() != (settings.nodeKind() == TelegramNodeKind.BUILTIN)
        if (config != settings.read() || kindChanged) {
            showValidationError(getString(R.string.network_unsaved))
            return
        }
        val choice = targets.selectedItem as? DiagnosticChoice ?: return
        val token = if (choice.history) ForwardingRoutes.historyBotToken(this) else ForwardingRoutes.botToken(this)
        val session = DeviceTelegramProbe(applicationContext)
        probe = session
        resetResults()
        setChecking(true)
        worker = Thread({
            try {
                TelegramNetworkDiagnostics(applicationContext, session).check(token, choice.chatId) { stage, message, tone ->
                    runOnUiThread { if (!isFinishing && !isDestroyed && probe === session) render(stage, message, tone) }
                }
            } catch (_: CancellationException) {
                // Leaving this screen cancels the snapshot and invalidates all callbacks.
            } finally {
                runOnUiThread {
                    if (probe === session) {
                        probe = null
                        worker = null
                        if (!isFinishing && !isDestroyed) {
                            setChecking(false)
                            renderLastUpload()
                        }
                    }
                }
            }
        }, "telegram-network-check").also { it.start() }
    }

    private fun renderLastUpload() {
        val route = settings.lastUploadRoute()
        findViewById<TextView>(R.id.networkLastUpload).text = if (route == null) getString(R.string.network_last_upload_unknown)
            else getString(R.string.network_last_upload, route.label(this))
    }

    private fun renderCurrentNetwork() {
        val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        val transports = listOf(
            NetworkCapabilities.TRANSPORT_VPN to R.string.network_bearer_vpn,
            NetworkCapabilities.TRANSPORT_WIFI to R.string.network_bearer_wifi,
            NetworkCapabilities.TRANSPORT_CELLULAR to R.string.network_bearer_mobile,
            NetworkCapabilities.TRANSPORT_ETHERNET to R.string.network_bearer_ethernet,
            NetworkCapabilities.TRANSPORT_BLUETOOTH to R.string.network_bearer_bluetooth
        ).filter { capabilities?.hasTransport(it.first) == true }.map { getString(it.second) }
        val summary = when {
            capabilities == null -> getString(R.string.network_bearer_none)
            transports.isEmpty() -> getString(R.string.network_bearer_other)
            else -> transports.joinToString(" + ")
        }
        findViewById<TextView>(R.id.networkCurrentBearer).text = getString(R.string.network_current_bearer, summary)
    }

    override fun onStart() {
        super.onStart()
        if (!::settings.isInitialized) return
        renderCurrentNetwork()
        if (!networkCallbackRegistered) {
            networkCallbackRegistered = runCatching {
                connectivity.registerDefaultNetworkCallback(networkUpdates)
                true
            }.getOrDefault(false)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!::settings.isInitialized) return
        renderLastUpload()
        renderBuiltinStatus()
        val choices = diagnosticChoices(this)
        val selection = choices.indexOf(selectedTarget).coerceAtLeast(0)
        targets.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, choices).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        targets.setSelection(selection)
    }

    override fun onStop() {
        if (::settings.isInitialized && networkCallbackRegistered) {
            runCatching { connectivity.unregisterNetworkCallback(networkUpdates) }
            networkCallbackRegistered = false
        }
        if (probe != null) {
            val session = probe
            probe = null
            session?.cancel()
            worker?.interrupt()
            worker = null
            setChecking(false)
            resetResults()
        }
        super.onStop()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        GlassWindowHelper.dismissKeyboardOnOutsideTap(this, event)
        return super.dispatchTouchEvent(event)
    }
}
