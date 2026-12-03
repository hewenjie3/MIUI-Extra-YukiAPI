package moe.chenxy.miuiextra.hooker.anydoor

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import moe.chenxy.miuiextra.anydoor.AnyDoorHandshake
import moe.chenxy.miuiextra.anydoor.AnyDoorMediaItem
import moe.chenxy.miuiextra.anydoor.IAnyDoorBridge
import moe.chenxy.miuiextra.anydoor.IAnyDoorMediaProvider
import moe.chenxy.miuiextra.data.prefs.AnyDoorSettings
import moe.chenxy.miuiextra.hooker.media.AnyDoorMediaRepo
import moe.chenxy.miuiextra.xposed.XposedRuntime

/**
 * 注入侧到模块 App 桥接服务的长连接客户端。
 *
 * 数据通道采用「失焦推送」而非拉取：MIUI 同一服务只允许一个客户端绑定，
 * 且退后台的目标进程会被冻结，拉取会失败；因此在前台绑定时注册 provider，
 * 在 `Activity#onPause` 时把候选一次性推送过去并立即解绑，把绑定让给下一个应用。
 *
 * @author Art_Chen
 * @since 2026-12-02
 */
object AnyDoorBridgeClient {

    private const val TAG = "Art_Chen"
    private const val SERVICE_PACKAGE = "moe.chenxy.miuiextra"
    private const val SERVICE_CLASS = "moe.chenxy.miuiextra.service.AnyDoorBridgeService"
    private const val REBIND_DELAY_MS = 1500L
    private const val CONNECT_TIMEOUT_MS = 3000L
    private const val PREVIEW_SIDE = 256
    private const val MAX_PUSH_ITEMS = 24
    private const val MAX_PUSH_MEDIA_BYTES = 900 * 1024

    private val mainHandler = Handler(Looper.getMainLooper())

    private val rebindTask = Runnable { bindInternal() }

    /**
     * 连接超时看门狗：MIUI 的 WakePathChecker 会「静默拒绝」对未运行应用的 bindService，
     * 既不回调 onServiceConnected 也不回调 onNullBinding，只置 binding 会让重试被永久短路。
     */
    private val connectTimeoutTask = Runnable {
        if (!bound && binding) {
            Log.w(TAG, "[AnyDoor] bind timeout, retry")
            binding = false
            scheduleRebind()
        }
    }

    private var appContext: Context? = null

    private var provider: IAnyDoorMediaProvider? = null

    private var bridge: IAnyDoorBridge? = null

    private var bound = false

    private var binding = false

    private var handshakeRegistered = false

    /** 失焦时若尚未绑定，标记待推送，连接成功后立即推送 */
    private var pendingPush = false

    /** 最近一次收到的握手会话时刻，随注册回传给模块，用于区分本次会话与被动重连 */
    private var handshakeAt = 0L

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            binding = false
            bound = true
            mainHandler.removeCallbacks(connectTimeoutTask)
            Log.i(TAG, "[AnyDoor] bridge connected")
            val bridge = IAnyDoorBridge.Stub.asInterface(service) ?: return
            this@AnyDoorBridgeClient.bridge = bridge
            val mediaProvider = provider ?: return
            val token = localToken()
            if (token.isEmpty()) {
                // 远程 token 尚未下发，稍后重试；注册依赖 token，不能空 token 注册
                scheduleRebind()
                return
            }
            runCatching { bridge.registerMediaProvider(token, mediaProvider, handshakeAt) }
                .onFailure {
                    Log.w(TAG, "[AnyDoor] register provider failed", it)
                    unbindInternal()
                    scheduleRebind()
                    return
                }
            if (pendingPush) {
                pendingPush = false
                pushAsync(bridge)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            bridge = null
            scheduleRebind()
        }

        override fun onBindingDied(name: ComponentName?) {
            unbindInternal()
            scheduleRebind()
        }

        override fun onNullBinding(name: ComponentName?) {
            binding = false
            mainHandler.removeCallbacks(connectTimeoutTask)
            scheduleRebind()
        }
    }

    private val handshakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val received = intent?.getStringExtra(AnyDoorHandshake.EXTRA_TOKEN)
            val local = localToken()
            if (local.isNotEmpty() && received == local) {
                handshakeAt = intent.getLongExtra(AnyDoorHandshake.EXTRA_SESSION_AT, 0L)
                // 握手后强制重建连接：模块 App 可能刚被拉起，旧 binder 已失效
                unbindInternal()
                scheduleRebind()
            }
        }
    }

    /** 由注入侧在安装采集 Hook 时调用；前台的绑定由 [ensureBound] 负责 */
    fun attach(context: Context, mediaProvider: IAnyDoorMediaProvider) {
        appContext = context.applicationContext
        provider = mediaProvider
        ensureHandshakeReceiver()
        bindInternal()
    }

    /** 应用回到前台：建立绑定并注册 provider（供失焦推送使用） */
    fun ensureBound() {
        if (bound || binding) return
        bindInternal()
    }

    /** 应用失焦：先推后断，把唯一绑定名额让给下一个应用 */
    fun pushAndRelease() {
        val bridge = bridge
        if (bridge == null) {
            // 尚未连接：标记待推送，连接成功后再推
            pendingPush = true
            ensureBound()
            return
        }
        pushAsync(bridge)
    }

    /** 后台线程构建并推送元数据、缩略图与可保存字节，完成后解绑 */
    private fun pushAsync(bridge: IAnyDoorBridge) {
        val mediaProvider = provider ?: return
        if (!AnyDoorMediaRepo.isAttached()) return
        Thread({
            val ok = runCatching { doPush(bridge, mediaProvider) }
                .onFailure { Log.w(TAG, "[AnyDoor] push failed", it) }
                .isSuccess
            mainHandler.post {
                unbindInternal()
                if (!ok) {
                    // MIUI 偶发把跨应用事务判为失效（DeadObjectException），重连后补推一次
                    pendingPush = true
                    scheduleRebind()
                }
            }
        }, "anydoor-push").start()
    }

    private fun doPush(bridge: IAnyDoorBridge, mediaProvider: IAnyDoorMediaProvider) {
        val token = localToken()
        if (token.isEmpty()) return
        val json = mediaProvider.listMedia()
        val items = AnyDoorMediaItem.listFromJson(json).take(MAX_PUSH_ITEMS)
        bridge.pushSnapshot(token, json)
        items.forEach { item ->
            runCatching { mediaProvider.fetchPreview(item.id, PREVIEW_SIDE) }
                .getOrNull()
                ?.let { bridge.pushPreview(token, item.id, it) }
        }
        items.forEach { item ->
            runCatching { AnyDoorMediaRepo.fetchExportBytes(item.id, MAX_PUSH_MEDIA_BYTES) }
                .getOrNull()
                ?.let { bridge.pushMedia(token, item.id, it) }
        }
        // 收尾信号：模块侧收到后才把该应用快照置为当前，保证预览与字节已全部到位
        bridge.pushComplete(token)
        Log.i(TAG, "[AnyDoor] pushed ${items.size} items to bridge")
    }

    private fun bindInternal() {
        val context = appContext ?: return
        if (bound || binding) return
        val intent = Intent().setClassName(SERVICE_PACKAGE, SERVICE_CLASS)
        val started = runCatching {
            context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }.onFailure {
            Log.w(TAG, "[AnyDoor] bind bridge failed", it)
        }.getOrDefault(false)
        if (!started) {
            // 模块应用进程未运行 / 被 MIUI 拒绝唤醒：不建立连接，稍后重试
            binding = false
            scheduleRebind()
            return
        }
        binding = true
        mainHandler.removeCallbacks(connectTimeoutTask)
        mainHandler.postDelayed(connectTimeoutTask, CONNECT_TIMEOUT_MS)
    }

    private fun unbindInternal() {
        val context = appContext ?: return
        mainHandler.removeCallbacks(connectTimeoutTask)
        if (bound || binding) {
            runCatching { context.unbindService(connection) }
        }
        bound = false
        binding = false
        bridge = null
    }

    private fun scheduleRebind() {
        mainHandler.removeCallbacks(rebindTask)
        mainHandler.postDelayed(rebindTask, REBIND_DELAY_MS)
    }

    private fun localToken(): String =
        runCatching {
            XposedRuntime.prefString(
                AnyDoorSettings.PREFS_MAIN,
                AnyDoorSettings.KEY_BRIDGE_TOKEN,
                "",
            )
        }.getOrDefault("")

    /** API 31/32 无带 flags 的等价重载，握手广播按默认导出注册；33+ 显式 RECEIVER_EXPORTED */
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun ensureHandshakeReceiver() {
        if (handshakeRegistered) return
        val context = appContext ?: return
        runCatching {
            val filter = IntentFilter(AnyDoorHandshake.ACTION_HANDSHAKE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(handshakeReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(handshakeReceiver, filter)
            }
            handshakeRegistered = true
        }.onFailure { Log.w(TAG, "[AnyDoor] register handshake receiver failed", it) }
    }
}