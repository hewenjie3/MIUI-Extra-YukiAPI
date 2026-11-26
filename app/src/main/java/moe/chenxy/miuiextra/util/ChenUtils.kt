package moe.chenxy.miuiextra.util

import android.content.Context
import android.os.Build.VERSION
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Log
import java.util.concurrent.TimeUnit

/**
 * 通用工具集合：预置震动、root shell 执行、隐藏方法签名探测与系统版本判断。
 *
 * @author Art_Chen
 * @since 2024-06-22
 */
class ChenUtils {
    companion object {
        private const val TAG = "Art_Chen"

        /** Android 版本代号与对应 SDK_INT，供各 Hooker 做 OS4 专属分支。 */
        enum class AndroidVersion(val sdkInt: Int) {
            C(37),
            B(36),
            V(35),
            U(34),
            T(33),
            S(32),
        }

        fun performVibrateAnyIndex(context: Context, id: Int) {
            val vibrator = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vibrator.defaultVibrator.vibrate(VibrationEffect.createPredefined(id))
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
            var process: Process? = null
            var outputReader: Thread? = null
            val output = StringBuilder(64)
            return try {
                val p = ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true)
                    .start()
                process = p
                // 必须持续读空输出：su 的输出占满管道会让子进程阻塞，导致超时被误判为失败
                outputReader = Thread({
                    runCatching {
                        p.inputStream.bufferedReader().forEachLine { line ->
                            if (output.length < 2048) output.append(line).append('\n')
                        }
                    }
                }, "miuiextra-execShell").apply {
                    isDaemon = true
                    start()
                }
                if (!p.waitFor(5, TimeUnit.SECONDS)) {
                    Log.e(TAG, "execShell timeout, cmd=$command")
                    return false
                }
                val exitCode = p.exitValue()
                if (exitCode != 0) {
                    Log.e(TAG, "execShell failed, exit=$exitCode, cmd=$command, output=${output.toString().trim()}")
                }
                exitCode == 0
            } catch (t: Throwable) {
                Log.e(TAG, "execShell error, cmd=$command", t)
                false
            } finally {
                // 成功路径同样需要回收子进程与其管道，避免 fd 泄漏
                process?.destroy()
                runCatching { outputReader?.join(200) }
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
            // RELEASE_OR_CODENAME 仅 API 34+ 存在，低版本访问会抛 NoSuchFieldError；统一使用 SDK_INT
            return VERSION.SDK_INT >= version.sdkInt
        }
    }
}