package moe.chenxy.miuiextra.data.prefs

/**
 * 液态玻璃参数定义：设置页与 SystemUI Hook 共用同一套 key、默认值与调整范围。
 * 槽位含义与系统 notification_glass_params_normal 一致，数值均为对
 * 药丸专用基线（按 6dp 高度重标）对应槽位的百分比调整，0 表示不偏移。
 */
object GlassSettings {

    /** 功能开关 */
    const val KEY_ENABLED = "home_handle_liquid_glass"

    /** 镜面层开关（Int 0/1）：开启后在药丸上叠加镜面高光、顶面柔光与厚度阴影 */
    const val KEY_BORDER_ENABLED = "home_handle_glass_border_enabled"

    /** 镜面强度（0-20）：线性映射为 14%~40% 的镜面 alpha，默认 9 ≈ 26% */
    const val KEY_BORDER_STRENGTH = "home_handle_glass_border_strength"

    /** 镜面强度上限与默认值 */
    const val BORDER_STRENGTH_MAX = 20
    const val BORDER_STRENGTH_DEFAULT = 9

    /** 参数 key 前缀 */
    const val PREFIX = "home_handle_glass_"

    data class Param(
        val key: String,
        val label: String,
        val min: Int,
        val max: Int,
        val def: Int,
        /** 系统玻璃参数槽位，-1 表示模糊/缩放等非槽位参数 */
        val slot: Int = -1,
        val boundMin: Float = 0f,
        val boundMax: Float = 0f,
        /** 调整方向取反（边缘羽化） */
        val invert: Boolean = false,
    ) {
        val prefKey: String get() = GlassSettings.PREFIX + key
    }

    val params: List<Param> = listOf(
        Param("luminance", "明度混合", -100, 200, 0, 4, 0f, 2f),
        Param("saturation", "材质饱和度", -100, 200, 0, 5, 0f, 3f),
        Param("brightness", "混合亮度", -100, 200, 0, 6, -1f, 1f),
        Param("alpha", "内层不透明度", -100, 200, 0, 14, 0f, 2f),
        Param("refraction", "折射率", -100, 200, 0, 32, 1f, 5f),
        Param("thickness", "光学厚度", -100, 200, 0, 21, 0f, 120f),
        Param("background_saturation", "背景饱和度", -100, 200, 0, 33, 0f, 3f),
        Param("background_brightness", "背景亮度", -100, 200, 0, 34, -1f, 1f),
        Param("burn", "背景烧灼", -100, 200, 0, 35, 0f, 1f),
        Param("edge", "边缘宽度", -100, 200, 0, 19, 0f, 100f),
        Param("edge_feather", "边缘羽化", -100, 200, 0, 24, 0f, 2f, true),
        Param("reflection_offset", "反射偏移", -100, 200, 0, 22, 0f, 1000f),
        Param("light", "高光强度", -100, 200, 0, 28, 0f, 2f),
        Param("darker", "压暗强度", -100, 200, 0, 7, 0f, 1f),
        Param("refraction_blur", "折射模糊", 0, 200, 0),
        Param("background_blur", "背景模糊", 0, 200, 60),
        Param("background_scale", "背景缩放", 0, 200, 32),
        Param("background_opacity", "背景不透明度", 0, 200, 53),
    )

    /** 镜面强度滑条（prefKey == KEY_BORDER_STRENGTH），复用 GlassSlider 渲染 */
    val borderStrength = Param(
        "border_strength", "镜面强度",
        0, BORDER_STRENGTH_MAX, BORDER_STRENGTH_DEFAULT,
    )

    /** 参数 key 是否属于液态玻璃配置 */
    fun isGlassKey(key: String): Boolean =
        key == KEY_ENABLED || key == KEY_BORDER_ENABLED || key == KEY_BORDER_STRENGTH ||
            key.startsWith(PREFIX)
}
