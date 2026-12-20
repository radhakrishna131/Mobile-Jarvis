package inc.`fun`.joyride

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.service.quicksettings.TileServiceCompat
import inc.`fun`.joyride.skydive.SkydiveForeground
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch

class StartTile : TileService() {
    private val scope = MainScope()

    override fun onStartListening() {
        scope.launch {
            SkydiveForeground.session.collect { session ->
                showSession(session != null)
            }
        }
    }

    private fun showSession(active: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = getString(if (active) R.string.tile_active else R.string.tile_inactive)
        tile.updateTile()
    }

    override fun onStopListening() {
        scope.coroutineContext.cancelChildren()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        val session = SkydiveForeground.active
        when {
            session != null -> session.end()
            // A timeout can end sharing just before the user's stop tap arrives.
            qsTile?.state == Tile.STATE_ACTIVE -> showSession(false)
            isLocked -> unlockAndRun { launch() }
            else -> launch()
        }
    }

    private fun launch() {
        TileServiceCompat.startActivityAndCollapse(this, StartWidget.startAction(this))
    }
}
