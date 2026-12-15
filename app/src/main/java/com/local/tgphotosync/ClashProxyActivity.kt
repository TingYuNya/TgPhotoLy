package com.local.tgphotosync

import android.content.ActivityNotFoundException
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/** 内置代理管理页：导入订阅 / 节点 / 二维码，选择节点并测速。 */
internal class ClashProxyActivity : AppCompatActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var input: EditText
    private lateinit var feedback: TextView
    private lateinit var summary: TextView
    private lateinit var nodesSummary: TextView
    private lateinit var nodes: RadioGroup
    private lateinit var actions: List<Button>
    // 测速结果：毫秒，-1 表示不通。多个线程同时写入。
    private val delays = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private var current: ClashNodes? = null
    private var rendering = false

    private val scanner = registerForActivityResult(ScanContract()) { result ->
        result.contents?.let(::importText)
    }

    private val imagePicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) runTask { decodeQr(this, uri)?.also { runOnUiThread { importText(it) } } ?: throw IOException(getString(R.string.clash_qr_empty)) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_clash_proxy)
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
        update.setOnClickListener { ClashProfile.subscriptionUrl(this)?.let { importSubscription(it) } }
        clear.setOnClickListener {
            ClashCore.stop()
            ClashProfile.clear(this)
            current = null
            delays.clear()
            show(getString(R.string.clash_cleared), FieldFeedback.SUCCESS)
            render()
        }
        test.setOnClickListener { testAll() }
        nodes.setOnCheckedChangeListener { group, id ->
            if (rendering || id == View.NO_ID) return@setOnCheckedChangeListener
            val name = group.findViewById<RadioButton>(id)?.tag as? String ?: return@setOnCheckedChangeListener
            runTask {
                ClashCore.select(this, name)
                current = ClashCore.nodes(this)
                runOnUiThread { show(getString(R.string.clash_selected, name), FieldFeedback.SUCCESS) }
            }
        }
        render()
        if (ClashProfile.exists(this)) loadNodes()
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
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
            is ClashImport.Inline -> runTask { apply(parsed, null) }
        }
    }

    private fun importSubscription(url: String) {
        show(getString(R.string.clash_downloading), FieldFeedback.INFO)
        runTask { apply(ClashProfile.download(url), url) }
    }

    /** 保存后重启核心，以核心实际识别出的节点数为准。 */
    private fun apply(content: ClashImport.Inline, url: String?) {
        if (!ClashProfile.save(this, content, url)) throw IOException(getString(R.string.sources_save_failed))
        runOnUiThread { show(getString(R.string.clash_starting), FieldFeedback.INFO) }
        ClashCore.restart(this)
        val loaded = ClashCore.nodes(this)
        if (loaded.all.isEmpty()) throw IOException(getString(R.string.clash_no_nodes))
        current = loaded
        delays.clear()
        runOnUiThread {
            input.text = null
            show(getString(R.string.clash_imported, loaded.all.size), FieldFeedback.SUCCESS)
        }
    }

    private fun loadNodes() = runTask(quiet = true) { current = ClashCore.nodes(this) }

    private fun testAll() {
        val names = current?.all ?: return
        show(getString(R.string.clash_testing), FieldFeedback.INFO)
        runTask {
            // 并行测速，最多同时 8 个，避免节点多时等太久。
            val pool = Executors.newFixedThreadPool(8)
            try {
                names.map { name -> pool.submit { delays[name] = ClashCore.delay(this, name) ?: -1 } }.forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
            runOnUiThread { show(null, FieldFeedback.INFO) }
        }
    }

    private fun runTask(quiet: Boolean = false, task: () -> Unit) {
        setBusy(true)
        worker.execute {
            try {
                task()
            } catch (error: IOException) {
                runOnUiThread { if (!quiet) show(error.message, FieldFeedback.ERROR) }
            } catch (_: InterruptedException) {
                // 页面关闭时后台任务被中断，直接结束，不能让异常漏出导致整个软件闪退。
            } catch (error: java.util.concurrent.ExecutionException) {
                val cause = error.cause ?: error
                runOnUiThread { if (!quiet) show(cause.message ?: cause.javaClass.simpleName, FieldFeedback.ERROR) }
            } catch (error: RuntimeException) {
                runOnUiThread { if (!quiet) show(error.message ?: error.javaClass.simpleName, FieldFeedback.ERROR) }
            } finally {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    setBusy(false)
                    render()
                }
            }
        }
    }

    private fun setBusy(busy: Boolean) {
        actions.forEach { it.isEnabled = !busy }
        for (i in 0 until nodes.childCount) nodes.getChildAt(i).isEnabled = !busy
    }

    private fun show(message: String?, tone: FieldFeedback) = feedback.renderFieldFeedback(message, tone)

    private fun render() {
        if (isFinishing || isDestroyed) return
        val exists = ClashProfile.exists(this)
        summary.text = if (!exists) getString(R.string.clash_profile_none) else getString(R.string.clash_profile_summary,
            getString(if (ClashProfile.fromSubscription(this)) R.string.clash_source_url else R.string.clash_source_inline),
            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ClashProfile.updatedAt(this))))
        findViewById<View>(R.id.btnClashUpdate).isVisible = ClashProfile.fromSubscription(this)
        findViewById<View>(R.id.btnClashClear).isVisible = exists
        val loaded = current
        findViewById<View>(R.id.clashNodesCard).isVisible = exists && loaded != null
        if (loaded == null) return
        nodesSummary.text = getString(R.string.clash_nodes_count, loaded.all.size, loaded.selected ?: "—")
        rendering = true
        nodes.removeAllViews()
        for (name in loaded.all) {
            val button = RadioButton(this).apply {
                id = View.generateViewId()
                tag = name
                minHeight = (48 * resources.displayMetrics.density).toInt()
                text = when {
                    !delays.containsKey(name) -> name
                    delays[name] == -1 -> getString(R.string.clash_delay_failed, name)
                    else -> getString(R.string.clash_delay_ms, name, delays[name])
                }
            }
            nodes.addView(button)
            if (name == loaded.selected) button.isChecked = true
        }
        rendering = false
    }
}

/** 从相册图片里识别二维码，不需要相机权限。 */
internal fun decodeQr(context: Context, uri: Uri): String? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2_000) sample *= 2
    val bitmap = context.contentResolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
    } ?: throw IOException(context.getString(R.string.clash_qr_failed))
    try {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val source = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
        val hints = mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE), DecodeHintType.TRY_HARDER to true)
        for (binary in listOf(BinaryBitmap(HybridBinarizer(source)), BinaryBitmap(GlobalHistogramBinarizer(source)))) {
            try {
                return MultiFormatReader().decode(binary, hints).text
            } catch (_: NotFoundException) {
            }
        }
        return null
    } finally {
        bitmap.recycle()
    }
}
