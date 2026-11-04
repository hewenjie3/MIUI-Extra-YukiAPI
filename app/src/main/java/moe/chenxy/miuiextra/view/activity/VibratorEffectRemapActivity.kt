package moe.chenxy.miuiextra.view.activity

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import moe.chenxy.miuiextra.view.activity.compose.VibratorEffectRemapScreen

/**
 * 预置震动效果重映射设置页。
 */
class VibratorEffectRemapActivity : AppCompatActivity() {

    @SuppressLint("WorldReadableFiles")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        try {
            getSharedPreferences("chen_vibrator_effect_settings", Context.MODE_PRIVATE)
        } catch (_: SecurityException) {
        }
        setContent {
            VibratorEffectRemapScreen(onBack = { finish() })
        }
    }
}
