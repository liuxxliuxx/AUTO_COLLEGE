package com.upcpocket.app.smart

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.upcpocket.app.widget.WidgetLaunchTarget
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class CampusSyncNoticeTest {
    @Test
    fun oneDailyNoticeLinksToOutstandingActionsAndDismissalSurvivesRetries() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val manager = app.getSystemService(NotificationManager::class.java)
        val endOfDay = Instant.parse("2026-11-26T15:59:58Z")
        fun update(source: String, action: SyncAttention?, now: Instant = endOfDay) =
            CampusSyncNotice.update(app, source, "test-owner", action, now)
        fun active() = manager.activeNotifications.filter { it.id == CampusSyncNotice.ID }.map { it.notification }
        fun target(notice: Notification) = WidgetLaunchTarget.fromIntent(shadowOf(notice.contentIntent).savedIntent)

        update(CampusSync.TIMETABLE, SyncAttention.LOGIN)
        assertEquals(WidgetLaunchTarget.TIMETABLE, target(active().single()))
        update(CampusSync.CARD, SyncAttention.NETWORK)
        assertEquals(setOf(WidgetLaunchTarget.TIMETABLE, WidgetLaunchTarget.CARD_BALANCE),
            active().single().actions.map { WidgetLaunchTarget.fromIntent(shadowOf(it.actionIntent).savedIntent) }.toSet())
        update(CampusSync.TIMETABLE, null)
        assertEquals(WidgetLaunchTarget.CARD_BALANCE, target(active().single()))
        manager.cancel(CampusSyncNotice.ID)
        update(CampusSync.CARD, SyncAttention.NETWORK)
        assertTrue(active().isEmpty())
        val nextDay = endOfDay.plusSeconds(3)
        update(CampusSync.CARD, SyncAttention.NETWORK, nextDay)
        assertEquals(1, active().size)
        update(CampusSync.CARD, null, nextDay)
        assertTrue(active().isEmpty())
        CampusSyncNotice.clear(app)
        CampusSyncNotice.update(app, CampusSync.TIMETABLE, "new-owner", SyncAttention.ACCOUNT, nextDay)
        assertEquals(WidgetLaunchTarget.TIMETABLE, target(active().single()))
        CampusSyncNotice.clear(app)
        assertTrue(active().isEmpty())
    }
}
