package moe.chenxy.miuiextra.xposed

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Member
import java.lang.reflect.Method

/**
 * Xposed API 82 中 XposedHelpers 的最小兼容实现。
 *
 * 仅在模块内部使用，覆盖项目实际用到的字段 / 方法反射场景。
 *
 * @author Art_Chen
 * @since 2026-11-04
 */
object XposedHelpers {

    fun findClass(name: String, classLoader: ClassLoader? = null): Class<*> =
        Class.forName(name, false, classLoader ?: XposedRuntime.loader())

    fun findField(clazz: Class<*>, name: String): Field {
        var current: Class<*>? = clazz
        while (current != null) {
            runCatching { return current.getDeclaredField(name).apply { isAccessible = true } }
            current = current.superclass
        }
        throw NoSuchFieldException("${clazz.name}#$name")
    }

    fun findMethodExact(clazz: Class<*>, name: String, vararg parameterTypes: Class<*>): Method {
        var current: Class<*>? = clazz
        while (current != null) {
            runCatching {
                return current.getDeclaredMethod(name, *parameterTypes).apply { isAccessible = true }
            }
            current = current.superclass
        }
        throw NoSuchMethodException("${clazz.name}#$name")
    }

    fun getObjectField(obj: Any?, name: String): Any? =
        findField(requireTarget(obj, name).javaClass, name).get(obj)

    fun getBooleanField(obj: Any?, name: String): Boolean =
        findField(requireTarget(obj, name).javaClass, name).getBoolean(obj)

    fun getIntField(obj: Any?, name: String): Int =
        findField(requireTarget(obj, name).javaClass, name).getInt(obj)

    fun getLongField(obj: Any?, name: String): Long =
        findField(requireTarget(obj, name).javaClass, name).getLong(obj)

    fun getFloatField(obj: Any?, name: String): Float =
        findField(requireTarget(obj, name).javaClass, name).getFloat(obj)

    fun getStaticIntField(clazz: Class<*>, name: String): Int = findField(clazz, name).getInt(null)

    fun getStaticObjectField(clazz: Class<*>, name: String): Any? = findField(clazz, name).get(null)

    fun setObjectField(obj: Any?, name: String, value: Any?) {
        findField(requireTarget(obj, name).javaClass, name).set(obj, value)
    }

    fun setBooleanField(obj: Any?, name: String, value: Boolean) {
        findField(requireTarget(obj, name).javaClass, name).setBoolean(obj, value)
    }

    fun setIntField(obj: Any?, name: String, value: Int) {
        findField(requireTarget(obj, name).javaClass, name).setInt(obj, value)
    }

    fun setFloatField(obj: Any?, name: String, value: Float) {
        findField(requireTarget(obj, name).javaClass, name).setFloat(obj, value)
    }

    fun callMethod(obj: Any?, name: String, vararg args: Any?): Any? =
        findMethod(requireTarget(obj, name).javaClass, name, args).invoke(obj, *args)

    /**
     * 按显式参数类型调用方法（兼容 Xposed `callMethod(Object, String, Class[], Object...)`）。
     * 适用于存在同名重载、无法仅靠运行时参数推断签名的场景。
     */
    fun callMethod(
        obj: Any?,
        name: String,
        paramTypes: Array<Class<*>?>,
        vararg args: Any?,
    ): Any? {
        val target = requireTarget(obj, name)
        val types = paramTypes.map { it ?: Any::class.java }.toTypedArray()
        return findMethodExact(target.javaClass, name, *types).invoke(target, *args)
    }

    fun callStaticMethod(clazz: Class<*>, name: String, vararg args: Any?): Any? =
        findMethod(clazz, name, args).invoke(null, *args)

    /** 按显式参数类型调用静态方法（兼容 Xposed `callStaticMethod(Class, String, Class[], Object...)`）。 */
    fun callStaticMethod(
        clazz: Class<*>,
        name: String,
        paramTypes: Array<Class<*>?>,
        vararg args: Any?,
    ): Any? {
        val types = paramTypes.map { it ?: Any::class.java }.toTypedArray()
        return findMethodExact(clazz, name, *types).invoke(null, *args)
    }

    private fun requireTarget(obj: Any?, name: String): Any =
        obj ?: throw IllegalArgumentException("调用 $name 时目标对象为 null")

    private fun findMethod(clazz: Class<*>, name: String, args: Array<out Any?>): Method {
        var current: Class<*>? = clazz
        while (current != null) {
            current.declaredMethods.firstOrNull { method ->
                method.name == name && parametersMatch(method.parameterTypes, args)
            }?.let {
                it.isAccessible = true
                return it
            }
            current = current.superclass
        }
        throw NoSuchMethodException("${clazz.name}#$name(${args.size} args)")
    }

    private fun parametersMatch(types: Array<Class<*>>, args: Array<out Any?>): Boolean {
        if (types.size != args.size) return false
        return types.indices.all { index ->
            val arg = args[index]
            arg == null || boxed(types[index]).isInstance(arg)
        }
    }

    private fun boxed(type: Class<*>): Class<*> = when (type) {
        Integer.TYPE -> Integer::class.java
        java.lang.Long.TYPE -> java.lang.Long::class.java
        java.lang.Float.TYPE -> java.lang.Float::class.java
        java.lang.Double.TYPE -> java.lang.Double::class.java
        java.lang.Boolean.TYPE -> java.lang.Boolean::class.java
        java.lang.Character.TYPE -> java.lang.Character::class.java
        java.lang.Byte.TYPE -> java.lang.Byte::class.java
        java.lang.Short.TYPE -> java.lang.Short::class.java
        else -> type
    }
}

/** Xposed API 82 回调参数的最小兼容实现 */
class MethodHookParam internal constructor(
    val method: Member,
    var thisObject: Any?,
    val args: Array<Any?>,
) {

    /**
     * 方法返回值。赋值即视为覆盖返回值（语义与 Xposed 一致）：
     * before 中赋值会跳过原方法，after 中赋值会替换原返回值。
     */
    var result: Any? = null
        set(value) {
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

open class XC_MethodHook {

    open fun beforeHookedMethod(param: MethodHookParam) = Unit

    open fun afterHookedMethod(param: MethodHookParam) = Unit
}

open class XC_MethodReplacement : XC_MethodHook() {

    override fun beforeHookedMethod(param: MethodHookParam) {
        param.applyResult(replaceHookedMethod(param))
    }

    protected open fun replaceHookedMethod(param: MethodHookParam): Any? = null

    companion object {
        @JvmStatic
        fun returnConstant(value: Any?): XC_MethodHook = object : XC_MethodReplacement() {
            override fun replaceHookedMethod(param: MethodHookParam): Any? = value
        }
    }
}

/**
 * Xposed API 82 中 XposedBridge 的最小兼容实现。
 */
object XposedBridge {

    fun hookMethod(member: Member, callback: XC_MethodHook) {
        val executable = member as? Executable ?: return
        hookWithCallback(executable, callback)
    }

    fun hookAllMethods(clazz: Class<*>, methodName: String, callback: XC_MethodHook) {
        clazz.declaredMethods.filter { it.name == methodName }
            .forEach { hookWithCallback(it, callback) }
    }

    fun hookAllConstructors(clazz: Class<*>, callback: XC_MethodHook) {
        clazz.declaredConstructors.forEach { hookWithCallback(it, callback) }
    }

    fun log(message: String) {
        XposedRuntime.log(message)
    }

    private fun hookWithCallback(executable: Executable, callback: XC_MethodHook) {
        executable.isAccessible = true
        XposedRuntime.module().hook(executable)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val args = chain.args.toTypedArray()
                val param = MethodHookParam(executable, chain.thisObject, args)
                callback.beforeHookedMethod(param)
                if (param.resultSet) return@intercept param.result
                val ret = chain.proceed(args)
                // 构造器 hook 的实例在 proceed 之后才可用
                param.thisObject =
                    runCatching { chain.thisObject }.getOrNull() ?: param.thisObject
                param.result = ret
                callback.afterHookedMethod(param)
                if (param.resultSet) param.result else ret
            }
    }
}

/**
 * Xposed API 82 中 XSharedPreferences 的兼容实现。
 *
 * hook 进程内通过 libxposed 远程配置读取模块 App 同步过来的值。
 */
class XSharedPreferences(
    @Suppress("UNUSED_PARAMETER") packageName: String,
    private val prefName: String,
) {

    private var cached: android.content.SharedPreferences? = null

    fun reload() {
        cached = null
    }

    private fun prefs(): android.content.SharedPreferences? =
        cached ?: XposedRuntime.remotePreferences(prefName)?.also { cached = it }

    fun getBoolean(key: String, defValue: Boolean): Boolean =
        prefs()?.getBoolean(key, defValue) ?: defValue

    fun getInt(key: String, defValue: Int): Int = prefs()?.getInt(key, defValue) ?: defValue

    fun getLong(key: String, defValue: Long): Long = prefs()?.getLong(key, defValue) ?: defValue

    fun getFloat(key: String, defValue: Float): Float =
        prefs()?.getFloat(key, defValue) ?: defValue

    fun getString(key: String, defValue: String?): String? =
        prefs()?.getString(key, defValue) ?: defValue

    fun getStringSet(key: String, defValue: Set<String>?): Set<String>? =
        prefs()?.getStringSet(key, defValue) ?: defValue

    fun contains(key: String): Boolean = prefs()?.contains(key) ?: false

    /** 远程配置由框架实时同步，每次读取均为最新值 */
    fun hasFileChanged(): Boolean = true
}
