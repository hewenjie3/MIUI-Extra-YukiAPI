package moe.chenxy.miuiextra.xposed

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Method

/**
 * 单次 hook 回调上下文。
 *
 * 与 YukiHookAPI 的 HookParam 语义保持一致：before 中修改 [args] 会写回调用参数，
 * 给 [result] 赋值会跳过原方法；after 中给 [result] 赋值会覆盖方法返回值。
 *
 * @author Art_Chen
 * @since 2026-11-04
 */
class HookParam internal constructor(
    val executable: Executable,
    var thisObject: Any?,
    val args: Array<Any?>,
) {

    /** 被 hook 方法的实例；静态方法调用会抛异常，调用前请确认 */
    val instance: Any
        get() = thisObject ?: error("静态方法没有实例")

    /**
     * 方法返回值。赋值即视为覆盖返回值（语义与 Xposed 一致）：
     * before 中赋值会跳过原方法，after 中赋值会替换原返回值。
     */
    var result: Any? = null
        internal set(value) {
            field = value
            resultSet = true
        }

    internal var resultSet: Boolean = false
        private set

    internal fun applyResult(value: Any?) {
        result = value
        resultSet = true
    }
}

/**
 * 注册一次 hook。统一使用 PROTECTIVE 异常模式，hook 内部异常不会影响宿主。
 */
internal fun hookExecutable(
    executable: Executable,
    before: (HookParam.() -> Unit)?,
    after: (HookParam.() -> Unit)?,
) {
    XposedRuntime.module().hook(executable)
        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
        .intercept { chain ->
            val args = chain.args.toTypedArray()
            val param = HookParam(executable, chain.thisObject, args)
            before?.invoke(param)
            if (param.resultSet) return@intercept param.result
            val ret = chain.proceed(args)
            // 构造器 hook 的实例在 proceed 之后才可用
            param.thisObject = runCatching { chain.thisObject }.getOrNull() ?: param.thisObject
            param.result = ret
            after?.invoke(param)
            if (param.resultSet) param.result else ret
        }
}

/**
 * 按名称 / 参数类型查找方法或构造器，替代 YukiHookAPI 的 `method {}` / `constructor {}` DSL。
 */
class MemberFinder internal constructor(
    private val owner: Class<*>,
    private val isConstructor: Boolean,
) {

    var name: String? = null
    var paramCount: Int = -1

    fun name(value: String) {
        name = value
    }

    private var paramTypes: Array<out Class<*>>? = null

    fun param(vararg types: Class<*>) {
        paramTypes = types
    }

    fun emptyParam() {
        paramTypes = emptyArray()
    }

    fun hook(init: HookCreator.() -> Unit) {
        val creator = HookCreator(resolve())
        creator.init()
        creator.install()
    }

    internal fun resolve(): Executable {
        if (isConstructor) {
            val candidate = owner.declaredConstructors.firstOrNull { matches(it.parameterTypes) }
                ?: throw NoSuchMethodException("${owner.name} 未找到匹配的构造器")
            candidate.isAccessible = true
            return candidate
        }
        val candidate = methods().firstOrNull { method ->
            (name == null || method.name == name) && matches(method.parameterTypes)
        } ?: throw NoSuchMethodException("${owner.name}#$name 未找到匹配的方法")
        candidate.isAccessible = true
        return candidate
    }

    private fun methods(): List<Method> {
        val result = LinkedHashSet<Method>()
        var current: Class<*>? = owner
        while (current != null) {
            result.addAll(current.declaredMethods)
            current = current.superclass
        }
        return result.toList()
    }

    private fun matches(types: Array<Class<*>>): Boolean {
        paramTypes?.let { return types.contentEquals(it) }
        return paramCount < 0 || types.size == paramCount
    }
}

/** `Class.method {}` */
fun Class<*>.method(init: MemberFinder.() -> Unit): MemberFinder =
    MemberFinder(this, isConstructor = false).apply(init)

/** `Class.constructor {}` */
fun Class<*>.constructor(init: MemberFinder.() -> Unit): MemberFinder =
    MemberFinder(this, isConstructor = true).apply(init)

/**
 * hook 回调注册器，对应 YukiHookAPI 的 `.hook { before {} / after {} }`。
 */
class HookCreator internal constructor(private val executable: Executable) {

    private var beforeBlock: (HookParam.() -> Unit)? = null
    private var afterBlock: (HookParam.() -> Unit)? = null

    fun before(block: HookParam.() -> Unit) {
        beforeBlock = block
    }

    fun after(block: HookParam.() -> Unit) {
        afterBlock = block
    }

    /** 直接返回指定值并跳过原方法 */
    fun replaceTo(value: Any?) {
        before { applyResult(value) }
    }

    /** boolean 方法强制返回 true */
    fun replaceToTrue() {
        replaceTo(true)
    }

    /** boolean 方法强制返回 false */
    fun replaceToFalse() {
        replaceTo(false)
    }

    /** 执行自定义逻辑并跳过原方法（void） */
    fun replaceUnit(block: HookParam.() -> Unit) {
        before {
            block()
            applyResult(null)
        }
    }

    internal fun install() {
        hookExecutable(executable, beforeBlock, afterBlock)
    }
}

/** 按类名加载目标进程中的类 */
fun String.toClass(): Class<*> = Class.forName(this, false, XposedRuntime.loader())

/** 使用指定 ClassLoader 加载类 */
fun String.toClass(classLoader: ClassLoader?): Class<*> =
    Class.forName(this, false, classLoader ?: XposedRuntime.loader())

/** 按类名加载目标进程中的类，失败返回 null */
fun String.toClassOrNull(): Class<*>? = runCatching { toClass() }.getOrNull()

/** 使用指定 ClassLoader 加载类，失败返回 null */
fun String.toClassOrNull(classLoader: ClassLoader?): Class<*>? =
    runCatching { Class.forName(this, false, classLoader ?: XposedRuntime.loader()) }.getOrNull()
