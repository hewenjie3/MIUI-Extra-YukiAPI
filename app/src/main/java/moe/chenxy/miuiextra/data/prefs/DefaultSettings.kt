package moe.chenxy.miuiextra.data.prefs

import android.content.Context
import android.content.SharedPreferences

/**
 * 新用户默认配置：仅在对应配置文件为空时写入一次，已有配置不受影响。
 */
object DefaultSettings {

    private const val MAIN = "chen_main_settings"
    private const val VIBRATOR = "chen_vibrator_settings"
    private const val VIBRATOR_EFFECT = "chen_vibrator_effect_settings"

    private val MAIN_DEFAULTS: Map<String, Any> = linkedMapOf(
        // 手势条动画
        "chen_home_handle_anim" to true,
        "home_handle_follow_enabled" to true,
        "home_handle_follow_max" to 160,
        "chen_home_handle_anim_turbo_mode" to true,
        "chen_home_handle_no_space" to true,
        "chen_home_handle_lift_apps" to "com.tencent.mm,com.ss.android.ugc.aweme",

        // 应用内状态
        "home_handle_setting_transdegree_normal" to 60,
        "home_handle_setting_scalex_normal" to 120,
        "home_handle_setting_scaley_normal" to 100,
        "home_handle_setting_offsetx_normal" to 0,
        "home_handle_setting_offsety_normal" to 0,
        "home_handle_setting_duration_alpha_normal" to 600,
        "home_handle_setting_duration_scale_normal" to 600,
        "home_handle_setting_duration_xy_normal" to 600,

        // 桌面状态
        "home_handle_setting_transdegree_home" to 0,
        "home_handle_setting_scalex_home" to 100,
        "home_handle_setting_scaley_home" to 100,
        "home_handle_setting_offsetx_home" to 0,
        "home_handle_setting_offsety_home" to 0,
        "home_handle_setting_duration_alpha_home" to 1200,
        "home_handle_setting_duration_scale_home" to 1200,
        "home_handle_setting_duration_xy_home" to 1000,

        // 按下状态
        "home_handle_setting_transdegree_pressed" to 30,
        "home_handle_setting_scalex_pressed" to 60,
        "home_handle_setting_scaley_pressed" to 120,
        "home_handle_setting_offsetx_pressed" to 0,
        "home_handle_setting_offsety_pressed" to 0,
        "home_handle_setting_duration_alpha_pressed" to 600,
        "home_handle_setting_duration_scale_pressed" to 600,
        "home_handle_setting_duration_xy_pressed" to 600,

        // 液态玻璃（默认开启）
        GlassSettings.KEY_ENABLED to true,
        GlassSettings.KEY_BORDER_ENABLED to 1,
        GlassSettings.KEY_BORDER_STRENGTH to GlassSettings.BORDER_STRENGTH_DEFAULT,
        "home_handle_glass_luminance" to 0,
        "home_handle_glass_saturation" to 0,
        "home_handle_glass_brightness" to 0,
        "home_handle_glass_alpha" to 60,
        "home_handle_glass_refraction" to 0,
        "home_handle_glass_thickness" to 0,
        "home_handle_glass_background_saturation" to -50,
        "home_handle_glass_background_brightness" to -20,
        "home_handle_glass_burn" to 0,
        "home_handle_glass_edge" to 100,
        "home_handle_glass_edge_feather" to 40,
        "home_handle_glass_reflection_offset" to 0,
        "home_handle_glass_light" to 0,
        "home_handle_glass_darker" to -40,
        "home_handle_glass_refraction_blur" to 0,
        "home_handle_glass_background_blur" to 45,
        "home_handle_glass_background_scale" to 55,
        "home_handle_glass_background_opacity" to 55,

        // 音量条
        "use_chen_volume_animation" to true,
        "chen_volume_animation_effect" to "2",
        "chen_volume_step_haptic" to true,

        // 主题兼容
        "theme_compatible_enabled" to true,

        // 任意门（首版仅静态图片提取）
        AnyDoorSettings.KEY_ENABLED to AnyDoorSettings.DEFAULT_ENABLED,
        AnyDoorSettings.KEY_TARGET_LIST to AnyDoorSettings.DEFAULT_TARGET_LIST,
        AnyDoorSettings.KEY_DEFAULT_ACTION to AnyDoorSettings.DEFAULT_ACTION,
        AnyDoorSettings.KEY_MIN_SIZE_PX to AnyDoorSettings.DEFAULT_MIN_SIZE_PX,
    )

    private val VIBRATOR_DEFAULTS: Map<String, Any> = linkedMapOf(
        "enable_vibrator_remap" to true,
        "vibrator_remap_strength" to 3,
        // 时长区间 → 预置效果 ID：设置页与 Hook 必须同源，否则未改动时页面展示与生效值不一致
        "map_range_1_10" to "5",
        "map_range_11_20" to "7",
        "map_range_21_40" to "8",
        "map_range_41_70" to "3",
        "map_range_71_500" to "1",
    )

    private val VIBRATOR_EFFECT_DEFAULTS: Map<String, Any> = linkedMapOf(
        "enable_vibrator_effect_remap" to true,
    )

    /**
     * hook 侧兜底取值：远程配置尚未下发（如重装后首次开机、注入进程先于 App 启动）时，
     * 使用与种子默认值同源的出厂值，保证开机即按默认配置生效，无需重启 SystemUI。
     */
    private fun defaultOf(key: String): Any? =
        MAIN_DEFAULTS[key] ?: VIBRATOR_DEFAULTS[key] ?: VIBRATOR_EFFECT_DEFAULTS[key]

    fun defaultBoolean(key: String, def: Boolean): Boolean =
        defaultOf(key) as? Boolean ?: def

    fun defaultInt(key: String, def: Int): Int =
        defaultOf(key) as? Int ?: def

    fun defaultString(key: String, def: String): String =
        defaultOf(key) as? String ?: def

    /** 补齐缺失键的出厂默认值，不覆盖用户已有配置（保证设置页初值与 Hook 兜底一致）。 */
    fun seedIfNeeded(context: Context) {
        val groups = listOf(MAIN to MAIN_DEFAULTS, VIBRATOR to VIBRATOR_DEFAULTS, VIBRATOR_EFFECT to VIBRATOR_EFFECT_DEFAULTS)
        groups.forEach { (name, values) ->
            if (seed(context, name, values)) PrefsLiveSync.notifyChanged(context, name)
        }
    }

    private fun seed(context: Context, name: String, values: Map<String, Any>): Boolean {
        val prefs: SharedPreferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val missing = values.filterKeys { !prefs.contains(it) }
        if (missing.isEmpty()) return false
        val editor = prefs.edit()
        missing.forEach { (key, value) ->
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is String -> editor.putString(key, value)
            }
        }
        editor.apply()
        return true
    }
}
