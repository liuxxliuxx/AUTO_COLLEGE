package com.upcpocket.app.smart

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.upcpocket.app.core.AppGraph
import com.upcpocket.app.data.prefs.UiPrefs
import com.upcpocket.app.ui.theme.UpcPocketTheme

/**
 * Explicit notification destination. Only the system can exercise the PendingIntent issued by this
 * app.
 */
class SmartCampusActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val prefs by
                AppGraph.uiPrefsStore.flow.collectAsStateWithLifecycle(initialValue = UiPrefs())
            UpcPocketTheme(prefs.darkMode, prefs.themePreset, prefs.customThemeSeedArgb) {
                SmartCampusScreen(onBack = ::finish)
            }
        }
    }

    companion object {
        fun open(context: Context): PendingIntent =
            PendingIntent.getActivity(
                context,
                8718,
                Intent(context, SmartCampusActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
    }
}
