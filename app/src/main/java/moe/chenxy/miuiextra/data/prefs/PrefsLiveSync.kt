package moe.chenxy.miuiextra.data.prefs

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * 配置实时同步通道（App 侧发送端）：写入本地 SharedPreferences 后广播该文件的全量键值。
 *
 * 同步链路：hook 安装时读一次远程 prefs 作为初始值；此后运行时取值优先使用本通道广播
 * 携带的全量快照，远程 prefs（[RemotePrefsSync] 异步镜像）只作兜底——镜像存在到达延迟，
 * 不能作为即时值来源。
 *
 * 广播要求发送方持有签名级权限 [PREFS_SYNC_PERMISSION]，防止第三方伪造。
 *
 * @author Art_Chen
 * @since 2026-11-04
 */
object PrefsLiveSync {

    /** 配置变更广播 Action */
    const val ACTION_PREFS_CHANGED = "moe.chenxy.miuiextra.action.PREFS_CHANGED"

    /** 发送方必须持有的签名级权限（清单中声明） */
    const val PREFS_SYNC_PERMISSION = "moe.chenxy.miuiextra.permission.PREFS_SYNC"

    /** Intent extra：配置文件名（Kotlin String） */
    const val EXTRA_PREFS_NAME = "prefs_name"

    /** Intent extra：全量键值（Bundle：key → 类型前缀编码后的字符串，b:/i:/l:/f:/s:/set:） */
    const val EXTRA_PREFS_MAP = "prefs_map"

    /** App 侧：写入完成后广播该配置文件的全量键值 */
    fun notifyChanged(context: Context, prefsName: String) {
        runCatching {
            val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            val bundle = Bundle()
            prefs.all.forEach { (k, v) -> bundle.putString(k, encodeValue(v)) }
            context.sendBroadcast(
                Intent(ACTION_PREFS_CHANGED)
                    .putExtra(EXTRA_PREFS_NAME, prefsName)
                    .putExtra(EXTRA_PREFS_MAP, bundle)
            )
        }.onFailure { android.util.Log.w("Art_Chen", "[PrefsSync] send failed", it) }
    }

    /** App 侧：写入单个配置值（不发广播），供需要自行去抖通知的场景复用 */
    fun applyValue(context: Context, prefsName: String, key: String, value: Any) {
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        prefs.edit().apply {
            when (value) {
                is Boolean -> putBoolean(key, value)
                is Int -> putInt(key, value)
                is Long -> putLong(key, value)
                is Float -> putFloat(key, value)
                is String -> putString(key, value)
                is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
            }
        }.apply()
    }

    /** App 侧：写入单个配置值并立即广播（设置页统一写入口） */
    fun write(context: Context, prefsName: String, key: String, value: Any) {
        applyValue(context, prefsName, key, value)
        notifyChanged(context, prefsName)
    }

    /** 注入进程侧：注册配置变更接收器（幂等由调用方保证）；失败返回 false 并已记录日志 */
    @SuppressLint("UnspecifiedRegisterReceiverFlag") // API 33 以下分支无 flag 要求
    fun registerReceiver(
        context: Context,
        prefsName: String,
        onChanged: (Map<String, String>) -> Unit,
    ): Boolean = runCatching {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.getStringExtra(EXTRA_PREFS_NAME) != prefsName) return
                val extra = intent.getBundleExtra(EXTRA_PREFS_MAP) ?: return
                val map = HashMap<String, String>(extra.size().coerceAtLeast(8))
                extra.keySet().forEach { key ->
                    extra.getString(key)?.let { map[key] = it }
                }
                onChanged(map)
            }
        }
        val filter = IntentFilter(ACTION_PREFS_CHANGED)
        val scheduler = Handler(Looper.getMainLooper())
        // RECEIVER_EXPORTED 为 API 33 常量，低版本沿用无 flag 重载
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(
                receiver, filter, PREFS_SYNC_PERMISSION, scheduler, Context.RECEIVER_EXPORTED
            )
        } else {
            context.registerReceiver(receiver, filter, PREFS_SYNC_PERMISSION, scheduler)
        }
        true
    }.onFailure { Log.w("Art_Chen", "[PrefsSync] register $prefsName failed", it) }
        .getOrDefault(false)

    /** 值编码：类型前缀 + 字面值，接收端按前缀还原类型 */
    fun encodeValue(v: Any?): String = when (v) {
        is Boolean -> "b:$v"
        is Int -> "i:$v"
        is Long -> "l:$v"
        is Float -> "f:$v"
        is Set<*> -> "set:" + v.filterIsInstance<String>().joinToString(",")
        else -> "s:$v"
    }

    /**
     * 解码 Boolean：兼容 Boolean（b:）与以字符串形式存的布尔值（s:）。
     * 与 [decodeInt] 保持同样的类型容忍度，避免同类写入方式不一致时静默回落默认值。
     */
    fun decodeBoolean(v: String?, def: Boolean): Boolean {
        val raw = when {
            v == null -> return def
            v.startsWith("b:") || v.startsWith("s:") -> v.substring(2)
            else -> return def
        }
        return when (raw) {
            "true" -> true
            "false" -> false
            else -> def
        }
    }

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
