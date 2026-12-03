package moe.chenxy.miuiextra.ui

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import moe.chenxy.miuiextra.ui.compose.AnyDoorSettingsScreen

/**
 * 任意门设置页。
 *
 * 承载总开关、默认行为、最小尺寸与目标应用管理；
 * 目标应用增删会经 su 调用 Vector CLI 落地作用域。
 *
 * @author Art_Chen
 * @since 2026-12-03
 */
class AnyDoorSettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            AnyDoorSettingsScreen(onBack = { finish() })
        }
    }
}