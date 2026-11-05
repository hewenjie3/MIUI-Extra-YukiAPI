package moe.chenxy.miuiextra.xposed

import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * 面向注入进程的最小反射工具。
 *
 * 仅封装 Android / framework 隐藏 API 的查找与调用，不模拟任何旧版 Xposed 语义，
 * Hook 注册统一由 [intercept] 走 libxposed 原生拦截链。
 *
 * @author Art_Chen
 * @since 2026-11-05
 */
object Reflect {

    fun loadClass(name: String, loader: ClassLoader? = null): Class<*> =
        Class.forName(name, false, loader ?: XposedRuntime.loader())

    fun loadClassOrNull(name: String, loader: ClassLoader? = null): Class<*>? =
        runCatching { loadClass(name, loader) }.getOrNull()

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

    /**
     * 按方法名与参数个数（或显式参数类型）查找方法，沿继承链向上匹配。
     *
     * @param parameterTypes 非 null 时按显式签名精确匹配，忽略 [paramCount]
     */
    fun findMethod(
        clazz: Class<*>,
        name: String,
        paramCount: Int = -1,
        parameterTypes: Array<out Class<*>>? = null,
    ): Method {
        var current: Class<*>? = clazz
        while (current != null) {
            current.declaredMethods.firstOrNull { method ->
                method.name == name && when {
                    parameterTypes != null -> method.parameterTypes.contentEquals(parameterTypes)
                    else -> paramCount < 0 || method.parameterCount == paramCount
                }
            }?.let {
                it.isAccessible = true
                return it
            }
            current = current.superclass
        }
        throw NoSuchMethodException("${clazz.name}#$name")
    }

    /** 指定类自身声明的全部同名方法（不含继承链），用于批量 Hook 重载。 */
    fun declaredMethods(clazz: Class<*>, name: String): List<Method> =
        clazz.declaredMethods.filter { it.name == name }

    fun findConstructor(clazz: Class<*>, vararg parameterTypes: Class<*>): Constructor<*> =
        clazz.getDeclaredConstructor(*parameterTypes).apply { isAccessible = true }

    fun findConstructor(clazz: Class<*>, paramCount: Int): Constructor<*> {
        val constructor = clazz.declaredConstructors.firstOrNull { it.parameterCount == paramCount }
            ?: throw NoSuchMethodException("${clazz.name} 未找到 $paramCount 个参数的构造器")
        constructor.isAccessible = true
        return constructor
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
        findMethodByArgs(requireTarget(obj, name).javaClass, name, args).invoke(obj, *args)

    /** 按显式参数类型调用方法，适用于重载无法靠运行时实参区分的场景。 */
    fun callMethodExact(
        obj: Any?,
        name: String,
        paramTypes: Array<out Class<*>?>,
        vararg args: Any?,
    ): Any? {
        val types = paramTypes.map { it ?: Any::class.java }.toTypedArray()
        return findMethodExact(requireTarget(obj, name).javaClass, name, *types).invoke(obj, *args)
    }

    fun callStaticMethod(clazz: Class<*>, name: String, vararg args: Any?): Any? =
        findMethodByArgs(clazz, name, args).invoke(null, *args)

    /** 按显式参数类型调用静态方法。 */
    fun callStaticMethodExact(
        clazz: Class<*>,
        name: String,
        paramTypes: Array<out Class<*>?>,
        vararg args: Any?,
    ): Any? {
        val types = paramTypes.map { it ?: Any::class.java }.toTypedArray()
        return findMethodExact(clazz, name, *types).invoke(null, *args)
    }

    private fun requireTarget(obj: Any?, name: String): Any =
        obj ?: throw IllegalArgumentException("调用 $name 时目标对象为 null")

    private fun findMethodByArgs(clazz: Class<*>, name: String, args: Array<out Any?>): Method {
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
        java.lang.Integer.TYPE -> Integer::class.java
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
