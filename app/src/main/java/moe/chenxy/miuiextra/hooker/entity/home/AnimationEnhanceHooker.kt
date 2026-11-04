package moe.chenxy.miuiextra.hooker.entity.home

import android.R.attr.classLoader
import moe.chenxy.miuiextra.xposed.BaseHooker
import moe.chenxy.miuiextra.xposed.method
import moe.chenxy.miuiextra.xposed.XC_MethodHook
import moe.chenxy.miuiextra.xposed.XposedHelpers


object AnimationEnhanceHooker : BaseHooker() {
    override fun onHook() {
        // Force enable breakable anim support
        "com.miui.home.launcher.common.DeviceLevelUtils".toClass().apply {
            method {
                name = "isUseSimpleAnim"
            }.hook {
                replaceToFalse()
            }
        }

        "com.miui.home.launcher.common.BlurUtils".toClass().apply {
            method {
                name = "isUseCompleteRecentsBlurAnimation"
            }.hook {
                replaceToTrue()
            }
        }
    }
}