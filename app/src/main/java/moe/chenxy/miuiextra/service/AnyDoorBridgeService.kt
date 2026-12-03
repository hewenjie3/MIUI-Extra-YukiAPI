package moe.chenxy.miuiextra.service

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import moe.chenxy.miuiextra.anydoor.AnyDoorBridgeState
import moe.chenxy.miuiextra.anydoor.AnyDoorBridgeToken
import moe.chenxy.miuiextra.anydoor.AnyDoorMediaItem
import moe.chenxy.miuiextra.anydoor.IAnyDoorBridge
import moe.chenxy.miuiextra.anydoor.IAnyDoorMediaProvider
import moe.chenxy.miuiextra.data.prefs.AnyDoorSettings
import java.io.File

/**
 * 任意门跨进程桥接服务（模块 App 内宿主）。
 *
 * 调用方限制：抓屏回传允许 SystemUI 与 system_server；媒体注册允许 `anydoor_target_list`
 * 内的应用；浮层与桥接同进程（uid 相同）直接放行。所有调用额外校验安装级 token。
 *
 * @author Art_Chen
 * @since 2026-12-02
 */
class AnyDoorBridgeService : Service() {

    private companion object {
        const val TAG = "Art_Chen"
        const val SYSTEMUI_PACKAGE = "com.android.systemui"
        const val PREVIEW_MAX_SIDE = 256
        const val MAX_SNAPSHOT_ITEMS = 60
        const val CAPTURE_DIR = "anydoor"
        const val CAPTURE_FILE = "capture_latest.png"
    }

    private enum class CallerKind { MEDIA, SCREENSHOT }

    /** 快照构建互斥标记：重绑可能连续触发注册，避免并发重复回查目标应用 */
    private val snapshotInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    private val binder = object : IAnyDoorBridge.Stub() {

        override fun registerMediaProvider(token: String?, provider: IAnyDoorMediaProvider?, sessionAt: Long) {
            if (provider == null || !verify(token, CallerKind.MEDIA)) return
            val packageName = callerPackage() ?: return
            AnyDoorBridgeState.installProvider(packageName, provider, sessionAt)
            // 快照必须异步：本调用发生在目标应用主线程的 onServiceConnected 内，
            // 同步回查会让 listMedia / fetchPreview 的等待串行叠加（6×1s+），直接卡死其主线程触发 ANR
            Thread({ takeSnapshot(packageName, provider) }, "anydoor-snapshot").start()
        }

        override fun pushSnapshot(token: String?, json: String?) {
            if (json == null || !verify(token, CallerKind.MEDIA)) return
            val packageName = callerPackage() ?: return
            val items = AnyDoorMediaItem.listFromJson(json).take(MAX_SNAPSHOT_ITEMS)
            AnyDoorBridgeState.replacePushedItems(packageName, items)
            Log.i(
                TAG,
                "[AnyDoor] pushed items=${items.size} from=$packageName " +
                    "candidates=" + items.take(20).joinToString(",") { "${it.width}x${it.height}o${it.origin}" },
            )
        }

        override fun pushPreview(token: String?, id: String?, data: ByteArray?) {
            if (id.isNullOrEmpty() || data == null || !verify(token, CallerKind.MEDIA)) return
            val packageName = callerPackage() ?: return
            AnyDoorBridgeState.putPushedPreview(packageName, id, data)
        }

        override fun pushMedia(token: String?, id: String?, data: ByteArray?) {
            if (id.isNullOrEmpty() || data == null || !verify(token, CallerKind.MEDIA)) return
            val packageName = callerPackage() ?: return
            AnyDoorBridgeState.putPushedMedia(packageName, id, data)
        }

        override fun pushComplete(token: String?) {
            if (!verify(token, CallerKind.MEDIA)) return
            val packageName = callerPackage() ?: return
            AnyDoorBridgeState.completePush(packageName)
        }

        override fun submitScreenshot(
            token: String?,
            width: Int,
            height: Int,
            pfd: ParcelFileDescriptor?,
        ) {
            if (pfd == null || !verify(token, CallerKind.SCREENSHOT)) return
            val bitmap = decodeScreenshot(pfd)
            if (bitmap != null) {
                Log.i(TAG, "[AnyDoor] screenshot decoded ${bitmap.width}x${bitmap.height}")
            }
            // 失败时同样发布 null，唤醒浮层等待方，避免其卡满超时
            AnyDoorBridgeState.publishScreenshot(bitmap)
        }

        override fun requestRender(token: String?, ids: List<String>?) {
            if (ids.isNullOrEmpty() || !verify(token, CallerKind.MEDIA)) return
            val provider = AnyDoorBridgeState.providerFor(callerPackage()) ?: return
            ids.forEach { id ->
                runCatching { provider.renderView(id, PREVIEW_MAX_SIDE) }
                    .getOrNull()
                    ?.let { AnyDoorBridgeState.putRender(id, it) }
            }
        }

        override fun openMedia(token: String?, id: String?): ParcelFileDescriptor? {
            if (id.isNullOrEmpty() || !verify(token, CallerKind.MEDIA)) return null
            val provider = AnyDoorBridgeState.providerFor(callerPackage()) ?: return null
            return runCatching { provider.fetchBytes(id) }.getOrNull()
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        Log.i(TAG, "[AnyDoor] onBind")
        return binder
    }

    /** token 与调用方身份双重校验；失败仅记录日志，不向调用方抛异常 */
    private fun verify(token: String?, kind: CallerKind): Boolean {
        val expected = AnyDoorBridgeToken.current(this)
        if (expected == null || token != expected) {
            Log.w(TAG, "[AnyDoor] reject: token mismatch, kind=$kind")
            return false
        }
        if (!isCallerAllowed(kind)) {
            Log.w(TAG, "[AnyDoor] reject: uid=${Binder.getCallingUid()}, kind=$kind")
            return false
        }
        return true
    }

    private fun isCallerAllowed(kind: CallerKind): Boolean {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid()) return true
        val packages = callingPackages(uid)
        return when (kind) {
            CallerKind.SCREENSHOT ->
                uid == Process.SYSTEM_UID || packages.contains(SYSTEMUI_PACKAGE)
            CallerKind.MEDIA -> packages.any { it in AnyDoorSettings.targetPackages(this) }
        }
    }

    private fun callingPackages(uid: Int): Set<String> =
        runCatching { packageManager.getPackagesForUid(uid)?.toSet().orEmpty() }
            .getOrDefault(emptySet())

    /** 当前调用方对应的目标应用包名；推送缓存与 provider 均按应用隔离 */
    private fun callerPackage(): String? {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid()) return null
        val targets = AnyDoorSettings.targetPackages(this)
        return callingPackages(uid).firstOrNull { it in targets }
    }

    /**
     * 注册即快照：注册瞬间同步拉取一次元数据与缩略图。
     *
     * 浮层拉起后目标应用立即 onPause 并可能被冻结，此后回查会阻塞或返回空，
     * 所以快照必须在这一刻完成；单条失败不影响其余候选。
     *
     * 若该应用已有新鲜推送则直接跳过：推送元数据与完整字节同时落地，是可直接导出的
     * 权威快照；回查只有缩略图，重绑时覆盖会让可导出候选变成导出失败。
     */
    private fun takeSnapshot(packageName: String, provider: IAnyDoorMediaProvider) {
        if (AnyDoorBridgeState.hasFreshPush(packageName)) {
            Log.i(TAG, "[AnyDoor] snapshot skipped: fresh push exists from=$packageName")
            return
        }
        // 重绑可能连续触发注册，同一时刻只允许一个快照线程，避免重复回查
        if (!snapshotInFlight.compareAndSet(false, true)) return
        try {
            val snapshot = AnyDoorBridgeState.buildSnapshot(provider, MAX_SNAPSHOT_ITEMS, PREVIEW_MAX_SIDE)
                ?: return
            AnyDoorBridgeState.publishPulled(packageName, snapshot)
            Log.i(
                TAG,
                "[AnyDoor] snapshot items=${snapshot.items.size}, previews=${snapshot.previews.size}, " +
                    "bytes=${snapshot.previews.values.sumOf { it.size }}",
            )
            // 候选摘要：尺寸@来源，用于核对最小尺寸过滤与来源分级（最多 20 条，避免多图长日志）
            Log.i(
                TAG,
                "[AnyDoor] candidates=" + snapshot.items.take(20)
                    .joinToString(",") { "${it.width}x${it.height}o${it.origin}" },
            )
        } finally {
            snapshotInFlight.set(false)
        }
    }

    /** 读取 PFD 并落盘到固定文件，再按屏幕尺寸采样解码；读取或解码失败返回 null */
    private fun decodeScreenshot(pfd: ParcelFileDescriptor): Bitmap? = runCatching {
        val bytes = ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
        // 浮层已退出时迟到的抓屏不再落盘，避免退出后残留临时文件
        if (AnyDoorBridgeState.isCaptureActive()) persistCapture(bytes)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }.onFailure { Log.w(TAG, "[AnyDoor] decode screenshot failed", it) }.getOrNull()

    /** 单文件覆盖保存，供整屏截图导出与退出清理；多次唤起不累积临时文件 */
    private fun persistCapture(bytes: ByteArray) {
        runCatching {
            val dir = File(cacheDir, CAPTURE_DIR).apply { mkdirs() }
            File(dir, CAPTURE_FILE).writeBytes(bytes)
        }.onFailure { Log.w(TAG, "[AnyDoor] persist capture failed", it) }
    }

    /** 以屏幕尺寸为上限计算 2 的幂采样率，防止高分辨率截图解码 OOM */
    private fun computeSampleSize(srcWidth: Int, srcHeight: Int): Int {
        val metrics = resources.displayMetrics
        val reqWidth = metrics.widthPixels.coerceAtLeast(1)
        val reqHeight = metrics.heightPixels.coerceAtLeast(1)
        var sample = 1
        var width = srcWidth
        var height = srcHeight
        while (width / 2 >= reqWidth && height / 2 >= reqHeight) {
            width /= 2
            height /= 2
            sample *= 2
        }
        return sample
    }
}