package moe.chenxy.miuiextra.hooker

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

    fun onHook() {
        // 各模块面向不同的系统类与版本特性，单独容错：一个模块安装失败不得中断其余模块
        install("VibratorMapHooker") { VibratorMapHooker.onHook() }
        // 手势事件中继（system_server 端），配合 SystemUI 侧 ChenInputEventDispatcher
        // 实现手势条全场景（应用内）跟手
        install("SystemGestureRelayHooker") { SystemGestureRelayHooker.onHook() }

        // 逐应用沉浸：按窗口裁空 navigationBars 源，替代 SystemUI 侧全局 inset 改写
        install("ImmersiveWindowHooker") { ImmersiveWindowHooker.onHook() }

        // 主题破解：常驻安装 DRM 绕过，开关在每次校验调用时读取。
        // system_server 启动极早，若在安装时依赖远程配置，可能因时序问题
        // 导致整次开机内的定时 DRM 校验未被拦截、主题被还原。
        install("ThemeDrmBypass") { ThemeDrmBypass.install() }
    }

    private inline fun install(name: String, block: () -> Unit) {
        runCatching(block).onFailure { Log.w(TAG, "[SystemHooker] $name install failed", it) }
    }
}
