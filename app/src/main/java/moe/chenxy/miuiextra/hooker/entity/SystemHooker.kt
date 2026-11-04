package moe.chenxy.miuiextra.hooker.entity

import android.animation.ObjectAnimator
import android.os.Binder
import android.os.Parcel
import android.os.VibrationEffect
import android.view.Display
import com.highcapable.yukihookapi.hook.entity.YukiBaseHooker
import com.highcapable.yukihookapi.hook.factory.method
import com.highcapable.yukihookapi.hook.type.android.IBinderClass
import com.highcapable.yukihookapi.hook.type.java.BooleanType
import com.highcapable.yukihookapi.hook.type.java.FloatType
import com.highcapable.yukihookapi.hook.type.java.IntType
import com.highcapable.yukihookapi.hook.type.java.LongType
import com.highcapable.yukihookapi.hook.type.java.StringClass
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedHelpers
import moe.chenxy.miuiextra.BuildConfig
import moe.chenxy.miuiextra.hooker.entity.SystemHooker.toClass
import moe.chenxy.miuiextra.hooker.entity.framework.SystemGestureRelayHooker
import moe.chenxy.miuiextra.hooker.entity.framework.VibratorMapHooker
import moe.chenxy.miuiextra.utils.ChenUtils

object SystemHooker : YukiBaseHooker() {
    val mainPrefs = XSharedPreferences(BuildConfig.APPLICATION_ID, "chen_main_settings")
    private val wallpaperZoomPrefs =
        XSharedPreferences(BuildConfig.APPLICATION_ID, "chen_wallpaper_zoom_settings")

    /**
     * 按配置刷新 ColorFade 亮/灭屏动画时长。
     *
     * HyperOS4(Android17) 用本方法替代原先在 DisplayPowerController#initialize 中
     * 注册广播的方式：每次屏幕状态切换时按当前配置刷新，天然支持配置热更新。
     *
     * @param thiz DisplayPowerController 实例
     * @param offDuration 灭屏动画时长（毫秒）
     * @param onDuration 亮屏动画时长（毫秒）
     */
    private fun applyColorFadeDuration(thiz: Any, offDuration: Int, onDuration: Int) {
        runCatching {
            val offAnimator =
                XposedHelpers.getObjectField(thiz, "mColorFadeOffAnimator") as ObjectAnimator
            offAnimator.duration = offDuration.toLong()
        }
        runCatching {
            val onAnimator =
                XposedHelpers.getObjectField(thiz, "mColorFadeOnAnimator") as ObjectAnimator
            onAnimator.duration = onDuration.toLong()
        }
    }

    override fun onHook() {
        // Vibrator Mapper
        loadHooker(VibratorMapHooker)
        // 手势事件中继（system_server 端），配合 SystemUI 侧 ChenInputEventDispatcher
        // 实现手势条全场景（应用内）跟手
        loadHooker(SystemGestureRelayHooker)
//        loadHooker(StartingWindowOptimize)

        // 主题破解：绕过 framework DRM 校验，防止第三方主题被系统自动还原
        run {
            mainPrefs.reload()
            if (mainPrefs.getBoolean("theme_compatible_enabled", false)) {
                moe.chenxy.miuiextra.hooker.entity.theme.ThemeDrmBypass.install()
            }
        }

        // Hook for Wallpaper Scale Settings
        // HyperOS4(Android17) 签名由 updateWallpaperOffset(WindowState, boolean) 变为 (WindowState)Z，需先探测
        val wallpaperController = "com.android.server.wm.WallpaperController".toClass()
        val windowStateClass = "com.android.server.wm.WindowState".toClass()
        val isLegacyWallpaperOffset = ChenUtils.hasMethodSignature(
            wallpaperController,
            "updateWallpaperOffset",
            windowStateClass,
            BooleanType
        )
        wallpaperController.method {
            name = "updateWallpaperOffset"
            if (isLegacyWallpaperOffset) param(windowStateClass, BooleanType)
            else param(windowStateClass)
        }.hook {
            before {
                wallpaperZoomPrefs.reload()
                if (wallpaperZoomPrefs.getInt("wallpaper_scale_val", -1) != -1) {
                    val scaleNew =
                        (wallpaperZoomPrefs.getInt("wallpaper_scale_val", 120).toFloat() / 100)
                    XposedHelpers.setFloatField(this.instance, "mMaxWallpaperScale", scaleNew)
                }
            }
        }
        // Hook for disable MiBridge FPS Change Interface
        "com.android.server.display.DisplayManagerServiceImpl".toClass().method {
                name = "appRequestChangeSceneRefreshRate"
                param(Parcel::class.java)
        }.hook {
            before {
                mainPrefs.reload()
                if (mainPrefs.getBoolean(
                        "force_disable_mibridge_dynamic_refresh_scene",
                        false
                    )
                ) {
                    val data = this.args[0] as Parcel
                    data.enforceInterface("android.view.android.hardware.display.IDisplayManager")
                    val callingUid = Binder.getCallingUid()
                    val targetPkgName = data.readString()
                    val maxRefreshRate = data.readInt()
                    if (callingUid < 10000) {
                        val token = Binder.clearCallingIdentity()
                        Binder.restoreCallingIdentity(token)
                    }
                    this.result = true
                }
            }
        }

        // HyperOS4(Android17) 不再调用 DisplayPowerController#initialize(int)，
        // 改为在每次 setScreenState 时按当前配置刷新 ColorFade 动画时长（幂等，支持配置热更新）
        if (mainPrefs.getBoolean("color_fade_anim_smoothly", false)) {
            "com.android.server.display.DisplayPowerController".toClass().apply {
                method {
                    name = "setScreenState"
                    param(IntType)
                }.hook {
                    before {
                        mainPrefs.reload()
                        applyColorFadeDuration(
                            this.instance,
                            mainPrefs.getInt("screen_off_color_fade_anim_val", 450),
                            mainPrefs.getInt("screen_on_color_fade_anim_val", 800)
                        )
                    }
                }
            }
        }

        if (mainPrefs.getBoolean("do_not_override_pending_transition", false)) {
            "com.android.server.wm.ActivityClientController".toClass().method {
                name = "overridePendingTransition"
                param(IBinderClass, StringClass, IntType, IntType, IntType)
            }.hook {
                before {
                    // Skip if exit Anim is not null.
                    if (this.args[2] != 0 && this.args[3] != 0) {
                        this.result = null
                    }
                }
            }
        }

        if (mainPrefs.getBoolean("override_linkage_wallpaper_anim", false)
            && mainPrefs.getBoolean("lineage_aod_chen_wallpaper_anim", false)) {
            "com.android.server.power.PowerManagerService".toClass().apply {
                method {
                    name = "readConfigurationLocked"
                }.hook {
                    after {
                        XposedHelpers.callMethod(
                            this.instance,
                            "setDozeAfterScreenOffInternal",
                            false
                        )
                    }
                }

                method {
                    name = "setDozeAfterScreenOffInternal"
                }.hook {
                    before {
                        this.args[0] = false
                    }
                }
            }
        }
    }
}