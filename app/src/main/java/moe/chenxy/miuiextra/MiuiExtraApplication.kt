package moe.chenxy.miuiextra

import android.app.Application
import moe.chenxy.miuiextra.anydoor.AnyDoorBridgeToken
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
        // 首次启动生成安装级桥接 token，供注入侧经远程 prefs 读取
        AnyDoorBridgeToken.ensure(this)
        RemotePrefsSync.init(this)
    }
}