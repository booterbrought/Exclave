/******************************************************************************
 *                                                                            *
 * Copyright (C) 2026 by Exclave contributors                                 *
 *                                                                            *
 * This program is free software: you can redistribute it and/or modify       *
 * it under the terms of the GNU General Public License as published by       *
 *  (at your option) any later version.                                       *
 *                                                                            *
 * This program is distributed in the hope that it will be useful,            *
 * but WITHOUT ANY WARRANTY; without even the implied warranty of             *
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the              *
 * GNU General Public License for more details.                               *
 *                                                                            *
 * You should have received a copy of the GNU General Public License          *
 * along with this program. If not, see <http://www.gnu.org/licenses/>.       *
 *                                                                            *
 ******************************************************************************/

package io.nekohasekai.sagernet.bg

import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService as BaseTileService
import androidx.core.content.getSystemService
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher

/**
 * Quick Settings tiles mirroring fork feature toggles: Auto-switch by network and
 * Pre-test whites on mobile. Tap toggles the setting; state is reflected in the tile.
 */
abstract class ToggleTileService : BaseTileService() {

    abstract val title: String
    abstract val checked: Boolean
    abstract fun setChecked(value: Boolean)

    private val iconIdle by lazy { Icon.createWithResource(this, R.drawable.ic_service_active) }

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        if (isLocked) {
            unlockAndRun {
                toggle()
            }
        } else {
            toggle()
        }
    }

    private fun toggle() {
        setChecked(!checked)
        updateTile()
    }

    private fun updateTile() {
        qsTile?.apply {
            label = title
            icon = iconIdle
            state = if (checked) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            updateTile()
        }
    }

}

class AutoSwitchTileService : ToggleTileService() {
    override val title: String get() = app.getString(R.string.tile_auto_switch)
    override val checked: Boolean get() = DataStore.autoSwitchNetwork
    override fun setChecked(value: Boolean) {
        DataStore.autoSwitchNetwork = value
    }
}

class PretestTileService : ToggleTileService() {
    override val title: String get() = app.getString(R.string.tile_pretest_whites)
    override val checked: Boolean get() = DataStore.autoPretestWhites
    override fun setChecked(value: Boolean) {
        DataStore.autoPretestWhites = value
        // keep the WorkManager periodic job in sync (same as the drawer switch)
        runOnDefaultDispatcher {
            runCatching { WhitePretestUpdater.reconfigure() }
        }
    }
}
