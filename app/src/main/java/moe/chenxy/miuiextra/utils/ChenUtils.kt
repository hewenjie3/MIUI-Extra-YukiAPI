package moe.chenxy.miuiextra.utils

import android.content.Context
import android.os.Build.VERSION
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Log
import java.util.concurrent.TimeUnit

class ChenUtils {
    companion object {
        private const val TAG = "Art_Chen"

        /** Android 版本代号，含 Android 16(B)/17(C)，供各 Hooker 做 OS4 专属分支。 */
        enum class AndroidVersion(val releaseCode: Int) {
            C(17),
            B(16),
            V(15),
            U(14),
            T(13),
            S(12),
        }

        /** HyperOS 版本属性（如 "OS4.0"） */
        private const val PROP_MI_OS_VERSION = "ro.mi.os.version.name"

        /**
         * 判断是否 HyperOS 4 及以上。
         *
         * @return 是 HyperOS4+ 返回 true；无法解析版本时返回 false
         */
        fun isHyperOS4OrAbove(): Boolean = getHyperOsMajorVersion() >= 4

        /**
         * 解析 HyperOS 主版本号。
         *
         * @return 主版本号（如 OS4.0 -> 4）；解析失败返回 -1
         */
        fun getHyperOsMajorVersion(): Int {
            val raw = getSystemProperty(PROP_MI_OS_VERSION) ?: return -1
            val matched = Regex("OS(\\d+)").find(raw) ?: return -1
            return matched.groupValues[1].toIntOrNull() ?: -1
        }

        private fun getSystemProperty(key: String): String? {
            return runCatching {
                val propClass = Class.forName("android.os.SystemProperties")
                propClass.getMethod("get", String::class.java).invoke(null, key) as? String
            }.getOrNull()
        }


        fun performVibrateClick(context: Context) {
            val vibrator = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vibrator.defaultVibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
        }

        fun performVibrateHeavyClick(context: Context) {
            val vibrator = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vibrator.defaultVibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
        }

        fun performVibrateAnyIndex(context: Context, id: Int) {
            val vibrator = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vibrator.defaultVibrator.vibrate(VibrationEffect.createPredefined(id))
        }

        fun cancelAnyVibration(context: Context) {
            val vibrator = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vibrator.cancel()
        }

        fun lerp(start: Float, stop: Float, amount: Float): Float {
            return start + (stop - start) * amount
        }

        /**
         * 以 root 执行 shell 命令。
         *
         * su 授权失败时原实现静默无感知（不等待进程结束、不检查退出码），
         * 导致"重启 SystemUI"按钮看似点击成功实际命令从未执行。
         *
         * @param command 待执行的命令
         * @return 命令执行成功（退出码 0）返回 true；su 不可用或执行失败返回 false
         */
        fun execShell(command: String): Boolean {
            return try {
                val p = Runtime.getRuntime().exec(arrayOf("su", "-c", command))
                val finished = p.waitFor(5, TimeUnit.SECONDS)
                if (!finished) {
                    p.destroy()
                    Log.e(TAG, "execShell timeout, cmd=$command")
                    return false
                }
                val exitCode = p.exitValue()
                if (exitCode != 0) {
                    Log.e(TAG, "execShell failed, exit=$exitCode, cmd=$command")
                }
                exitCode == 0
            } catch (t: Throwable) {
                Log.e(TAG, "execShell error, cmd=$command", t)
                false
            }
        }

        /**
         * 判断目标类（含其父类）是否声明了指定签名的方法
         *
         * 用于兼容不同 Android/HyperOS 版本上系统方法签名发生变化（参数个数、参数类型改变）的场景，
         * 避免 YukiHookAPI 找不到方法时直接抛出 NoSuchMethodError 导致 Hook 失效
         *
         * @param clazz 目标类
         * @param methodName 方法名
         * @param paramTypes 参数类型（基础类型请传入原始类型，如 Long::class.javaPrimitiveType）
         * @return 存在该方法返回 true，否则返回 false
         */
        fun hasMethodSignature(
            clazz: Class<*>,
            methodName: String,
            vararg paramTypes: Class<*>
        ): Boolean {
            var current: Class<*>? = clazz
            while (current != null) {
                if (current.declaredMethods.any {
                        it.name == methodName && it.parameterTypes.contentEquals(paramTypes)
                    }
                ) {
                    return true
                }
                current = current.superclass
            }
            return false
        }

        fun isAboveAndroidVersion(version: AndroidVersion) : Boolean {
            val releaseCode = VERSION.RELEASE_OR_CODENAME
            val releaseCodeInt = try {
                releaseCode.toInt()
            } catch (e: Exception) {
                -1
            }

            if (releaseCodeInt != -1) {
                return releaseCodeInt >= version.releaseCode
            }
            return false
        }
    }
}