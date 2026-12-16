package com.local.tgphotosync

import android.content.ActivityNotFoundException
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.io.File
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

/** 内置代理管理页：导入订阅 / 节点 / 二维码，选择节点并测速。 */
internal class ClashProxyActivity : AppCompatActivity() {
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TgPhotoLy-clash-ui").apply { isDaemon = true }
    }
    private val busyTasks = AtomicInteger(0)
    private lateinit var input: EditText
    private lateinit var feedback: TextView
    private lateinit var summary: TextView
    private lateinit var nodesSummary: TextView
    private lateinit var nodes: RadioGroup
    private lateinit var actions: List<Button>
    // 测速结果：毫秒，-1 表示不通。多个线程同时写入。
    private val delays = ConcurrentHashMap<String, Int>()
    @Volatile private var current: ClashNodes? = null
    private var renderedNodeNames: List<String> = emptyList()
    private var rendering = false

    private val scanner = registerForActivityResult(ScanContract()) { result ->
        result.contents?.let(::importText)
    }

    private val imagePicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            val app = applicationContext
            runTask {
                val decoded = decodeQr(app, uri) ?: throw IOException(app.getString(R.string.clash_qr_empty))
                importDecodedOnWorker(app, decoded)
            }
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
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_clash_proxy)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            findViewById<View>(android.R.id.content).importantForContentCapture =
                View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        GlassWindowHelper.enableEdgeToEdge(this)
        bindPageNavigation(R.id.btnClashBack, R.id.clashContent)
        input = findViewById(R.id.clashImportText)
        feedback = findViewById(R.id.clashFeedback)
        summary = findViewById(R.id.clashProfileSummary)
        nodesSummary = findViewById(R.id.clashNodesSummary)
        nodes = findViewById(R.id.clashNodes)
        val import = findViewById<Button>(R.id.btnClashImport)
        val scan = findViewById<Button>(R.id.btnClashScan)
        val image = findViewById<Button>(R.id.btnClashImage)
        val update = findViewById<Button>(R.id.btnClashUpdate)
        val clear = findViewById<Button>(R.id.btnClashClear)
        val test = findViewById<Button>(R.id.btnClashTest)
        actions = listOf(import, scan, image, update, clear, test)
        import.setOnClickListener { importText(input.text.toString()) }
        scan.setOnClickListener {
            try {
                scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setPrompt(getString(R.string.clash_scan_prompt)).setBeepEnabled(false).setOrientationLocked(false))
            } catch (_: ActivityNotFoundException) {
                show(getString(R.string.clash_camera_missing), FieldFeedback.ERROR)
            }
        }
        image.setOnClickListener { imagePicker.launch("image/*") }
        update.setOnClickListener {
            val app = applicationContext
            runTask {
                val url = ClashProfile.subscriptionUrl(app)
                    ?: throw IOException("无法读取已保存的订阅链接，请在手机解锁后重试或重新导入。")
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) show(getString(R.string.clash_downloading), FieldFeedback.INFO)
                }
                apply(app, ClashProfile.download(url), url)
            }
        }
        clear.setOnClickListener {
            val app = applicationContext
            runTask {
                ClashCore.stop()
                ClashProfile.clear(app)
                current = null
                delays.clear()
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        show(getString(R.string.clash_cleared), FieldFeedback.SUCCESS)
                    }
                }
            }
        }
        test.setOnClickListener { testAll() }
        nodes.setOnCheckedChangeListener { group, id ->
            if (rendering || id == View.NO_ID) return@setOnCheckedChangeListener
            val name = group.findViewById<RadioButton>(id)?.tag as? String ?: return@setOnCheckedChangeListener
            val app = applicationContext
            runTask {
                ClashCore.select(app, name)
                current = ClashCore.nodes(app)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        show(getString(R.string.clash_selected, name), FieldFeedback.SUCCESS)
                    }
                }
            }
        }
        render()
        if (ClashProfile.exists(applicationContext)) loadNodes()
    }

    override fun onDestroy() {
        worker.shutdownNow()
        if (ClashCore.isRunning && !SyncService.snapshot.running) {
            Thread({ runCatching { ClashCore.stop() } }, "TgPhotoLy-clash-stop").apply { isDaemon = true }.start()
        }
        super.onDestroy()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        GlassWindowHelper.dismissKeyboardOnOutsideTap(this, event)
        return super.dispatchTouchEvent(event)
    }

    private fun importText(raw: String) {
        when (val parsed = ClashProfile.classify(raw)) {
            is ClashImport.Unsupported -> {
                // MTProxy 链接交给增强通道。
                if (parseMtProxyLink(raw) != null) {
                    startActivity(android.content.Intent(this, TdlibActivity::class.java).putExtra(TdlibActivity.EXTRA_LINK, raw.trim()))
                    input.text = null
                } else {
                    show(parsed.reason, FieldFeedback.ERROR)
                }
            }
            is ClashImport.Subscription -> importSubscription(parsed.url)
            is ClashImport.Inline -> {
                val app = applicationContext
                runTask { apply(app, parsed, null) }
            }
        }
    }

    /** 在单一后台任务中串行完成二维码内容分类、下载与应用，避免嵌套任务导致忙碌状态竞态。 */
    private fun importDecodedOnWorker(app: Context, raw: String) {
        when (val parsed = ClashProfile.classify(raw)) {
            is ClashImport.Unsupported -> {
                if (parseMtProxyLink(raw) != null) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            startActivity(android.content.Intent(this, TdlibActivity::class.java).putExtra(TdlibActivity.EXTRA_LINK, raw.trim()))
                            input.text = null
                        }
                    }
                } else {
                    throw IOException(parsed.reason)
                }
            }
            is ClashImport.Subscription -> {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) show(getString(R.string.clash_downloading), FieldFeedback.INFO)
                }
                apply(app, ClashProfile.download(parsed.url), parsed.url)
            }
            is ClashImport.Inline -> apply(app, parsed, null)
        }
    }

    private fun importSubscription(url: String) {
        show(getString(R.string.clash_downloading), FieldFeedback.INFO)
        val app = applicationContext
        runTask { apply(app, ClashProfile.download(url), url) }
    }

    /** 保存前先备份旧配置，若新配置无法启动或没有节点则自动回滚，避免清空原本可用的节点。 */
    private fun apply(app: Context, content: ClashImport.Inline, url: String?) {
        val profileFile = ClashProfile.file(app)
        val oldBytes = if (profileFile.isFile) runCatching { profileFile.readBytes() }.getOrNull() else null
        val prefs = ClashProfile.prefs(app)
        val oldSource = prefs.getString("source", null)
        val oldUrl = prefs.getString("subscription_url", null)
        val oldUpdated = prefs.getLong("updated_at", 0L)

        if (!ClashProfile.save(app, content, url)) throw IOException(app.getString(R.string.sources_save_failed))
        try {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) show(getString(R.string.clash_starting), FieldFeedback.INFO)
            }
            ClashCore.restart(app)
            val loaded = ClashCore.nodes(app)
            if (loaded.all.isEmpty()) throw IOException(app.getString(R.string.clash_no_nodes))
            current = loaded
            delays.clear()
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    input.text = null
                    show(getString(R.string.clash_imported, loaded.all.size), FieldFeedback.SUCCESS)
                }
            }
        } catch (error: Throwable) {
            val restartCore = error !is InterruptedException && !isFinishing && !isDestroyed
            restoreBackup(app, oldBytes, oldSource, oldUrl, oldUpdated, restartCore)
            if (error is InterruptedException) Thread.currentThread().interrupt()
            throw error
        }
    }

    private fun restoreBackup(
        app: Context,
        oldBytes: ByteArray?,
        oldSource: String?,
        oldUrl: String?,
        oldUpdated: Long,
        restartCore: Boolean
    ) {
        val profileFile = ClashProfile.file(app)
        val prefs = ClashProfile.prefs(app)
        if (oldBytes != null && oldBytes.isNotEmpty()) {
            runCatching {
                profileFile.parentFile?.mkdirs()
                val partial = File(profileFile.path + ".part")
                var renamed = false
                try {
                    partial.writeBytes(oldBytes)
                    renamed = partial.renameTo(profileFile)
                } finally {
                    if (!renamed) partial.delete()
                }
                prefs.edit()
                    .putString("source", oldSource)
                    .putString("subscription_url", oldUrl)
                    .putLong("updated_at", oldUpdated)
                    .commit()
                if (restartCore) {
                    ClashCore.restart(app)
                    current = ClashCore.nodes(app)
                } else if (!SyncService.snapshot.running) {
                    ClashCore.stop()
                }
            }
        } else {
            runCatching {
                ClashCore.stop()
                ClashProfile.clear(app)
                current = null
            }
        }
    }

    private fun loadNodes() {
        val app = applicationContext
        runTask(quiet = true) { current = ClashCore.nodes(app) }
    }

    private fun testAll() {
        val names = current?.all ?: return
        show(getString(R.string.clash_testing), FieldFeedback.INFO)
        val app = applicationContext
        runTask {
            // 并行测速，最多同时 8 个，避免节点多时等太久。
            val pool = Executors.newFixedThreadPool(8) { runnable ->
                Thread(runnable, "TgPhotoLy-clash-delay").apply { isDaemon = true }
            }
            try {
                names.map { name -> pool.submit { delays[name] = ClashCore.delay(app, name) ?: -1 } }.forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) show(null, FieldFeedback.INFO)
            }
        }
    }

    private fun runTask(quiet: Boolean = false, task: () -> Unit) {
        if (isFinishing || isDestroyed || worker.isShutdown) return
        setBusy(busyTasks.incrementAndGet() > 0)
        try {
            worker.execute {
                try {
                    task()
                } catch (error: IOException) {
                    runOnUiThread { if (!quiet && !isFinishing && !isDestroyed) show(error.message, FieldFeedback.ERROR) }
                } catch (_: InterruptedException) {
                    // 页面关闭时后台任务被中断，直接结束，不能让异常漏出导致整个软件闪退。
                } catch (error: ExecutionException) {
                    val cause = error.cause ?: error
                    runOnUiThread {
                        if (!quiet && !isFinishing && !isDestroyed) {
                            show(cause.message ?: cause.javaClass.simpleName, FieldFeedback.ERROR)
                        }
                    }
                } catch (error: RuntimeException) {
                    runOnUiThread {
                        if (!quiet && !isFinishing && !isDestroyed) {
                            show(error.message ?: error.javaClass.simpleName, FieldFeedback.ERROR)
                        }
                    }
                } finally {
                    val stillBusy = busyTasks.decrementAndGet().coerceAtLeast(0) > 0
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        setBusy(stillBusy)
                        render()
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            val stillBusy = busyTasks.decrementAndGet().coerceAtLeast(0) > 0
            if (!isFinishing && !isDestroyed) setBusy(stillBusy)
        }
    }

    private fun setBusy(busy: Boolean) {
        actions.forEach { it.isEnabled = !busy }
        for (i in 0 until nodes.childCount) nodes.getChildAt(i).isEnabled = !busy
    }

    private fun show(message: String?, tone: FieldFeedback) = feedback.renderFieldFeedback(message, tone)

    private fun render() {
        if (isFinishing || isDestroyed) return
        val app = applicationContext
        val exists = ClashProfile.exists(app)
        summary.text = if (!exists) getString(R.string.clash_profile_none) else getString(R.string.clash_profile_summary,
            getString(if (ClashProfile.fromSubscription(app)) R.string.clash_source_url else R.string.clash_source_inline),
            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ClashProfile.updatedAt(app))))
        findViewById<View>(R.id.btnClashUpdate).isVisible = ClashProfile.fromSubscription(app)
        findViewById<View>(R.id.btnClashClear).isVisible = exists
        val loaded = current
        findViewById<View>(R.id.clashNodesCard).isVisible = exists && loaded != null
        if (loaded == null) return
        nodesSummary.text = getString(R.string.clash_nodes_count, loaded.all.size, loaded.selected ?: "—")
        rendering = true
        val busy = busyTasks.get() > 0
        if (renderedNodeNames == loaded.all && nodes.childCount == loaded.all.size) {
            for (i in 0 until nodes.childCount) {
                val button = nodes.getChildAt(i) as? RadioButton ?: continue
                val name = loaded.all[i]
                button.text = formatNodeLabel(name)
                button.isEnabled = !busy
                if (name == loaded.selected && !button.isChecked) button.isChecked = true
            }
        } else {
            nodes.removeAllViews()
            renderedNodeNames = loaded.all
            val ink = ContextCompat.getColor(this, R.color.app_ink)
            val minTouchHeight = (48 * resources.displayMetrics.density).toInt()
            for (name in loaded.all) {
                val button = RadioButton(this).apply {
                    id = View.generateViewId()
                    tag = name
                    minHeight = minTouchHeight
                    setTextColor(ink)
                    isEnabled = !busy
                    text = formatNodeLabel(name)
                }
                nodes.addView(button)
                if (name == loaded.selected) button.isChecked = true
            }
        }
        rendering = false
    }

    private fun formatNodeLabel(name: String): String = when {
        !delays.containsKey(name) -> name
        delays[name] == -1 -> getString(R.string.clash_delay_failed, name)
        else -> getString(R.string.clash_delay_ms, name, delays[name])
    }
}

/** 从相册图片里识别二维码，不需要相机权限；使用 RGB_565 与 1280px 上限控制内存峰值。 */
internal fun decodeQr(context: Context, uri: Uri): String? {
    val resolver = context.applicationContext.contentResolver
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
        throw IOException(context.getString(R.string.clash_qr_failed))
    }
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1_280) sample *= 2
    val options = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.RGB_565
    }
    val bitmap = resolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, options)
    } ?: throw IOException(context.getString(R.string.clash_qr_failed))
    try {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0 || width.toLong() * height.toLong() > 2_000_000L) {
            throw IOException(context.getString(R.string.clash_qr_failed))
        }
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val source = RGBLuminanceSource(width, height, pixels)
        val hints = mapOf(DecodeHintType.TRY_HARDER to true)
        val reader = QRCodeReader()
        for (binary in listOf(BinaryBitmap(HybridBinarizer(source)), BinaryBitmap(GlobalHistogramBinarizer(source)))) {
            try {
                return reader.decode(binary, hints).text
            } catch (_: ReaderException) {
                reader.reset()
            }
        }
        return null
    } finally {
        bitmap.recycle()
    }
}
