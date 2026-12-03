package moe.chenxy.miuiextra.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import moe.chenxy.miuiextra.R
import moe.chenxy.miuiextra.data.prefs.AnyDoorSettings
import moe.chenxy.miuiextra.ui.AnyDoorOverlayActivity
import moe.chenxy.miuiextra.ui.SettingsActivity

/**
 * 任意门快捷磁贴：用户点击时按总开关决定「拉起浮层」或「提示并跳转设置」。
 *
 * API 34+ 后台启动受限，必须使用 [startActivityAndCollapse] 的 PendingIntent 重载。
 *
 * @author Art_Chen
 * @since 2026-12-02
 */
class AnyDoorTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (!AnyDoorSettings.enabled(this)) {
            Toast.makeText(this, R.string.anydoor_tile_disabled_hint, Toast.LENGTH_SHORT).show()
            launch(SettingsActivity::class.java)
            return
        }
        launch(AnyDoorOverlayActivity::class.java)
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        tile.label = getString(R.string.anydoor_tile_label)
        tile.state = Tile.STATE_INACTIVE
        runCatching { tile.icon = Icon.createWithResource(this, R.drawable.ic_anydoor_tile) }
        runCatching { tile.updateTile() }
    }

    /** API 34+ 必须走 PendingIntent 重载，否则被后台启动限制拦截 */
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun launch(activity: Class<*>) {
        val intent = Intent(this, activity)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}