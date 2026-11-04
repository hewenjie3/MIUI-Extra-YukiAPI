package moe.chenxy.miuiextra.xposed.type

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup

/** 常用 Java / Android 类型常量，替代 YukiHookAPI 的 type 包。 */
val StringClass: Class<*> = String::class.java
val IntType: Class<*> = Integer.TYPE
val LongType: Class<*> = java.lang.Long.TYPE
val FloatType: Class<*> = java.lang.Float.TYPE
val BooleanType: Class<*> = java.lang.Boolean.TYPE

val ContextClass: Class<*> = Context::class.java
val IntentClass: Class<*> = Intent::class.java
val BundleClass: Class<*> = Bundle::class.java
val IBinderClass: Class<*> = IBinder::class.java
val LooperClass: Class<*> = Looper::class.java
val MessageClass: Class<*> = Message::class.java
val MotionEventClass: Class<*> = MotionEvent::class.java
val ViewClass: Class<*> = View::class.java
val ViewGroupClass: Class<*> = ViewGroup::class.java
val LayoutInflaterClass: Class<*> = LayoutInflater::class.java
val AttributeSetClass: Class<*> = AttributeSet::class.java
