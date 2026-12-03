package moe.chenxy.miuiextra.hooker.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import moe.chenxy.miuiextra.anydoor.AnyDoorMediaItem
import moe.chenxy.miuiextra.anydoor.IAnyDoorMediaProvider
import moe.chenxy.miuiextra.data.prefs.AnyDoorSettings
import moe.chenxy.miuiextra.xposed.XposedRuntime
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 目标应用进程内的候选媒体仓库，也是注册给桥接服务的 [IAnyDoorMediaProvider] 实现。
 *
 * 候选来源有两条互补通道：
 * 1. 解码 / 视图 setter 绑定（[bindSource] / [registerView]）：能拿到真实位图与原始字节；
 * 2. 视图树扫描（[scanViewTree]）：采集 Fresco、Glide、Coil 等把位图渲染在 Drawable 内部的
 *    ImageView。这类控件 `drawable` 不是 [BitmapDrawable]、`intrinsic` 为 -1，位图取不出来，
 *    但可以按其屏幕上的真实渲染结果重绘，做到与图片加载库无关。
 *
 * 采集回调发生在应用主线程，桥接调用发生在 binder 线程，所有共享结构均为并发安全容器；
 * 位图用弱引用持有，不拖住应用内存。
 *
 * @author Art_Chen
 * @since 2026-12-02
 */
object AnyDoorMediaRepo : IAnyDoorMediaProvider.Stub() {

    private const val TAG = "Art_Chen"
    private const val MAX_ITEMS = 200
    private const val PREVIEW_FALLBACK_SIDE = 256
    private const val RENDER_TIMEOUT_MS = 1000L
    private const val SCAN_TIMEOUT_MS = 600L
    private const val SCAN_MAX_VIEWS = 2000
    private const val MIN_VISIBLE_RATIO = 0.15f
    private const val PRERENDER_MAX_SIDE = 1080
    private const val PRERENDER_MAX_ITEMS = 20
    private const val PRERENDER_QUALITY = 92
    private const val PREVIEW_JPEG_QUALITY = 85
    private const val EXPORT_DIR = "anydoor_export"

    /** 单条候选：位图弱引用（可能没有）+ 视图弱引用 + 位置（布局后补采）+ 绑定源 */
    private class Candidate(
        val id: String,
        val bitmapRef: WeakReference<Bitmap>?,
        val origin: Int,
        val viewRef: WeakReference<View>?,
        val ref: MediaRef?,
        val mime: String,
        val label: String?,
        @Volatile var width: Int,
        @Volatile var height: Int,
    ) {
        @Volatile
        var left: Int = 0

        @Volatile
        var top: Int = 0

        @Volatile
        var right: Int = 0

        @Volatile
        var bottom: Int = 0

        @Volatile
        var positionReady: Boolean = false

        /** 失焦瞬间预渲染的全尺寸 JPEG：目标应用冻结后主线程无法再 draw，只能读这份缓存 */
        @Volatile
        var snapshotBytes: ByteArray? = null
    }

    /** 解码 / setter 通道登记的候选（持有位图弱引用） */
    private val candidates = CopyOnWriteArrayList<Candidate>()

    /** 视图扫描通道登记的候选，key 为 View 身份哈希，RecyclerView 复用时就地更新位置与尺寸 */
    private val viewCandidates = ConcurrentHashMap<Int, Candidate>()

    /** (宽, 高, 位图标识) 去重键，避免同一张图重复入列 */
    private val dedupeKeys = ConcurrentHashMap<String, Boolean>(64)

    /** 解码入口绑定：位图 → 原始源（弱键，随位图回收自动清理） */
    private val bindings: MutableMap<Bitmap, MediaRef> =
        Collections.synchronizedMap(WeakHashMap<Bitmap, MediaRef>())

    private val idSeq = AtomicLong(0)

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var appContext: Context? = null

    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    fun isAttached(): Boolean = appContext != null

    /** 解码入口绑定原始源；位图为空时忽略 */
    fun bindSource(bitmap: Bitmap?, ref: MediaRef?) {
        if (bitmap == null || ref == null) return
        runCatching { bindings[bitmap] = ref }
    }

    /**
     * 登记一条由解码 / setter 通道捕获的位图候选。
     *
     * @return 是否被接受（尺寸达标、未重复、位图可用）
     */
    fun registerView(
        bitmap: Bitmap?,
        view: View?,
        minSizePx: Int,
        originHint: Int = AnyDoorMediaItem.ORIGIN_DECODED_BITMAP,
    ): Boolean {
        if (bitmap == null || bitmap.isRecycled) return false
        if (bitmap.width < minSizePx || bitmap.height < minSizePx) return false
        // 解码绑定以「解码返回的原位图」为键，须在 HARDWARE 复制前查表，否则复制后对象不同会漏命中
        val bound = synchronized(bindings) { bindings[bitmap] }
        val usable = ensureSoftwareBitmap(bitmap) ?: return false
        val key = "${usable.width}x${usable.height}:${System.identityHashCode(usable)}"
        if (dedupeKeys.putIfAbsent(key, true) != null) return false
        if (candidates.size + viewCandidates.size >= MAX_ITEMS) {
            dedupeKeys.remove(key)
            return false
        }
        // 仅可导出原始字节的来源（文件 / content / 入参字节）标记为原始文件；URL 等不可读源降级为解码位图
        val exportable = bound is MediaRef.FileRef || bound is MediaRef.UriRef || bound is MediaRef.BytesRef
        val origin = if (exportable) AnyDoorMediaItem.ORIGIN_ORIGINAL_FILE else originHint
        if (exportable) {
            Log.i(TAG, "[AnyDoor] bound original ${usable.width}x${usable.height} ${bound?.javaClass?.simpleName}")
        }
        val candidate = Candidate(
            id = "m${idSeq.incrementAndGet()}",
            bitmapRef = WeakReference(usable),
            origin = origin,
            viewRef = view?.let { WeakReference(it) },
            ref = bound,
            mime = mimeOf(bound),
            label = null,
            width = usable.width,
            height = usable.height,
        )
        candidates.add(candidate)
        samplePosition(candidate, view)
        return true
    }

    /** 视图位置采样：setter 回调时视图常未布局，先试直读，全 0 则挂一次性布局监听补采 */
    private fun samplePosition(candidate: Candidate, view: View?) {
        if (view == null) return
        val location = IntArray(2)
        runCatching { view.getLocationOnScreen(location) }
        if (location[0] != 0 || location[1] != 0) {
            applyPosition(candidate, location[0], location[1], view.width, view.height)
            return
        }
        runCatching {
            view.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                override fun onLayoutChange(
                    v: View,
                    left: Int,
                    top: Int,
                    right: Int,
                    bottom: Int,
                    oldLeft: Int,
                    oldTop: Int,
                    oldRight: Int,
                    oldBottom: Int,
                ) {
                    v.removeOnLayoutChangeListener(this)
                    val loc = IntArray(2)
                    runCatching { v.getLocationOnScreen(loc) }
                    applyPosition(candidate, loc[0], loc[1], v.width, v.height)
                }
            })
        }
    }

    private fun applyPosition(candidate: Candidate, dx: Int, dy: Int, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        candidate.left = dx
        candidate.top = dy
        candidate.right = dx + width
        candidate.bottom = dy + height
        candidate.width = width
        candidate.height = height
        candidate.positionReady = true
    }

    /** HARDWARE 位图无法直接编码，先复制为 ARGB_8888；复制失败返回 null（该条丢弃） */
    private fun ensureSoftwareBitmap(bitmap: Bitmap): Bitmap? {
        if (bitmap.config != Bitmap.Config.HARDWARE) return bitmap
        return runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
    }

    private fun mimeOf(ref: MediaRef?): String = when (ref) {
        is MediaRef.BytesRef -> ref.mime
        is MediaRef.FileRef -> mimeFromPath(ref.path)
        else -> ""
    }

    private fun mimeFromPath(path: String): String = when {
        path.endsWith(".png", true) -> "image/png"
        path.endsWith(".webp", true) -> "image/webp"
        path.endsWith(".gif", true) -> "image/gif"
        path.endsWith(".heic", true) || path.endsWith(".heif", true) -> "image/heic"
        else -> "image/jpeg"
    }

    // ---------------- 视图树扫描（通道 ③） ----------------

    /**
     * 扫描目标进程当前可见的 ImageView 并登记为可重绘候选。
     *
     * 必须在主线程遍历 View 树，binder 线程调用时 post 并限时等待；
     * 超时（目标应用被冻结 / 主线程繁忙）时保留上一轮候选，不影响已采集结果。
     */
    private fun scanViewTree(minSizePx: Int) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { scanViewTreeOnMain(minSizePx) }
            return
        }
        val latch = CountDownLatch(1)
        mainHandler.post {
            runCatching { scanViewTreeOnMain(minSizePx) }
                .onFailure { Log.w(TAG, "[AnyDoor] scan view tree failed", it) }
            latch.countDown()
        }
        if (!latch.await(SCAN_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            Log.w(TAG, "[AnyDoor] scan view tree timeout ${SCAN_TIMEOUT_MS}ms")
        }
    }

    private fun scanViewTreeOnMain(minSizePx: Int) {
        val roots = rootViews()
        if (roots.isEmpty()) return
        val stack = ArrayDeque<View>()
        roots.forEach { stack.addLast(it) }
        var visited = 0
        while (stack.isNotEmpty() && visited < SCAN_MAX_VIEWS) {
            val view = stack.removeLast()
            visited++
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) {
                    stack.addLast(view.getChildAt(index))
                }
            }
            if (view is ImageView) registerScannedView(view, minSizePx)
        }
    }

    /** 反射 WindowManagerGlobal#mViews 取当前进程所有窗口根视图；失败返回空列表（不抛异常） */
    private fun rootViews(): List<View> = runCatching {
        val clazz = Class.forName("android.view.WindowManagerGlobal")
        val instance = clazz.getMethod("getInstance").invoke(null)
        val field = clazz.getDeclaredField("mViews").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(instance) as? List<View>)?.toList().orEmpty()
    }.getOrDefault(emptyList())

    /**
     * 登记单个可见 ImageView。
     *
     * 只处理非 [BitmapDrawable] 的控件：`BitmapDrawable` 已由 setter 通道拿到真实位图，
     * 走扫描重绘反而损失分辨率。Fresco 的 `RootDrawable`、Glide/Coil 的封装 Drawable 都会落到这里。
     */
    private fun registerScannedView(view: ImageView, minSizePx: Int) {
        if (!view.isShown || view.alpha <= 0f) return
        val drawable = view.drawable ?: return
        if (drawable is BitmapDrawable) return
        val width = view.width
        val height = view.height
        if (width < minSizePx || height < minSizePx) return
        val rect = Rect()
        if (!view.getGlobalVisibleRect(rect)) return
        val visibleArea = rect.width().toLong() * rect.height()
        val totalArea = width.toLong() * height
        if (totalArea <= 0 || visibleArea.toFloat() / totalArea < MIN_VISIBLE_RATIO) return
        // 排除明确的小图标：intrinsic 有效且小于阈值时不登记（Fresco 的 intrinsic 为 -1，不受影响）
        val intrinsicWidth = drawable.intrinsicWidth
        val intrinsicHeight = drawable.intrinsicHeight
        if (intrinsicWidth > 0 && intrinsicHeight > 0 && maxOf(intrinsicWidth, intrinsicHeight) < minSizePx) {
            return
        }
        val key = System.identityHashCode(view)
        val existing = viewCandidates[key]
        if (existing != null) {
            existing.width = width
            existing.height = height
            existing.left = rect.left
            existing.top = rect.top
            existing.right = rect.left + width
            existing.bottom = rect.top + height
            existing.positionReady = true
            return
        }
        if (candidates.size + viewCandidates.size >= MAX_ITEMS) return
        val candidate = Candidate(
            id = "v$key",
            bitmapRef = null,
            origin = AnyDoorMediaItem.ORIGIN_RENDER,
            viewRef = WeakReference(view),
            ref = null,
            mime = "image/jpeg",
            label = null,
            width = width,
            height = height,
        )
        candidate.left = rect.left
        candidate.top = rect.top
        candidate.right = rect.left + width
        candidate.bottom = rect.top + height
        candidate.positionReady = true
        viewCandidates[key] = candidate
    }

    // ---------------- IAnyDoorMediaProvider ----------------

    /**
     * 失焦瞬间预渲染（由 `Activity#onPause` 触发，运行在主线程）。
     *
     * MIUI 会在应用退到后台后冻结其主线程，届时 `view.draw` 无法执行；
     * 因此在 onPause 这一刻把可见 ImageView 渲染成 JPEG 缓存下来，浮层打开即可直接读取。
     * 已存在的候选只重渲染尺寸变化的，避免每次切页重复压缩。
     */
    fun captureVisibleViews() {
        if (Looper.myLooper() != Looper.getMainLooper()) return
        val minSize = XposedRuntime.prefInt(
            AnyDoorSettings.PREFS_MAIN,
            AnyDoorSettings.KEY_MIN_SIZE_PX,
            AnyDoorSettings.DEFAULT_MIN_SIZE_PX,
        )
        runCatching { scanViewTreeOnMain(minSize) }
            .onFailure { Log.w(TAG, "[AnyDoor] prerender scan failed", it) }
        var rendered = 0
        viewCandidates.values.forEach { candidate ->
            if (rendered >= PRERENDER_MAX_ITEMS) return@forEach
            val view = candidate.viewRef?.get() ?: return@forEach
            if (!view.isShown || view.width <= 0 || view.height <= 0) return@forEach
            val bytes = runCatching { drawViewToBytes(view, PRERENDER_MAX_SIDE, PRERENDER_QUALITY) }
                .getOrNull() ?: return@forEach
            candidate.snapshotBytes = bytes
            rendered++
        }
        if (rendered > 0) Log.i(TAG, "[AnyDoor] prerender views=$rendered")
    }

    /** 浮层读的元数据：先就地扫描视图树补齐重绘候选，再输出全部已定位候选并按屏幕位置排序 */
    override fun listMedia(): String {
        val minSize = XposedRuntime.prefInt(
            AnyDoorSettings.PREFS_MAIN,
            AnyDoorSettings.KEY_MIN_SIZE_PX,
            AnyDoorSettings.DEFAULT_MIN_SIZE_PX,
        )
        scanViewTree(minSize)
        val items = ArrayList<AnyDoorMediaItem>(candidates.size + viewCandidates.size)
        candidates.forEach { candidate ->
            if (!candidate.positionReady) return@forEach
            val bitmap = candidate.bitmapRef?.get()?.takeIf { !it.isRecycled }
            val width = bitmap?.width ?: candidate.width
            val height = bitmap?.height ?: candidate.height
            if (width <= 0 || height <= 0) return@forEach
            items.add(candidate.toItem(width, height))
        }
        viewCandidates.values.forEach { candidate ->
            if (!candidate.positionReady) return@forEach
            if (candidate.width <= 0 || candidate.height <= 0) return@forEach
            items.add(candidate.toItem(candidate.width, candidate.height))
        }
        items.sortWith(compareBy({ it.top }, { it.left }))
        return AnyDoorMediaItem.toJson(items)
    }

    private fun Candidate.toItem(width: Int, height: Int): AnyDoorMediaItem = AnyDoorMediaItem(
        id = id,
        origin = origin,
        width = width,
        height = height,
        mime = mime,
        path = (ref as? MediaRef.FileRef)?.path,
        uri = (ref as? MediaRef.UriRef)?.uri,
        url = (ref as? MediaRef.UrlRef)?.url,
        left = left,
        top = top,
        right = right,
        bottom = bottom,
        sizeBytes = sizeOf(ref),
        label = label,
    )

    private fun sizeOf(ref: MediaRef?): Long = when (ref) {
        is MediaRef.BytesRef -> ref.bytes.size.toLong()
        is MediaRef.FileRef -> runCatching { File(ref.path).length() }.getOrDefault(-1L)
        else -> -1L
    }

    /** 缩略图：真实位图直接缩放；重绘候选读失焦缓存；缓存缺失时尝试实时重绘 */
    override fun fetchPreview(id: String, maxSide: Int): ByteArray? {
        val candidate = findCandidate(id) ?: return null
        val side = if (maxSide > 0) maxSide else PREVIEW_FALLBACK_SIDE
        val bitmap = candidate.bitmapRef?.get()?.takeIf { !it.isRecycled }
        if (bitmap != null) return encodeScaledPng(bitmap, side)
        candidate.snapshotBytes?.let { return encodeScaledJpeg(it, side) }
        return renderToBytes(candidate, side)
    }

    /** 完整字节：原始文件直接开 PFD；content:// 走 ContentResolver；入参字节直接落盘；
     *  解码位图编码为无损 PNG；重绘候选优先读失焦缓存，缺失时尝试实时重绘 */
    override fun fetchBytes(id: String): ParcelFileDescriptor? {
        val candidate = findCandidate(id) ?: return null
        val context = appContext ?: return null
        originalBytes(candidate, context)?.let { return it }
        val bitmap = candidate.bitmapRef?.get()?.takeIf { !it.isRecycled }
        if (bitmap != null) {
            return runCatching {
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                writeBytesToPfd(context, id, out.toByteArray())
            }.getOrNull()
        }
        candidate.snapshotBytes?.let { return writeBytesToPfd(context, id, it) }
        val rendered = renderToBytes(candidate, 0) ?: return null
        return writeBytesToPfd(context, id, rendered)
    }

    private fun encodeScaledPng(bitmap: Bitmap, maxSide: Int): ByteArray? = runCatching {
        val scaled = scaleTo(bitmap, maxSide)
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
        if (scaled !== bitmap) scaled.recycle()
        out.toByteArray()
    }.onFailure { Log.w(TAG, "[AnyDoor] encode png failed", it) }.getOrNull()

    /** 缓存 JPEG 二次缩放：解码 → 缩放 → 重新 JPEG 编码（binder 线程执行，不占目标主线程） */
    private fun encodeScaledJpeg(bytes: ByteArray, maxSide: Int): ByteArray? = runCatching {
        val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        val scaled = scaleTo(bitmap, maxSide)
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, PREVIEW_JPEG_QUALITY, out)
        if (scaled !== bitmap) scaled.recycle()
        bitmap.recycle()
        out.toByteArray()
    }.onFailure { Log.w(TAG, "[AnyDoor] encode jpeg failed", it) }.getOrNull()

    /**
     * 失焦推送用的可保存字节：优先原始字节（限制大小），否则 1080px 重绘 JPEG。
     *
     * @param maxBytes 单条上限，超过则退回重绘结果（Binder 单次事务约 1MB 上限）
     */
    fun fetchExportBytes(id: String, maxBytes: Int): ByteArray? {
        val candidate = findCandidate(id) ?: return null
        val context = appContext
        if (context != null) {
            readOriginalBytes(candidate, context, maxBytes)?.let { return it }
        }
        val bitmap = candidate.bitmapRef?.get()?.takeIf { !it.isRecycled }
        if (bitmap != null) {
            runCatching {
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                if (out.size() <= maxBytes) return out.toByteArray()
            }
        }
        candidate.snapshotBytes?.let { if (it.size <= maxBytes) return it }
        return renderToBytes(candidate, PRERENDER_MAX_SIDE)
    }

    /** 读取原始字节并做大小上限保护；来源不可读或超限返回 null */
    private fun readOriginalBytes(candidate: Candidate, context: Context, maxBytes: Int): ByteArray? {
        val bytes = runCatching {
            when (val ref = candidate.ref) {
                is MediaRef.FileRef -> File(ref.path).takeIf { it.length() in 1..maxBytes.toLong() }?.readBytes()
                is MediaRef.UriRef -> context.contentResolver.openInputStream(Uri.parse(ref.uri))?.use { input ->
                    val buffer = ByteArray(maxBytes + 1)
                    val read = input.read(buffer)
                    if (read in 1..maxBytes) buffer.copyOf(read) else null
                }
                is MediaRef.BytesRef -> ref.bytes.takeIf { it.size <= maxBytes }
                else -> null
            }
        }.getOrNull()
        return bytes
    }

    /** 原始字节来源：文件 / content uri / 入参字节；无法读取时返回 null 交回退路径 */
    private fun originalBytes(candidate: Candidate, context: Context): ParcelFileDescriptor? =
        when (val ref = candidate.ref) {
            is MediaRef.FileRef -> runCatching {
                ParcelFileDescriptor.open(File(ref.path), ParcelFileDescriptor.MODE_READ_ONLY)
            }.getOrNull()
            is MediaRef.UriRef -> runCatching {
                context.contentResolver.openFileDescriptor(Uri.parse(ref.uri), "r")
            }.getOrNull()
            is MediaRef.BytesRef -> writeBytesToPfd(context, candidate.id, ref.bytes)
            else -> null
        }

    private fun writeBytesToPfd(context: Context, id: String, bytes: ByteArray): ParcelFileDescriptor? =
        runCatching {
            val dir = File(context.cacheDir, EXPORT_DIR).apply { mkdirs() }
            val file = File(dir, "$id.bin")
            file.writeBytes(bytes)
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }.getOrNull()

    /**
     * 重绘指定候选：必须在主线程执行 `view.draw`。
     *
     * 由 binder 线程调用，用 CountDownLatch 等待；超时 1s 放弃；
     * 若当前已是主线程（重入）直接跳过，避免死锁。
     */
    override fun renderView(id: String, maxSide: Int): ByteArray? =
        findCandidate(id)?.let { renderToBytes(it, maxSide) }

    private fun renderToBytes(candidate: Candidate, maxSide: Int): ByteArray? {
        val view = candidate.viewRef?.get() ?: return null
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val latch = CountDownLatch(1)
        val holder = arrayOfNulls<ByteArray>(1)
        mainHandler.post {
            runCatching { holder[0] = drawViewToBytes(view, maxSide, PRERENDER_QUALITY) }
                .onFailure { Log.w(TAG, "[AnyDoor] renderView failed", it) }
            latch.countDown()
        }
        latch.await(RENDER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        return holder[0]
    }

    /** 按视图当前显示尺寸重绘为 JPEG；`maxSide <= 0` 表示不缩放 */
    private fun drawViewToBytes(view: View, maxSide: Int, quality: Int): ByteArray? {
        val width = view.width
        val height = view.height
        if (width <= 0 || height <= 0) return null
        val side = if (maxSide > 0) maxSide else maxOf(width, height)
        val scale = minOf(1f, side.toFloat() / maxOf(width, height))
        val outWidth = (width * scale).toInt().coerceAtLeast(1)
        val outHeight = (height * scale).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.scale(scale, scale)
        view.draw(canvas)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    override fun release() {
        candidates.clear()
        viewCandidates.clear()
        dedupeKeys.clear()
        bindings.clear()
        val context = appContext ?: return
        runCatching { File(context.cacheDir, EXPORT_DIR).listFiles()?.forEach { it.delete() } }
    }

    private fun findCandidate(id: String): Candidate? =
        candidates.firstOrNull { it.id == id }
            ?: viewCandidates.values.firstOrNull { it.id == id }

    private fun scaleTo(bitmap: Bitmap, maxSide: Int): Bitmap {
        val maxDim = maxOf(bitmap.width, bitmap.height)
        if (maxDim <= maxSide) return bitmap
        val scale = maxSide.toFloat() / maxDim
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1),
            true,
        )
    }
}