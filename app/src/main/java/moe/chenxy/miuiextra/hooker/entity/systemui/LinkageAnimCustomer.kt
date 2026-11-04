package moe.chenxy.miuiextra.hooker.entity.systemui

import android.content.Context
import android.content.Intent
import com.highcapable.yukihookapi.hook.entity.YukiBaseHooker
import com.highcapable.yukihookapi.hook.factory.method
import com.highcapable.yukihookapi.hook.type.java.BooleanType
import de.robv.android.xposed.XposedHelpers
import moe.chenxy.miuiextra.hooker.entity.MiWallpaperHook

object LinkageAnimCustomer : YukiBaseHooker() {

    override fun onHook() {
        // HyperOS4(Android17) 的 ClockBaseAnimation 现行签名为
        // doAnimationToAod(boolean toAod, boolean hasNotification)，旧实现依赖的内部结构已不可用，
        // 仅保留联动息屏壁纸动画的关键动作：通知 miwallpaper 播放联动动画
        "com.android.keyguard.clock.animation.ClockBaseAnimation".toClass().method {
            name = "doAnimationToAod"
            param(BooleanType, BooleanType)
        }.hook {
            before {
                val toAod = this.args[0] as Boolean
                val hasNotification = this.args[1] as Boolean

                // 联动动画需要 miwallpaper 侧参与，开关沿用原键位
                MiWallpaperHook.mainPrefs.reload()
                if (!MiWallpaperHook.mainPrefs.getBoolean("override_linkage_wallpaper_anim", false)) {
                    return@before
                }

                runCatching {
                    XposedHelpers.setBooleanField(this.instance, "mToAod", toAod)
                    XposedHelpers.setBooleanField(this.instance, "mHasNotification", hasNotification)
                }

                val context = runCatching {
                    XposedHelpers.getObjectField(
                        XposedHelpers.getObjectField(this.instance, "mMiuiClockController"),
                        "mContext"
                    ) as Context
                }.getOrNull() ?: return@before

                val intent = Intent("chen.action.show_wallpaper_anim")
                intent.`package` = "com.miui.miwallpaper"
                intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                intent.putExtra("toAod", toAod)
                context.sendBroadcast(intent)
            }
        }
    }
}
