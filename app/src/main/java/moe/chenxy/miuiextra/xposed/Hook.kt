package moe.chenxy.miuiextra.xposed

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable

/**
 * 使用 libxposed 原生拦截链接管一次方法 / 构造器调用。
 *
 * 回调内直接拿到 [XposedInterface.Chain]：调用 `chain.proceed()` 继续原方法，
 * 返回非 `proceed` 结果即覆盖返回值，不暴露任何旧版 `before/after/result` 语义。
 *
 * 统一使用 [XposedInterface.ExceptionMode.PROTECTIVE]，Hook 内异常不会影响宿主。
 *
 * @author Art_Chen
 * @since 2026-11-05
 */
internal fun Executable.intercept(
    block: (XposedInterface.Chain) -> Any?,
): XposedInterface.HookHandle =
    XposedRuntime.module().hook(this)
        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
        .intercept { chain -> block(chain) }
