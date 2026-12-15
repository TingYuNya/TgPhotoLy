package com.local.tgphotosync

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import rikka.shizuku.Shizuku
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 读取录音机锁定录音的准备情况，按引导顺序排列。 */
internal enum class LockedRecordingState {
    /** 没装 Shizuku。 */
    NOT_INSTALLED,
    /** 装了但没启动（手机重启后需要重新启动）。 */
    NOT_RUNNING,
    /** Shizuku 版本太旧，不支持。 */
    TOO_OLD,
    /** 还没允许本软件使用 Shizuku。 */
    NO_PERMISSION,
    /** 可以读取。 */
    READY
}

/** Shizuku 暂时不可用，带给用户看的原因。 */
internal class LockedRecordingsUnavailable(message: String) : IOException(message)

/**
 * 录音机自己录的录音（Android/data/com.android.soundrecorder/files）。
 * 安卓 11 起普通 App 读不到，借助用户手动启动的 Shizuku 以 shell 身份只读访问。
 * 用户在授权引导页主动开启后才使用；Shizuku 掉线时暂停这一部分，其他录音照常发送。
 */
internal object LockedRecordings {
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val SCHEME = "tgphotosync-recorder"
    private const val PREFS = "locked_recordings"
    private const val KEY_ENABLED = "enabled"
    private const val BIND_TIMEOUT_MS = 15_000L
    const val PERMISSION_REQUEST = 4107

    /** 离线检查替换的文件来源。 */
    interface Source {
        fun state(context: Context): LockedRecordingState
        fun list(context: Context): List<String>
        fun open(context: Context, relativePath: String): InputStream?
    }

    @Volatile internal var source: Source = ShizukuSource

    fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean): Boolean =
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).commit().also {
            if (it) SyncService.requestRecordingScan()
            if (it && !enabled) ShizukuSource.release()
        }

    fun state(context: Context): LockedRecordingState = source.state(context)

    /** 录音机里的录音。编号用「文件名 + 大小」，与从录音机分享过来的同一条录音一致，避免重复发送。 */
    fun files(context: Context): List<RecordingDocument> {
        when (source.state(context)) {
            LockedRecordingState.READY -> Unit
            LockedRecordingState.NOT_INSTALLED, LockedRecordingState.NOT_RUNNING ->
                throw LockedRecordingsUnavailable("录音机录音暂停：Shizuku 没有运行，手机重启后要在 Shizuku 里重新启动")
            LockedRecordingState.TOO_OLD -> throw LockedRecordingsUnavailable("录音机录音暂停：Shizuku 版本太旧，请更新")
            LockedRecordingState.NO_PERMISSION -> throw LockedRecordingsUnavailable("录音机录音暂停：Shizuku 授权已取消，请重新授权")
        }
        return source.list(context).mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size != 3) return@mapNotNull null
            val relative = parts[0]
            val name = relative.substringAfterLast('/')
            val size = parts[1].toLongOrNull() ?: return@mapNotNull null
            val modified = parts[2].toLongOrNull() ?: return@mapNotNull null
            if (!acceptsRecording(name) || size <= 0) return@mapNotNull null
            RecordingDocument(Uri.Builder().scheme(SCHEME).authority("files").appendPath(relative).build(),
                recorderDocumentId(name, size), name, size, modified, origin = RecordingKind.RECORDER)
        }
    }

    fun open(context: Context, uri: Uri): InputStream {
        val relative = uri.pathSegments.firstOrNull() ?: throw IOException("录音机录音路径无效")
        return source.open(context, relative) ?: throw IOException("录音机录音已不存在或无法读取")
    }

    internal fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private object ShizukuSource : Source {
        @Volatile private var service: IRecorderFiles? = null
        @Volatile private var args: Shizuku.UserServiceArgs? = null

        private fun args(context: Context): Shizuku.UserServiceArgs = args ?: Shizuku.UserServiceArgs(
            ComponentName(context.packageName, RecorderFileService::class.java.name)
        ).daemon(false).processNameSuffix("recorder").tag("recorder-files").version(1)
            .debuggable(context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
            .also { args = it }
        private val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                service = binder?.takeIf { it.pingBinder() }?.let(IRecorderFiles.Stub::asInterface)
                bound?.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                service = null
            }
        }
        @Volatile private var bound: CountDownLatch? = null

        override fun state(context: Context): LockedRecordingState {
            val running = try { Shizuku.pingBinder() } catch (_: RuntimeException) { false }
            if (!running) {
                val installed = try {
                    context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0); true
                } catch (_: PackageManager.NameNotFoundException) { false }
                return if (installed) LockedRecordingState.NOT_RUNNING else LockedRecordingState.NOT_INSTALLED
            }
            return try {
                when {
                    Shizuku.isPreV11() || Shizuku.getVersion() < 11 -> LockedRecordingState.TOO_OLD
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> LockedRecordingState.NO_PERMISSION
                    else -> LockedRecordingState.READY
                }
            } catch (_: RuntimeException) {
                LockedRecordingState.NOT_RUNNING
            }
        }

        override fun list(context: Context): List<String> = call(context) { it.list() }

        override fun open(context: Context, relativePath: String): InputStream? =
            call(context) { it.open(relativePath) }?.let(ParcelFileDescriptor::AutoCloseInputStream)

        private fun <T> call(context: Context, block: (IRecorderFiles) -> T): T {
            val remote = connect(context)
            return try {
                block(remote)
            } catch (error: RemoteException) {
                service = null
                throw LockedRecordingsUnavailable("录音机录音暂时无法读取，稍后自动重试")
            } catch (error: RuntimeException) {
                throw LockedRecordingsUnavailable("录音机录音暂时无法读取：${error.javaClass.simpleName}")
            }
        }

        /** 在后台线程等待服务连上；回调在主线程，主线程不能调用这里。 */
        @Synchronized private fun connect(context: Context): IRecorderFiles {
            service?.takeIf { it.asBinder().pingBinder() }?.let { return it }
            val latch = CountDownLatch(1)
            bound = latch
            try {
                Shizuku.bindUserService(args(context), connection)
            } catch (error: RuntimeException) {
                throw LockedRecordingsUnavailable("无法启动录音机读取服务：${error.javaClass.simpleName}")
            }
            if (!latch.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) throw LockedRecordingsUnavailable("录音机读取服务启动超时，稍后自动重试")
            return service ?: throw LockedRecordingsUnavailable("录音机读取服务未能启动，稍后自动重试")
        }

        fun release() {
            val current = args
            if (service == null || current == null) return
            try {
                Shizuku.unbindUserService(current, connection, true)
            } catch (_: RuntimeException) {
            }
            service = null
        }
    }
}

/** 录音机录音与分享过来的录音共用的编号：文件名 + 大小。 */
internal fun recorderDocumentId(name: String, size: Long) = "recorder:$name:$size"
