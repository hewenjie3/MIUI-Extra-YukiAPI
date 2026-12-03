package moe.chenxy.miuiextra.data.prefs

import android.content.Context
import android.content.SharedPreferences

/**
 * 任意门配置键名、默认值与读写入口的唯一来源。
 *
 * 设置页、磁贴、桥接服务与注入侧 Hook 均从这里取键名与默认值，避免键名在各处散落硬编码；
 * 默认值同时被 [DefaultSettings] 引用，保证「设置页初值」与「Hook 侧兜底值」同源。
 *
 * @author Art_Chen
 * @since 2026-12-02
 */
object AnyDoorSettings {

    /** 任意门配置所属的 SharedPreferences 文件名（与远程镜像 group 一致） */
    const val PREFS_MAIN = "chen_main_settings"

    const val KEY_ENABLED = "anydoor_enabled"
    const val KEY_TARGET_LIST = "anydoor_target_list"
    const val KEY_DEFAULT_ACTION = "anydoor_default_action"
    const val KEY_MIN_SIZE_PX = "anydoor_min_size_px"

    /** 安装级桥接 token：App 首次启动生成，注入侧经远程 prefs 读取 */
    const val KEY_BRIDGE_TOKEN = "anydoor_bridge_token"

    const val DEFAULT_ENABLED = false
    const val DEFAULT_TARGET_LIST = ""
    const val DEFAULT_ACTION = 0
    const val DEFAULT_MIN_SIZE_PX = 150

    /** 默认行为：0 预览 / 1 保存 / 2 分享 */
    const val ACTION_PREVIEW = 0
    const val ACTION_SAVE = 1
    const val ACTION_SHARE = 2

    fun enabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, DEFAULT_ENABLED)

    fun setEnabled(context: Context, value: Boolean) =
        PrefsLiveSync.write(context, PREFS_MAIN, KEY_ENABLED, value)

    fun defaultAction(context: Context): Int =
        prefs(context).getInt(KEY_DEFAULT_ACTION, DEFAULT_ACTION)

    fun setDefaultAction(context: Context, value: Int) =
        PrefsLiveSync.write(context, PREFS_MAIN, KEY_DEFAULT_ACTION, value)

    fun minSizePx(context: Context): Int =
        prefs(context).getInt(KEY_MIN_SIZE_PX, DEFAULT_MIN_SIZE_PX)

    fun setMinSizePx(context: Context, value: Int) =
        PrefsLiveSync.write(context, PREFS_MAIN, KEY_MIN_SIZE_PX, value)

    /** 汇总目标应用包名集合（逗号分隔存储，空串表示没有任何目标） */
    fun targetPackages(context: Context): Set<String> =
        parseTargets(prefs(context).getString(KEY_TARGET_LIST, DEFAULT_TARGET_LIST))

    fun setTargetPackages(context: Context, packages: Set<String>) =
        PrefsLiveSync.write(context, PREFS_MAIN, KEY_TARGET_LIST, packages.joinToString(","))

    fun containsTarget(context: Context, packageName: String): Boolean =
        packageName in targetPackages(context)

    /** 解析逗号分隔的包名列表，去空、去重；供 App 侧与注入侧共用 */
    fun parseTargets(raw: String?): Set<String> =
        raw.orEmpty().split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_MAIN, Context.MODE_PRIVATE)
}