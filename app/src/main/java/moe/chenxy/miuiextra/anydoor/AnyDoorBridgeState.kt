package moe.chenxy.miuiextra.anydoor

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * 模块 App 进程内的任意门状态中枢：抓屏底图、注册即快照、重绘结果。
 *
 * 浮层与桥接服务同进程，直接读这里，不再跨进程回查目标应用；
 * 抓屏等待使用 [ReentrantLock] + [java.util.concurrent.locks.Condition] 实现超时等待。
 *
 * @author Art_Chen
 * @since 2026-12-02
 */
object AnyDoorBridgeState {

    private const val TAG = "Art_Chen"

    /** 等待失焦推送到达的轮询间隔 */
    private const val PUSH_POLL_MS = 50L

    /** 推送结果可接受的最大时效；超过视为上个应用的遗留数据 */
    private const val PUSH_MAX_AGE_MS = 5 * 60 * 1000L

    /**
     * 会话起点之前的推送容差。
     *
     * 目标应用是在用户拉开快捷面板、浮层尚未创建时失焦推送的，推送时间早于浮层会话起点，
     * 因此必须留出这段容差，否则本次会话的推送会被误判为陈旧数据。
     */
    private const val PUSH_SESSION_SLACK_MS = 8000L

    /** 空快照保护窗口：目标应用退后台后的空列表不得覆盖刚采集到的候选 */
    private const val EMPTY_GUARD_MS = 30_000L

    /** 注册即快照：元数据 + 缩略图，目标应用冻结后浮层仍可展示 */
    data class Snapshot(
        val items: List<AnyDoorMediaItem>,
        val previews: Map<String, ByteArray>,
        val capturedAt: Long,
    )

    @Volatile
    private var snapshotRef: Snapshot? = null

    private val providers = ConcurrentHashMap<String, IAnyDoorMediaProvider>(4)

    /** provider 注册时刻：浮层只查询本次会话内重新注册过的应用，避免展示上一个应用的陈旧候选 */
    private val providerAt = ConcurrentHashMap<String, Long>(4)

    /** 最近一次推送快照的包名；目标应用失焦推送即为用户当时所在应用 */
    @Volatile
    private var activePackage: String? = null

    private val captureLock = ReentrantLock()
    private val captureSignal = captureLock.newCondition()

    @Volatile
    private var screenshotRef: Bitmap? = null

    @Volatile
    private var screenshotDone = false

    /** 浮层是否仍在等待本次抓屏；退出后迟到的抓屏结果不再落盘 */
    @Volatile
    private var captureActive = false

    fun isCaptureActive(): Boolean = captureActive

    private val renderCache = ConcurrentHashMap<String, ByteArray>(8)

    private val snapshotListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    // ---------------- 推送式缓存（目标应用 onPause 主动推送，按应用隔离） ----------------

    /**
     * 单个目标应用的推送缓存。
     *
     * 多个目标应用会同时保持桥接连并按各自 onPause 推送，若共用一份缓存，
     * 后推送的会清空前者缩略图与字节，导致展示的候选与实际字节错配。
     */
    private class PushedBundle {
        @Volatile
        var items: List<AnyDoorMediaItem> = emptyList()

        @Volatile
        var at: Long = 0L

        val previews = ConcurrentHashMap<String, ByteArray>(32)

        val media = ConcurrentHashMap<String, ByteArray>(32)
    }

    private val pushedBundles = ConcurrentHashMap<String, PushedBundle>(4)

    /** 目标应用推送新的元数据：先清空该应用上一批缩略图与字节，避免 id 冲突串图 */
    fun replacePushedItems(packageName: String, items: List<AnyDoorMediaItem>) {
        val bundle = PushedBundle()
        bundle.items = items
        bundle.at = SystemClock.elapsedRealtime()
        pushedBundles[packageName] = bundle
        activePackage = packageName
    }

    fun putPushedPreview(packageName: String, id: String, bytes: ByteArray) {
        pushedBundles[packageName]?.previews?.put(id, bytes)
    }

    fun putPushedMedia(packageName: String, id: String, bytes: ByteArray) {
        pushedBundles[packageName]?.media?.put(id, bytes)
    }

    /**
     * 推送收尾：清单、缩略图、可导出字节均已到齐，此时才把该应用快照置为当前。
     *
     * 若在 [replacePushedItems] 时就发布，缩略图与字节还在逐条追加，界面会出现空图；
     * 且半成品快照可能被其他后台应用的回查结果抢先替换，导致列表有图但无法保存。
     */
    fun completePush(packageName: String) {
        val bundle = pushedBundles[packageName] ?: return
        if (bundle.items.isEmpty()) return
        activePackage = packageName
        publishSnapshot(Snapshot(bundle.items, HashMap(bundle.previews), bundle.at))
        Log.i(
            TAG,
            "[AnyDoor] push complete items=${bundle.items.size}, previews=${bundle.previews.size}, " +
                "bytes=${bundle.media.values.sumOf { it.size }} from=$packageName",
        )
    }

    /** 取推送字节：优先当前激活应用，其次其余应用（id 由目标进程生成，跨应用同名概率可忽略） */
    fun pushedMedia(id: String): ByteArray? {
        activePackage?.let { pkg -> pushedBundles[pkg]?.media?.get(id)?.let { return it } }
        pushedBundles.values.forEach { bundle -> bundle.media[id]?.let { return it } }
        return null
    }

    /** 推送式快照；尚未收到任何推送时返回 null */
    fun pushedSnapshot(): Snapshot? {
        val pkg = activePackage ?: return null
        val bundle = pushedBundles[pkg] ?: return null
        if (bundle.items.isEmpty()) return null
        return Snapshot(bundle.items, HashMap(bundle.previews), bundle.at)
    }

    /** 本次浮层会话起点；0 表示尚未有会话（自举阶段允许任意注册） */
    @Volatile
    private var sessionStartedAt = 0L

    fun installProvider(packageName: String, provider: IAnyDoorMediaProvider, sessionAt: Long) {
        providers[packageName] = provider
        providerAt[packageName] = sessionAt
    }

    /** 浮层开始新一轮：丢弃上一轮快照并记录会话起点，只认此后握手触发的注册与推送 */
    fun beginSession(at: Long) {
        sessionStartedAt = at
        snapshotRef = null
    }

    /**
     * 该应用是否已有新鲜推送。
     *
     * 推送在目标应用 `onPause` 瞬间完成，元数据与完整字节同时落地；此后回查
     * `listMedia` 只拿得到缩略图，且在目标被冻结后会失败，覆盖推送会让本来可导出的
     * 候选变成无法导出，因此新鲜推送期内一律以推送为准。
     */
    fun hasFreshPush(packageName: String): Boolean {
        val bundle = pushedBundles[packageName] ?: return false
        return bundle.items.isNotEmpty() &&
            SystemClock.elapsedRealtime() - bundle.at <= PUSH_MAX_AGE_MS
    }

    /** 当前激活应用的 provider；激活应用未注册时返回 null，避免跨应用查询候选 id */
    fun provider(): IAnyDoorMediaProvider? {
        val pkg = activePackage ?: return providers.values.firstOrNull()
        return providers[pkg]
    }

    /** 指定应用的 provider，供该应用自身发起的调用使用 */
    fun providerFor(packageName: String?): IAnyDoorMediaProvider? =
        packageName?.let { providers[it] } ?: provider()

    /**
     * 发布回查得到的快照。
     *
     * 回查（`listMedia` + `fetchPreview`）只有缩略图，慢回查可能晚于推送完成；
     * 若此时该应用已有新鲜推送，直接丢弃，避免把带完整字节的推送快照降级成无法导出的列表。
     */
    fun publishPulled(packageName: String?, snapshot: Snapshot) {
        if (packageName != null) {
            val holder = activePackage
            // 只接受由本次会话握手触发重绑的应用；模块重启后的被动重连（sessionAt=0）不得发布
            val sessionBound = (providerAt[packageName] ?: 0L) >= sessionStartedAt - PUSH_SESSION_SLACK_MS
            if (!sessionBound && !hasFreshPush(packageName)) {
                Log.i(TAG, "[AnyDoor] pulled snapshot dropped: not in session, caller=$packageName")
                return
            }
            // 当前应用刚推送过（用户真正所在的应用），后台应用的回查不得抢占
            if (holder != null && holder != packageName && hasFreshPush(holder)) {
                Log.i(TAG, "[AnyDoor] pulled snapshot dropped: active push from=$holder, caller=$packageName")
                return
            }
            activePackage = packageName
        }
        publishSnapshot(snapshot)
    }

    fun publishSnapshot(snapshot: Snapshot) {
        // 目标应用退到后台后 listMedia 会返回空表（视图已回收），不能把刚拿到的候选清空
        if (snapshot.items.isEmpty()) {
            val current = snapshotRef
            val fresh = current != null && current.items.isNotEmpty() &&
                SystemClock.elapsedRealtime() - current.capturedAt < EMPTY_GUARD_MS
            if (fresh) return
        }
        snapshotRef = snapshot
        snapshotListeners.forEach { runCatching { it() } }
    }

    fun snapshot(): Snapshot? = snapshotRef

    /** 浮层观察快照变化（推送与回查都会触发）；回调可能来自 binder 线程，调用方自行切主线程 */
    fun addSnapshotListener(listener: () -> Unit) {
        snapshotListeners += listener
    }

    fun removeSnapshotListener(listener: () -> Unit) {
        snapshotListeners -= listener
    }

    fun putRender(id: String, bytes: ByteArray) {
        renderCache[id] = bytes
    }

    fun render(id: String): ByteArray? = renderCache[id]

    /** 浮层开始一次抓屏：清空上一轮的底图与完成标记 */
    fun beginCapture() {
        captureActive = true
        captureLock.lock()
        try {
            screenshotRef = null
            screenshotDone = false
        } finally {
            captureLock.unlock()
        }
    }

    /** 抓屏结果：位图为 null 表示失败（含 FLAG_SECURE），用于唤醒等待方 */
    fun publishScreenshot(bitmap: Bitmap?) {
        captureLock.lock()
        try {
            screenshotRef = bitmap
            screenshotDone = true
            captureSignal.signalAll()
        } finally {
            captureLock.unlock()
        }
    }

    /** 等待本次抓屏结果，超时返回 null；未调用 [beginCapture] 时按失败处理 */
    fun awaitScreenshot(timeoutMs: Long): Bitmap? {
        captureLock.lock()
        try {
            var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (!screenshotDone && remaining > 0) {
                remaining = captureSignal.awaitNanos(remaining)
            }
            return screenshotRef
        } finally {
            captureLock.unlock()
        }
    }

    /**
     * 重建本次浮层会话的快照。
     *
     * 只接受 `notBefore`（会话开始时刻）之后到达的推送或 provider 重新注册：
     * 当前应用不是目标应用时不会产生新的推送/注册，此时必须保持空列表并提示，
     * 不能把上一个目标应用留在内存里的候选当成当前页面内容展示或导出。
     * 目标应用被冻结时 binder 调用可能阻塞，用独立线程 + 超时保护。
     */
    fun refreshSnapshot(timeoutMs: Long, notBefore: Long = 0L, previewSide: Int = 256, maxItems: Int = 60) {
        // 目标应用 onPause 后会在后台线程推送候选，这里短暂轮询等待推送落地
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val candidate = pushedSnapshot()
            if (candidate != null &&
                candidate.capturedAt >= notBefore - PUSH_SESSION_SLACK_MS &&
                SystemClock.elapsedRealtime() - candidate.capturedAt <= PUSH_MAX_AGE_MS
            ) {
                publishSnapshot(candidate)
                Log.i(TAG, "[AnyDoor] refresh from push items=${candidate.items.size}")
                // 推送自带完整字节，直接采用；回查只能拿到缩略图，且目标冻结后导出必然失败
                return
            }
            runCatching { Thread.sleep(PUSH_POLL_MS) }
        }
        // 无本次会话推送时才回查 provider：仅拿到缩略图级候选，导出依赖目标进程存活（8.2 失败兜底）
        val sessionProvider = sessionProvider(notBefore) ?: run {
            Log.i(TAG, "[AnyDoor] refresh skipped: no push or provider registration in this session")
            return
        }
        val remain = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        val latch = CountDownLatch(1)
        Thread({
            runCatching { buildSnapshot(sessionProvider.second, maxItems, previewSide) }
                .onSuccess {
                    if (it != null && it.items.isNotEmpty()) {
                        publishPulled(sessionProvider.first, it)
                        Log.i(TAG, "[AnyDoor] refresh items=${it.items.size}, previews=${it.previews.size}")
                    } else {
                        Log.w(TAG, "[AnyDoor] refresh failed: listMedia null")
                    }
                }
                .onFailure { Log.w(TAG, "[AnyDoor] refresh failed", it) }
            latch.countDown()
        }, "anydoor-refresh").start()
        if (!latch.await(remain, TimeUnit.MILLISECONDS)) {
            Log.w(TAG, "[AnyDoor] refresh timeout ${timeoutMs}ms (target may be frozen)")
        }
    }

    /** 本次会话内重新注册过的 provider；优先当前激活应用 */
    private fun sessionProvider(notBefore: Long): Pair<String, IAnyDoorMediaProvider>? {
        val active = activePackage
        if (active != null && (providerAt[active] ?: 0L) >= notBefore) {
            providers[active]?.let { return active to it }
        }
        return providers.entries
            .firstOrNull { (providerAt[it.key] ?: 0L) >= notBefore }
            ?.let { it.key to it.value }
    }

    /** 拉取元数据与缩略图；`listMedia` 失败返回 null，调用方不应覆盖已有快照 */
    fun buildSnapshot(
        provider: IAnyDoorMediaProvider,
        maxItems: Int,
        previewSide: Int,
    ): Snapshot? {
        val json = runCatching { provider.listMedia() }.getOrNull() ?: return null
        val items = AnyDoorMediaItem.listFromJson(json).take(maxItems)
        val previews = HashMap<String, ByteArray>(items.size.coerceAtLeast(1) * 2)
        items.forEach { item ->
            runCatching { provider.fetchPreview(item.id, previewSide) }
                .getOrNull()
                ?.let { previews[item.id] = it }
        }
        return Snapshot(items, previews, SystemClock.elapsedRealtime())
    }

    /** 退出浮层时释放位图与缓存，避免连续唤起造成内存与临时文件累积；保留 provider 供下次唤起复用 */
    fun clear() {
        captureActive = false
        snapshotRef = null
        renderCache.clear()
        captureLock.lock()
        try {
            screenshotRef?.recycle()
            screenshotRef = null
            screenshotDone = false
        } finally {
            captureLock.unlock()
        }
    }
}