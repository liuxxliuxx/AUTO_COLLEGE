package com.upcpocket.app.plugin.ui

import androidx.compose.runtime.staticCompositionLocalOf

/** Host gate for an explicit campus-network action. Local content can be shown independently. */
interface CampusAccess {
    suspend fun ready(): Boolean
    fun request(action: () -> Unit)
    fun finish()
}

val LocalCampusAccess = staticCompositionLocalOf<CampusAccess> {
    object : CampusAccess {
        override suspend fun ready() = true
        override fun request(action: () -> Unit) = action()
        override fun finish() = Unit
    }
}
