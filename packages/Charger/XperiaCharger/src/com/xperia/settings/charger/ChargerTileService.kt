/*
 * Copyright (C) 2025 XperiaLabs Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.xperia.settings.charger

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class ChargerTileService : TileService() {

    private val chargerUtils: ChargerUtils by lazy { ChargerUtils(applicationContext) }

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
    }

    override fun onClick() {
        super.onClick()
        // H.S. Power Control works independently of Battery Care's main switch.
        chargerUtils.isHSPCEnabled = !chargerUtils.isHSPCEnabled
        updateTileState()
    }

    private fun updateTileState() {
        val active = chargerUtils.isHSPCEnabled
        qsTile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        qsTile.subtitle = getString(R.string.charger_hs_tile)
        qsTile.updateTile()
    }
}
