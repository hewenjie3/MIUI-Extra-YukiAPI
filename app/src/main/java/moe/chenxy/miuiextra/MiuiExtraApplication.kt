package moe.chenxy.miuiextra

import android.app.Application
import moe.chenxy.miuiextra.data.prefs.DefaultSettings
import moe.chenxy.miuiextra.data.prefs.RemotePrefsSync

/**
 * 模块 App 入口，负责初始化 libxposed 远程配置同步。
 *
 * @author Art_Chen
 * @since 2026-11-04
 */
class MiuiExtraApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        DefaultSettings.seedIfNeeded(this)
        RemotePrefsSync.init(this)
    }
}
