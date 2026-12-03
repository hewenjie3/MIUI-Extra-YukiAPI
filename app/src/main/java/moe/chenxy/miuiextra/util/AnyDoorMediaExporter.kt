package moe.chenxy.miuiextra.util

import android.app.Activity
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.FileProvider
import moe.chenxy.miuiextra.anydoor.AnyDoorBridgeState
import moe.chenxy.miuiextra.anydoor.AnyDoorMediaItem
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 任意门媒体导出：保存到系统相册或经系统分享面板投递。
 *
 * 字节来源优先级：失焦推送缓存（目标已冻结也可用）→ 本地文件直读 → 目标进程 provider。
 * 原始文件保留原始字节与真实 MIME；解码位图 / 渲染图统一重编码为无损 PNG。
 *
 * @author Art_Chen
 * @since 2026-12-03
 */
object AnyDoorMediaExporter {

    private const val TAG = "Art_Chen"

    /** 单次导出字节上限，避免目标进程异常返回超大文件 */
    private const val MAX_EXPORT_BYTES = 64 * 1024 * 1024

    /** 分享临时文件保留时长：接收方可能延迟读取，不在本次会话立即删除 */
    private const val SHARE_TTL_MS = 10 * 60 * 1000L

    private const val SHARE_DIR = "anydoor/share"

    private const val GALLERY_DIR = "AnyDoor"

    private const val AUTHORITY_SUFFIX = ".fileprovider"

    /** 导出结果：成功返回落地 URI，失败返回可映射为文案的原因 */
    sealed interface ExportResult {

        data class Success(val uri: Uri) : ExportResult

        data class Failure(val reason: Reason) : ExportResult

        enum class Reason {
            /** 目标进程已冻结且没有推送缓存 / 本地文件可读 */
            UNAVAILABLE,

            /** 写入相册或分享临时文件失败 */
            WRITE_FAILED,

            /** 系统没有可响应的分享目标 */
            SHARE_FAILED,
        }
    }

    /**
     * 保存到系统相册图片分类。
     *
     * 阻塞调用（读取 provider + 写盘），调用方需放在后台线程。
     */
    fun saveToGallery(context: Context, item: AnyDoorMediaItem): ExportResult {
        val payload = resolvePayload(item) ?: return ExportResult.Failure(ExportResult.Reason.UNAVAILABLE)
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, buildFileName(payload.mime))
            put(MediaStore.Images.Media.MIME_TYPE, payload.mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$GALLERY_DIR")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = runCatching {
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        }.onFailure { Log.w(TAG, "[AnyDoor] save insert failed", it) }.getOrNull()
            ?: return ExportResult.Failure(ExportResult.Reason.WRITE_FAILED)

        val written = runCatching {
            resolver.openOutputStream(uri)?.use { it.write(payload.bytes) }
                ?: error("openOutputStream returned null")
        }.onFailure {
            Log.w(TAG, "[AnyDoor] save write failed", it)
            runCatching { resolver.delete(uri, null, null) }
        }.isSuccess

        if (!written) return ExportResult.Failure(ExportResult.Reason.WRITE_FAILED)

        val publish = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
        runCatching { resolver.update(uri, publish, null, null) }
            .onFailure { Log.w(TAG, "[AnyDoor] save publish failed", it) }
        return ExportResult.Success(uri)
    }

    /**
     * 经系统分享面板投递。
     *
     * @param asFile true 时按真实 MIME 投递文件本身（不进入图片消息压缩），false 时按图片分享
     */
    fun share(context: Context, item: AnyDoorMediaItem, asFile: Boolean): ExportResult {
        val payload = resolvePayload(item) ?: return ExportResult.Failure(ExportResult.Reason.UNAVAILABLE)
        val dir = File(context.cacheDir, SHARE_DIR).apply { mkdirs() }
        cleanup(dir)
        val file = File(dir, buildFileName(payload.mime))
        val written = runCatching { file.writeBytes(payload.bytes) }
            .onFailure { Log.w(TAG, "[AnyDoor] share write failed", it) }
            .isSuccess
        if (!written) return ExportResult.Failure(ExportResult.Reason.WRITE_FAILED)

        val uri = runCatching {
            FileProvider.getUriForFile(context, context.packageName + AUTHORITY_SUFFIX, file)
        }.onFailure { Log.w(TAG, "[AnyDoor] share uri failed", it) }.getOrNull()
            ?: return ExportResult.Failure(ExportResult.Reason.SHARE_FAILED)

        val send = Intent(Intent.ACTION_SEND).apply {
            type = if (asFile) payload.mime else "image/*"
            putExtra(Intent.EXTRA_STREAM, uri)
            if (asFile) putExtra(Intent.EXTRA_TITLE, file.name)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, null)
        if (context !is Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(chooser) }
            .onFailure { Log.w(TAG, "[AnyDoor] share startActivity failed", it) }
            .fold({ ExportResult.Success(uri) }, { ExportResult.Failure(ExportResult.Reason.SHARE_FAILED) })
    }

    /** 退出浮层时清理过期分享临时文件，避免连续唤起累积 */
    fun clearCache(context: Context) {
        cleanup(File(context.cacheDir, SHARE_DIR))
    }

    // ---------------- 字节获取 ----------------

    private class Payload(val bytes: ByteArray, val mime: String)

    private fun resolvePayload(item: AnyDoorMediaItem): Payload? {
        val raw = cachedBytes(item) ?: readLocalFile(item) ?: fetchFromProvider(item) ?: return null
        if (raw.isEmpty()) return null
        val sniffed = sniffMime(raw)
        // 原始文件：保留原始字节与真实 MIME（部分容器格式如 HEIC 不能被 BitmapFactory 解码）
        if (item.origin == AnyDoorMediaItem.ORIGIN_ORIGINAL_FILE && sniffed != null) {
            val mime = item.mime.takeIf { it.startsWith("image/") } ?: sniffed
            return Payload(raw, mime)
        }
        return Payload(encodePng(raw) ?: return null, "image/png")
    }

    /** 失焦推送的字节优先：目标进程冻结后仍可导出 */
    private fun cachedBytes(item: AnyDoorMediaItem): ByteArray? =
        AnyDoorBridgeState.pushedMedia(item.id) ?: AnyDoorBridgeState.render(item.id)

    /** 本地文件兜底：路径可读时模块直接读取，不依赖目标进程存活 */
    private fun readLocalFile(item: AnyDoorMediaItem): ByteArray? {
        val path = item.path ?: return null
        return runCatching {
            File(path).takeIf { it.isFile && it.length() in 1..MAX_EXPORT_BYTES.toLong() }?.readBytes()
        }.getOrNull()
    }

    /** 目标进程存活时的最后兜底 */
    private fun fetchFromProvider(item: AnyDoorMediaItem): ByteArray? {
        val provider = AnyDoorBridgeState.provider() ?: return null
        val pfd: ParcelFileDescriptor = runCatching { provider.fetchBytes(item.id) }.getOrNull() ?: return null
        return runCatching {
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                val out = ByteArrayOutputStream()
                val chunk = ByteArray(64 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(chunk)
                    if (read < 0) break
                    total += read
                    if (total > MAX_EXPORT_BYTES) return null
                    out.write(chunk, 0, read)
                }
                out.toByteArray()
            }
        }.onFailure { Log.w(TAG, "[AnyDoor] fetch bytes failed", it) }.getOrNull()
    }

    /** 解码后以 PNG 重编码；解码失败返回 null（由调用方回退为失败提示） */
    private fun encodePng(raw: ByteArray): ByteArray? {
        val bitmap: Bitmap = runCatching {
            BitmapFactory.decodeByteArray(raw, 0, raw.size)
        }.getOrNull() ?: return null
        return runCatching {
            ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
        }.onFailure { Log.w(TAG, "[AnyDoor] encode png failed", it) }
            .getOrNull()
            .also { bitmap.recycle() }
    }

    // ---------------- 工具 ----------------

    /** 按魔数识别真实图片格式；未知返回 null */
    private fun sniffMime(bytes: ByteArray): String? {
        fun at(index: Int): Int = if (index < bytes.size) bytes[index].toInt() and 0xFF else -1
        return when {
            at(0) == 0xFF && at(1) == 0xD8 && at(2) == 0xFF -> "image/jpeg"
            at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4E && at(3) == 0x47 -> "image/png"
            at(0) == 0x52 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x46 &&
                at(8) == 0x57 && at(9) == 0x45 && at(10) == 0x42 && at(11) == 0x50 -> "image/webp"
            at(0) == 0x47 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x38 -> "image/gif"
            at(4) == 0x66 && at(5) == 0x74 && at(6) == 0x79 && at(7) == 0x70 -> "image/heif"
            at(0) == 0x42 && at(1) == 0x4D -> "image/bmp"
            else -> null
        }
    }

    private fun mimeExtension(mime: String): String = when (mime) {
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        "image/bmp" -> "bmp"
        "image/heif", "image/heic" -> "heic"
        else -> "png"
    }

    private fun buildFileName(mime: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        return "AnyDoor_$stamp.${mimeExtension(mime)}"
    }

    private fun cleanup(dir: File) {
        val cutoff = System.currentTimeMillis() - SHARE_TTL_MS
        dir.listFiles()?.forEach { file ->
            if (file.lastModified() < cutoff) runCatching { file.delete() }
        }
    }
}