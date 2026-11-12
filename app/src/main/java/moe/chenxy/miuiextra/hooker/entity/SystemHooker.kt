package moe.chenxy.miuiextra.hooker.entity

import moe.chenxy.miuiextra.hooker.entity.framework.ImmersiveWindowHooker
import moe.chenxy.miuiextra.hooker.entity.framework.SystemGestureRelayHooker
import moe.chenxy.miuiextra.hooker.entity.framework.VibratorMapHooker
import moe.chenxy.miuiextra.hooker.entity.theme.ThemeDrmBypass

/**
 * system_server 侧 Hook 入口。
 *
 * 仅保留对外公开的功能：震动重映射、手势条事件中继、主题 DRM 破解。
 *
 * @author Art_Chen
 * @since 2026-10-20
 */
object SystemHooker {

    fun onHook() {
        // 震动重映射
        VibratorMapHooker.onHook()
        // 手势事件中继（system_server 端），配合 SystemUI 侧 ChenInputEventDispatcher
        // 实现手势条全场景（应用内）跟手
        SystemGestureRelayHooker.onHook()

        // 逐应用沉浸：按窗口裁空 navigationBars 源，替代 SystemUI 侧全局 inset 改写
        ImmersiveWindowHooker.onHook()

        // 主题破解：常驻安装 DRM 绕过，开关在每次校验调用时读取。
        // system_server 启动极早，若在安装时依赖远程配置，可能因时序问题
        // 导致整次开机内的定时 DRM 校验未被拦截、主题被还原。
        ThemeDrmBypass.install()
    }
}
