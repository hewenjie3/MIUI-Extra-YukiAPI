package moe.chenxy.miuiextra.data.prefs

import android.content.Context
import android.content.Intent

/**
 * 配置实时同步通道（App 侧发送端）。
 *
 * 背景：LSPosed daemon 对 XSharedPreferences 的读取存在缓存且失效存在延迟，
 * 无法满足"开关切换后立即生效"的需求；而 hook 安装时的首次读取始终可靠。
 *
 * 架构：注入进程在 hook 安装时读取一次配置作为初始值；之后 App 侧每次写入
 * 完成即广播该配置文件的全量键值，注入进程的运行时接收器实时更新内存态。
 * 广播要求发送方持有签名级权限 [PREFS_SYNC_PERMISSION]，防止第三方伪造。
 */
object PrefsLiveSync {

    /** 配置变更广播 Action */
    const val ACTION_PREFS_CHANGED = "moe.chenxy.miuiextra.action.PREFS_CHANGED"

    /** 发送方必须持有的签名级权限（清单中声明） */
    const val PREFS_SYNC_PERMISSION = "moe.chenxy.miuiextra.permission.PREFS_SYNC"

    /** Intent extra：配置文件名（Kotlin String） */
    const val EXTRA_PREFS_NAME = "prefs_name"

    /** Intent extra：全量键值表 HashMap<String, String>，值带类型前缀编码（b:/i:/l:/f:/s:） */
    const val EXTRA_PREFS_MAP = "prefs_map"

    /** App 侧：写入完成后广播该配置文件的全量键值 */
    fun notifyChanged(context: Context, prefsName: String) {
        runCatching {
            val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            val encoded = HashMap<String, String>(prefs.all.size.coerceAtLeast(16))
            prefs.all.forEach { (k, v) -> encoded[k] = encodeValue(v) }
            context.sendBroadcast(
                Intent(ACTION_PREFS_CHANGED)
                    .putExtra(EXTRA_PREFS_NAME, prefsName)
                    .putExtra(EXTRA_PREFS_MAP, encoded)
            )
        }.onFailure { android.util.Log.w("Art_Chen", "[PrefsSync] send failed", it) }
    }

    /** 值编码：类型前缀 + 字面值，接收端按前缀还原类型 */
    fun encodeValue(v: Any?): String = when (v) {
        is Boolean -> "b:$v"
        is Int -> "i:$v"
        is Long -> "l:$v"
        is Float -> "f:$v"
        else -> "s:$v"
    }

    /** 解码 Boolean（缺失或类型不符时返回默认值） */
    fun decodeBoolean(v: String?, def: Boolean): Boolean =
        if (v != null && v.startsWith("b:")) v.substring(2) == "true" else def

    /**
     * 解码 Int：同时兼容 Int（i:）与以字符串形式存的数值（s:）。
     *
     * `chen_volume_animation_effect` 在设置页按 String 写入，广播里带的是 `s:1`；
     * 若严格只认 `i:`，运行中切换音量动效会被静默忽略，只能重启 SystemUI 才生效。
     */
    fun decodeInt(v: String?, def: Int): Int {
        val raw = when {
            v == null -> return def
            v.startsWith("i:") || v.startsWith("s:") -> v.substring(2)
            else -> return def
        }
        return raw.toIntOrNull() ?: def
    }
}
