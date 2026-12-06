package com.local.tgphotosync

import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

private data class HomeCountFixture(val name: String, val collection: Uri, val mime: String, val path: String, val data: ByteArray)

internal fun checkHomeSyncCounts(test: Instrumentation, output: Bundle) {
    val ctx = test.targetContext
    val resolver = ctx.contentResolver
    check(Build.HARDWARE == "ranchu" && ctx.packageName == "com.local.tgphotosync.preview" && Build.VERSION.SDK_INT >= 31)
    check(Settings.Global.getInt(resolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(ctx.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
    check(MainActivity.hasFullMediaAccess(ctx) && RecordingLibrary.granted(ctx))
    val movie = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
        "TgPhotoLyQA/tgphoto-newer.mp4")
    check(movie.length() in 1..100_000) { "请预置离线合成视频" }
    val video = movie.readBytes()
    val jpeg = ByteArrayOutputStream().use { stream ->
        val image = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        try { check(image.compress(Bitmap.CompressFormat.JPEG, 90, stream)) } finally { image.recycle() }
        stream.toByteArray()
    }
    val id = UUID.randomUUID().toString()
    val token = "100000091:OnlyForOfflineFixture${id.replace("-", "")}"
    val target = "-1000000000138"
    val prefix = "tg-home-count-${id.take(8)}"
    val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
    val fixtures = buildList {
        add(HomeCountFixture("$prefix.jpg", MediaStore.Images.Media.getContentUri(volume), "image/jpeg", "DCIM/Camera/", jpeg))
        repeat(2) { index ->
            add(HomeCountFixture("$prefix-$index.mp4", MediaStore.Video.Media.getContentUri(volume), "video/mp4", "DCIM/Camera/", video))
        }
        repeat(3) { index ->
            add(HomeCountFixture("$prefix-$index.wav", MediaStore.Audio.Media.getContentUri(volume), "audio/wav",
                "Recordings/Tencent/MobileQQ/", homeAudioFixture(index + 20)))
        }
    }
    val expected = fixtures.mapTo(HashSet()) { it.name }
    val requests = CopyOnWriteArrayList<String>()
    interceptOfflineTelegram { url, _, body ->
        check(url.path.startsWith("/bot$token/"))
        val wire = body.toString(Charsets.ISO_8859_1.name())
        when (url.path.substringAfterLast('/')) {
            "sendMessage" -> check(wire.substringAfter("chat_id=").substringBefore('&') == target)
            "sendDocument" -> {
                check(wire.contains("name=\"chat_id\"\r\n\r\n$target\r\n"))
                val file = wire.substringAfter("filename=\"").substringBefore('"')
                requests.add(file)
                check(file in expected)
            }
            else -> error("收到意外的离线请求")
        }
    }

    val rows = mutableListOf<Uri>()
    val previousPhotos = RealtimePhotoSources.load(ctx)
    val serviceClass = SyncService::class.java
    val serviceField = serviceClass.getDeclaredField("activeService").apply { isAccessible = true }
    val queue = serviceClass.getDeclaredField("queue").apply { isAccessible = true }.get(null) as ExecutorService
    val retryField = serviceClass.getDeclaredField("connectionRetry\$delegate").apply { isAccessible = true }
    fun await(label: String, predicate: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + 35_000L
        while (!predicate()) {
            check(SystemClock.elapsedRealtime() < until) {
                "$label 超时 / ${SyncService.snapshot.displayDetail} / ${RecordingService.progress} / $requests"
            }
            Thread.sleep(80)
        }
    }
    fun tapButton(activity: MainActivity) = test.runOnMainSync {
        val btn = activity.findViewById<Button>(R.id.btnOverviewRealtime)
        check(btn.isShown && btn.isEnabled && btn.performClick())
    }
    fun start(activity: MainActivity) {
        val release = CountDownLatch(1)
        queue.submit { check(release.await(40, TimeUnit.SECONDS)) }
        try {
            tapButton(activity)
            await("相册服务开启") { SyncService.snapshot.running && serviceField.get(null) != null }
            retryField.set(serviceField.get(null), lazyOf(TelegramConnectionRetry({})))
        } finally {
            release.countDown()
        }
        await("相册与录音已就绪") { SyncService.snapshot.scanComplete && HomeRecordingSync.isReady(ctx) }
    }
    fun stopFinished() = SyncService.awaitStoppedForRules(0) &&
        !HomeRecordingSync.isActive(ctx) && RecordingService.activeSession == null
    fun visibleText(view: View): Sequence<String> {
        if (!view.isShown) return emptySequence()
        if (view is TextView) return sequenceOf(view.text.toString())
        if (view !is ViewGroup) return emptySequence()
        return (0 until view.childCount).asSequence().flatMap { visibleText(view.getChildAt(it)) }
    }
    fun checkCounts(activity: MainActivity, photos: Int, videos: Int, audio: Int) {
        val expectedCounts = "本次已同步 $photos 张照片、$videos 个视频、$audio 条录音"
        await(expectedCounts) {
            var match = false
            test.runOnMainSync {
                val button = activity.findViewById<Button>(R.id.btnOverviewRealtime)
                val counts = activity.findViewById<TextView>(R.id.tvHomeSessionCounts)
                match = button.text.toString().lines().first() == "暂停同步" && counts.isShown &&
                    counts.text.toString() == expectedCounts
            }
            match
        }
        test.runOnMainSync {
            val texts = visibleText(activity.findViewById(R.id.homeScreen)).toList()
            check(texts.count { it == expectedCounts } == 1)
            check(texts.none { "监听" in it || "锁屏测试" in it }) { "主页显示了调试状态：$texts" }
        }
    }

    var home: MainActivity? = null
    try {
        check(ForwardingRoutes.saveBotToken(ctx, token, history = false))
        check(RealtimeSyncSettings.setTarget(ctx, target, token))
        check(RealtimePhotoSources.save(ctx, setOf(PhotoOrigin.CAMERA)))
        check(HomeRecordingSync.setSelected(ctx, setOf(HomeRecordingOrigin.QQ)))
        val activity = test.startActivitySync(Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(MainActivity.EXTRA_OPEN_HOME, true)) as MainActivity
        home = activity
        test.runOnMainSync { check(activity.findViewById<Button>(R.id.btnOverviewRealtime).text.toString() == "实时同步") }
        start(activity)
        checkCounts(activity, 0, 0, 0)
        // 开启后按钮第二行显示「已开启 时:分:秒」，并随时间递增。
        val elapsedPattern = Regex("已开启 (\\d{2}):(\\d{2}):(\\d{2})")
        fun elapsedSeconds(): Long? {
            var text = ""
            test.runOnMainSync { text = activity.findViewById<Button>(R.id.btnOverviewRealtime).text.toString() }
            val lines = text.lines()
            if (lines.size != 2 || lines[0] != "暂停同步") return null
            val (h, m, s) = elapsedPattern.matchEntire(lines[1])?.destructured ?: return null
            return h.toLong() * 3_600 + m.toLong() * 60 + s.toLong()
        }
        var firstElapsed: Long? = null
        await("按钮显示已开启时长") { elapsedSeconds()?.also { firstElapsed = it } != null }
        await("已开启时长随时间递增") { (elapsedSeconds() ?: -1L) >= checkNotNull(firstElapsed) + 2 }
        output.putString("home_elapsed_timer", "PASS: running button shows 已开启 HH:MM:SS on a second line and it advances")
        for (fixture in fixtures) {
            val uri = checkNotNull(resolver.insert(fixture.collection, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fixture.name)
                put(MediaStore.MediaColumns.MIME_TYPE, fixture.mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, fixture.path)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
            rows.add(uri)
            checkNotNull(resolver.openOutputStream(uri)).use { it.write(fixture.data) }
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
        }
        checkCounts(activity, 1, 2, 3)
        check(requests.toSet() == expected && requests.size == expected.size)
        tapButton(activity)
        await("主页实时同步已停止", ::stopFinished)
        start(activity)
        checkCounts(activity, 0, 0, 0)
        check(requests.toSet() == expected && requests.size == expected.size)
        output.putString("home_sync_counts", "PASS: 1 photo, 2 videos, 3 audio files officially confirmed; new session showed 0/0/0; no test or listening prompt on home")
    } finally {
        HomeRecordingSync.stop(ctx)
        if (SyncService.snapshot.running) SyncService.pause(ctx)
        await("清理主页实时同步", ::stopFinished)
        test.runOnMainSync { home?.finish() }
        rows.forEach { resolver.delete(it, null, null) }
        RealtimePhotoSources.save(ctx, previousPhotos)
        HomeRecordingSync.setSelected(ctx, emptySet())
    }
}
