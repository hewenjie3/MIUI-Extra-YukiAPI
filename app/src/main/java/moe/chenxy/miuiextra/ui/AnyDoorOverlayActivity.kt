package moe.chenxy.miuiextra.ui

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.view.WindowCompat
import moe.chenxy.miuiextra.R
import moe.chenxy.miuiextra.anydoor.AnyDoorBridgeState
import moe.chenxy.miuiextra.anydoor.AnyDoorBridgeToken
import moe.chenxy.miuiextra.anydoor.AnyDoorHandshake
import moe.chenxy.miuiextra.anydoor.AnyDoorMediaItem
import moe.chenxy.miuiextra.data.prefs.AnyDoorSettings
import moe.chenxy.miuiextra.ui.compose.AnyDoorOverlayScreen
import moe.chenxy.miuiextra.util.AnyDoorMediaExporter
import java.io.File

/**
 * 任意门浮层宿主。
 *
 * 抓屏期间不绘制任何内容（窗口完全透明），确保抓到的画面是底层应用；
 * 抓屏与候选刷新并行，抓屏就绪后一次性渲染底图 + 遮罩 + 候选网格。
 *
 * @author Art_Chen
 * @since 2026-12-02
 */
class AnyDoorOverlayActivity : AppCompatActivity() {

    private var screenshot by mutableStateOf<Bitmap?>(null)

    private var items by mutableStateOf<List<AnyDoorMediaItem>>(emptyList())

    private var previews by mutableStateOf<Map<String, ByteArray>>(emptyMap())

    private var loading by mutableStateOf(true)

    private var contentVisible by mutableStateOf(false)

    /** 内容可见时间：屏蔽 QS 面板收起动画带来的“幽灵点击”，避免浮层刚出现就被误关闭 */
    private var visibleAt = 0L

    /** 本次会话起点：只消费此后（含容差）到达的推送与 provider 注册，避免展示上一个应用的陈旧候选 */
    private var sessionStart = 0L

    private val snapshotListener: () -> Unit = {
        runOnUiThread { applySnapshot() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        setContent {
            // 抓屏完成前不绘制任何内容，否则浮层会进入自己的截图
            if (!contentVisible) {
                Box(Modifier.fillMaxSize().background(Color.Transparent))
            } else {
                AnyDoorOverlayScreen(
                    screenshot = screenshot,
                    items = items,
                    previews = previews,
                    loading = loading,
                    showTargetHint = targetListEmpty(),
                    onClose = { closeOverlay() },
                    onSave = { item -> export(item, share = false, asFile = false) },
                    onShare = { item, asFile -> export(item, share = true, asFile = asFile) },
                )
            }
        }
        startSession()
    }

    override fun onStart() {
        super.onStart()
        AnyDoorBridgeState.addSnapshotListener(snapshotListener)
    }

    override fun onStop() {
        AnyDoorBridgeState.removeSnapshotListener(snapshotListener)
        super.onStop()
    }

    /** `singleInstance` 下磁贴再次点击复用实例走此回调，必须重新开始一轮抓屏与候选刷新 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        startSession()
    }

    /** 开始一轮：刷新 token、清空上一轮状态、并行请求抓屏与候选刷新 */
    private fun startSession() {
        AnyDoorBridgeToken.ensure(this)
        AnyDoorHandshake.requestHandshake(this)
        contentVisible = false
        screenshot = null
        items = emptyList()
        previews = emptyMap()
        loading = true
        sessionStart = SystemClock.elapsedRealtime()
        AnyDoorBridgeState.beginSession(sessionStart)
        AnyDoorBridgeState.beginCapture()
        // 磁贴拉起浮层时快捷面板同时收起，立即抓屏会把收起动画拍进底图；等一帧再请求
        window.decorView.postDelayed({ AnyDoorHandshake.requestCapture(this@AnyDoorOverlayActivity) }, CAPTURE_DELAY_MS)
        startCapture()
        startRefresh()
    }

    /** 抓屏独立线程等待，超时按失败处理，不阻塞候选列表 */
    private fun startCapture() {
        Thread({
            val bitmap = AnyDoorBridgeState.awaitScreenshot(SCREENSHOT_TIMEOUT_MS)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                screenshot = bitmap
                visibleAt = SystemClock.uptimeMillis()
                contentVisible = true
            }
        }, "anydoor-overlay-capture").start()
    }

    /** 候选刷新独立线程：目标应用冻结时靠失焦推送命中，超时只保留已有数据 */
    private fun startRefresh() {
        Thread({
            AnyDoorBridgeState.refreshSnapshot(REFRESH_TIMEOUT_MS, sessionStart)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                applySnapshot()
                loading = false
            }
        }, "anydoor-overlay-refresh").start()
    }

    private fun applySnapshot() {
        val snapshot = AnyDoorBridgeState.snapshot() ?: return
        items = snapshot.items
        previews = snapshot.previews
    }

    private fun closeOverlay() {
        // 面板收起动画的残留点击会落在刚出现的浮层上，短暂屏蔽以免“一开即关”
        if (SystemClock.uptimeMillis() - visibleAt < CLOSE_GUARD_MS) return
        finish()
    }

    /** 浮层与配置同进程，直接读本地 prefs；注入侧才需要 XposedRuntime 的远程读取 */
    private fun targetListEmpty(): Boolean =
        runCatching { AnyDoorSettings.targetPackages(this).isEmpty() }.getOrDefault(false)

    /** 导出阻塞在读取 provider 与写盘，放到后台线程，结果回主线程提示 */
    private fun export(item: AnyDoorMediaItem, share: Boolean, asFile: Boolean) {
        val appContext = applicationContext
        Thread({
            val result = if (share) {
                AnyDoorMediaExporter.share(appContext, item, asFile)
            } else {
                AnyDoorMediaExporter.saveToGallery(appContext, item)
            }
            runOnUiThread { showExportResult(result, share) }
        }, "anydoor-export").start()
    }

    private fun showExportResult(result: AnyDoorMediaExporter.ExportResult, share: Boolean) {
        if (isFinishing || isDestroyed) return
        if (result is AnyDoorMediaExporter.ExportResult.Failure) {
            android.util.Log.w("Art_Chen", "[AnyDoor] export failed: ${result.reason}, share=$share")
        }
        val message = when (result) {
            // 分享面板已拉起，无需额外提示
            is AnyDoorMediaExporter.ExportResult.Success -> if (share) null else getString(R.string.anydoor_save_success)
            is AnyDoorMediaExporter.ExportResult.Failure -> when (result.reason) {
                AnyDoorMediaExporter.ExportResult.Reason.UNAVAILABLE -> getString(R.string.anydoor_export_unavailable)
                AnyDoorMediaExporter.ExportResult.Reason.SHARE_FAILED -> getString(R.string.anydoor_share_failed)
                else -> getString(R.string.anydoor_save_failed)
            }
        }
        message?.let { Toast.makeText(this, it, Toast.LENGTH_SHORT).show() }
    }

    override fun onDestroy() {
        AnyDoorBridgeState.removeSnapshotListener(snapshotListener)
        AnyDoorBridgeState.clear()
        AnyDoorMediaExporter.clearCache(this)
        // 抓屏中转文件单文件覆盖保存，退出即删，避免连续唤起累积
        runCatching { File(cacheDir, "anydoor/capture_latest.png").delete() }
        super.onDestroy()
    }
    private companion object {
        const val SCREENSHOT_TIMEOUT_MS = 1500L

        /** 冷启动时模块进程要先起来、目标应用再重连推送，1.2s 不够；抓屏仍独立按 1.5s 走 */
        const val REFRESH_TIMEOUT_MS = 3000L

        const val CLOSE_GUARD_MS = 700L

        /** 等待快捷面板收起动画播完再抓屏，避免底图带上通知面板 */
        const val CAPTURE_DELAY_MS = 350L
    }
}