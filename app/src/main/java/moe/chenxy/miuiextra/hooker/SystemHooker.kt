package moe.chenxy.miuiextra.hooker

import android.os.Handler
import android.os.Looper
import android.util.Log
import moe.chenxy.miuiextra.hooker.framework.ImmersiveWindowHooker
import moe.chenxy.miuiextra.hooker.framework.SystemGestureRelayHooker
import moe.chenxy.miuiextra.hooker.framework.VibratorMapHooker
import moe.chenxy.miuiextra.hooker.theme.ThemeDrmBypass

/**
 * system_server 侧 Hook 入口。
 *
 * 仅保留对外公开的功能：震动重映射、手势条事件中继、主题 DRM 破解。
 *
 * @author Art_Chen
 * @since 2026-10-20
 */
object SystemHooker {

    private const val TAG = "Art_Chen"

    /** 安装摘要延迟打印：默认 2MiB 日志缓冲会在开机阶段冲掉安装期日志，延迟补打一条便于自查 */
    private const val SUMMARY_DELAY_MS = 20_000L

    fun onHook() {
        val failed = ArrayList<String>(4)
        // 各模块面向不同的系统类与版本特性，单独容错：一个模块安装失败不得中断其余模块
        install("VibratorMapHooker", failed) { VibratorMapHooker.onHook() }
        // 手势事件中继（system_server 端），配合 SystemUI 侧 ChenInputEventDispatcher
        // 实现手势条全场景（应用内）跟手
        install("SystemGestureRelayHooker", failed) { SystemGestureRelayHooker.onHook() }

        // 逐应用沉浸：按窗口裁空 navigationBars 源，替代 SystemUI 侧全局 inset 改写
        install("ImmersiveWindowHooker", failed) { ImmersiveWindowHooker.onHook() }

        // 主题破解：常驻安装 DRM 绕过，开关在每次校验调用时读取。
        // system_server 启动极早，若在安装时依赖远程配置，可能因时序问题
        // 导致整次开机内的定时 DRM 校验未被拦截、主题被还原。
        install("ThemeDrmBypass", failed) { ThemeDrmBypass.install() }

        scheduleSummary(failed)
    }

    private inline fun install(
        name: String,
        failed: MutableList<String>,
        block: () -> Unit,
    ) {
        runCatching(block).onFailure {
            failed.add(name)
            Log.w(TAG, "[SystemHooker] $name install failed", it)
        }
    }

    /** 延迟补打安装摘要：安装瞬间的日志在开机日志洪峰中很快被冲掉 */
    private fun scheduleSummary(failed: List<String>) {
        val summary = "[SystemHooker] modules installed ${4 - failed.size}/4" +
            if (failed.isEmpty()) "" else ", failed=${failed.joinToString()}"
        runCatching {
            Handler(Looper.getMainLooper()).postDelayed(
                { Log.w(TAG, summary) },
                SUMMARY_DELAY_MS
            )
        }
    }
}
