package moe.chenxy.miuiextra.hooker.media

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import io.github.libxposed.api.XposedInterface
import moe.chenxy.miuiextra.xposed.XposedRuntime
import moe.chenxy.miuiextra.xposed.intercept
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.util.Collections
import java.util.WeakHashMap

/**
 * 通道 ①：解码入口绑定（辅助采集通道）。
 *
 * 在 `BitmapFactory` / `ImageDecoder` 解码返回时，把「入参源」与返回位图绑定，
 * 使后续 [AnyDoorMediaRepo.registerView] 能把同一张位图识别为「原始文件」来源并导出原字节。
 *
 * 所有绑定均为旁路：任何反射 / 类型异常都只记录日志，绝不影响宿主解码流程。
 *
 * @author Art_Chen
 * @since 2026-12-02
 */
object AnyDoorDecodeHooker {

    private const val TAG = "Art_Chen"
    private const val MAX_BOUND_BYTES = 8 * 1024 * 1024

    private var installed = false

    /** `ImageDecoder.createSource` 产物 → 源引用；弱键，Source 解码完即可被回收 */
    private val sourceTags: MutableMap<ImageDecoder.Source, MediaRef> =
        Collections.synchronizedMap(WeakHashMap())

    /** OkHttp `ResponseBody#bytes()` 返回数组 → 原始字节引用；供 decodeByteArray 直接复用，免二次拷贝 */
    private val bytesTags: MutableMap<ByteArray, MediaRef> =
        Collections.synchronizedMap(WeakHashMap())

    fun onHook() {
        if (installed) return
        installed = true
        hookDecodeFile()
        hookDecodeByteArray()
        hookDecodeStream()
        hookImageDecoder()
        hookOpenInputStream()
        hookOkHttp()
        Log.i(TAG, "[AnyDoor] decode hookers installed")
    }

    // ---------------- BitmapFactory ----------------

    private fun hookDecodeFile() {
        val clazz = BitmapFactory::class.java
        find(clazz, "decodeFile", String::class.java)?.let { method ->
            hook(method) { chain ->
                val path = chain.getArg(0) as? String
                val result = chain.proceed()
                if (path != null) bindResult(result, MediaRef.FileRef(path))
                result
            }
        }
        find(clazz, "decodeFile", String::class.java, BitmapFactory.Options::class.java)?.let { method ->
            hook(method) { chain ->
                val path = chain.getArg(0) as? String
                val result = chain.proceed()
                if (path != null) bindResult(result, MediaRef.FileRef(path))
                result
            }
        }
    }

    private fun hookDecodeByteArray() {
        val clazz = BitmapFactory::class.java
        find(clazz, "decodeByteArray", ByteArray::class.java, Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)?.let { method ->
            hook(method) { chain -> decodeByteArrayChain(chain) }
        }
        find(
            clazz,
            "decodeByteArray",
            ByteArray::class.java,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            BitmapFactory.Options::class.java,
        )?.let { method ->
            hook(method) { chain -> decodeByteArrayChain(chain) }
        }
    }

    /** decodeByteArray 的入参已含完整字节，优先复用 OkHttp 打标数组，避免重复拷贝 */
    private fun decodeByteArrayChain(chain: XposedInterface.Chain): Any? {
        val data = chain.getArg(0) as? ByteArray
        val offset = (chain.getArg(1) as? Int) ?: 0
        val length = (chain.getArg(2) as? Int) ?: 0
        val result = chain.proceed()
        if (data != null && result is Bitmap) {
            val ref = if (offset == 0 && length == data.size) {
                synchronized(bytesTags) { bytesTags[data] } ?: bytesRef(data, offset, length)
            } else {
                bytesRef(data, offset, length)
            }
            AnyDoorMediaRepo.bindSource(result, ref)
        }
        if (result is Bitmap) recordHit("decodeByteArray")
        return result
    }

    private fun hookDecodeStream() {
        val clazz = BitmapFactory::class.java
        find(clazz, "decodeStream", InputStream::class.java)?.let { method ->
            hook(method) { chain -> decodeStreamChain(chain) }
        }
        find(
            clazz,
            "decodeStream",
            InputStream::class.java,
            android.graphics.Rect::class.java,
            BitmapFactory.Options::class.java,
        )?.let { method ->
            hook(method) { chain -> decodeStreamChain(chain) }
        }
    }

    private fun decodeStreamChain(chain: XposedInterface.Chain): Any? {
        val ref = (chain.getArg(0) as? TaggedInputStream)?.ref
        val result = chain.proceed()
        if (ref != null) bindResult(result, ref)
        return result
    }

    // ---------------- ImageDecoder ----------------

    private fun hookImageDecoder() {
        val clazz = ImageDecoder::class.java
        find(clazz, "createSource", ContentResolver::class.java, Uri::class.java)?.let { method ->
            hook(method) { chain ->
                val uri = chain.getArg(1) as? Uri
                val source = chain.proceed()
                if (source is ImageDecoder.Source && uri != null) {
                    tagSource(source, MediaRef.UriRef(uri.toString()))
                }
                source
            }
        }
        find(clazz, "createSource", File::class.java)?.let { method ->
            hook(method) { chain ->
                val file = chain.getArg(0) as? File
                val source = chain.proceed()
                if (source is ImageDecoder.Source && file != null) {
                    tagSource(source, MediaRef.FileRef(file.path))
                }
                source
            }
        }
        find(clazz, "createSource", ByteBuffer::class.java)?.let { method ->
            hook(method) { chain ->
                val buffer = chain.getArg(0) as? ByteBuffer
                val source = chain.proceed()
                val ref = buffer?.let { bytesRefOfBuffer(it, buffer.remaining()) }
                if (source is ImageDecoder.Source && ref != null) tagSource(source, ref)
                source
            }
        }
        find(clazz, "decodeBitmap", ImageDecoder.Source::class.java)?.let { method ->
            hook(method) { chain -> decodeBitmapChain(chain) }
        }
        find(clazz, "decodeBitmap", ImageDecoder.Source::class.java, ImageDecoder.OnHeaderDecodedListener::class.java)?.let { method ->
            hook(method) { chain -> decodeBitmapChain(chain) }
        }
    }

    private fun decodeBitmapChain(chain: XposedInterface.Chain): Any? {
        val source = chain.getArg(0) as? ImageDecoder.Source
        val result = chain.proceed()
        if (source != null && result is Bitmap) {
            val ref = synchronized(sourceTags) { sourceTags[source] } ?: reflectSource(source)
            AnyDoorMediaRepo.bindSource(result, ref)
            recordHit(ref?.javaClass?.simpleName ?: "source-null")
        }
        return result
    }

    private fun tagSource(source: ImageDecoder.Source, ref: MediaRef) {
        runCatching { synchronized(sourceTags) { sourceTags[source] = ref } }
    }

    /**
     * 反射兜底：未经过 `createSource` 打标（如框架内部构造 / native 路径）时直接读私有字段。
     * 字段名随版本可能变化，读不到一律返回 null 并降级为解码位图，不抛异常。
     */
    private fun reflectSource(source: ImageDecoder.Source): MediaRef? {
        (fieldOf(source, "mData") as? ByteBuffer)?.let { buffer ->
            bytesRefOfBuffer(buffer, buffer.remaining())?.let { return it }
        }
        (fieldOf(source, "mUri") as? Uri)?.let { return MediaRef.UriRef(it.toString()) }
        (fieldOf(source, "mFile") as? File)?.let { return MediaRef.FileRef(it.path) }
        return null
    }

    private fun fieldOf(target: Any, name: String): Any? = runCatching {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.get(target)
    }.getOrNull()

    // ---------------- ContentResolver / OkHttp ----------------

    private fun hookOpenInputStream() {
        val clazz = ContentResolver::class.java
        find(clazz, "openInputStream", Uri::class.java)?.let { method ->
            hook(method) { chain ->
                val uri = chain.getArg(0) as? Uri
                val result = chain.proceed()
                if (result is InputStream && uri != null) {
                    recordHit("openInputStream")
                    TaggedInputStream(result, MediaRef.UriRef(uri.toString()))
                } else {
                    result
                }
            }
        }
    }

    /**
     * OkHttp 尽力而为：按目标进程 classloader 动态查找 `ResponseBody`，缺失或 hook 失败静默跳过。
     *
     * 仅 hook `bytes()`：入参解码方拿到同一数组即可直接复用，无需二次拷贝；
     * `byteStream()` 在不消耗流的前提下拿不到完整字节，无法产生可用绑定，故不处理。
     */
    private fun hookOkHttp() {
        val clazz = runCatching {
            Class.forName("okhttp3.ResponseBody", false, XposedRuntime.loader())
        }.getOrNull() ?: return
        find(clazz, "bytes")?.let { method ->
            hook(method) { chain ->
                val result = chain.proceed()
                if (result is ByteArray && result.size <= MAX_BOUND_BYTES) {
                    runCatching {
                        synchronized(bytesTags) { bytesTags[result] = MediaRef.BytesRef(result, sniffMime(result)) }
                    }
                    recordHit("okhttpBytes")
                }
                result
            }
        }
    }

    // ---------------- 工具 ----------------

    private fun bindResult(result: Any?, ref: MediaRef?) {
        if (result is Bitmap) {
            AnyDoorMediaRepo.bindSource(result, ref)
            recordHit(ref?.javaClass?.simpleName ?: "null")
        }
    }

    /** G3 诊断：统计各解码入口的实际命中次数，前 5 次打日志 */
    private val hitCounters = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    private fun recordHit(kind: String) {
        val count = hitCounters.getOrPut(kind) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
        if (count <= 5) Log.i(TAG, "[AnyDoor] decode hit $kind #$count")
    }

    private fun bytesRef(data: ByteArray, offset: Int, length: Int): MediaRef? {
        if (length <= 0 || length > MAX_BOUND_BYTES) return null
        val start = offset.coerceIn(0, data.size)
        val end = (start + length).coerceAtMost(data.size)
        if (end <= start) return null
        val copy = data.copyOfRange(start, end)
        return MediaRef.BytesRef(copy, sniffMime(copy))
    }

    /** ByteBuffer 绑定：复制 remaining 区间，且不改变原 buffer 读取位置 */
    private fun bytesRefOfBuffer(buffer: ByteBuffer, length: Int): MediaRef? {
        if (length <= 0 || length > MAX_BOUND_BYTES) return null
        return runCatching {
            val dup = buffer.duplicate()
            val bytes = ByteArray(dup.remaining())
            dup.get(bytes)
            MediaRef.BytesRef(bytes, sniffMime(bytes))
        }.getOrNull()
    }

    private fun sniffMime(bytes: ByteArray): String {
        if (bytes.size < 4) return ""
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        return when {
            b0 == 0x89 && b1 == 0x50 -> "image/png"
            b0 == 0xFF && b1 == 0xD8 -> "image/jpeg"
            b0 == 0x47 && b1 == 0x49 -> "image/gif"
            bytes.size >= 12 && bytes[8].toInt() == 0x57 && bytes[9].toInt() == 0x45 -> "image/webp"
            else -> ""
        }
    }

    private fun find(clazz: Class<*>, name: String, vararg params: Class<*>): Method? =
        runCatching { clazz.getDeclaredMethod(name, *params) }.getOrNull()

    private fun hook(method: Method, block: (XposedInterface.Chain) -> Any?) {
        runCatching {
            method.isAccessible = true
            method.intercept(block)
        }.onFailure {
            Log.w(TAG, "[AnyDoor] hook ${method.declaringClass.simpleName}#${method.name} failed", it)
        }
    }

    /** 携带来源引用的流包装；`openInputStream` 打标后由 `decodeStream` 读取 */
    private class TaggedInputStream(
        input: InputStream,
        val ref: MediaRef,
    ) : FilterInputStream(input)
}