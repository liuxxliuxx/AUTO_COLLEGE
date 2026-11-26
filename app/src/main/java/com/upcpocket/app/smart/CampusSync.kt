package com.upcpocket.app.smart

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.upcpocket.app.account.api.SchoolAccountReference
import com.upcpocket.app.campus.CampusNetwork
import com.upcpocket.app.core.AppGraph
import com.upcpocket.app.timetable.TIMETABLE_ZONE
import com.upcpocket.app.timetable.TimetableConnection
import com.upcpocket.app.timetable.TimetableSyncException
import com.upcpocket.app.timetable.occurrences
import com.upcpocket.app.todo.SmartTodoItem
import com.upcpocket.app.todo.TodoCategory
import com.upcpocket.app.todo.TodoService
import com.upcpocket.app.todo.TodoSource
import com.upcpocket.app.todo.data.TodoDatabase
import com.upcpocket.app.widget.WidgetIntents
import com.upcpocket.app.widget.WidgetLaunchTarget
import com.upcpocket.app.widget.WidgetUpdates
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class CampusSyncStatus(val lastSuccess: Long?, val message: String)

object CampusSync {
    const val CARD = "card"
    const val TIMETABLE = "timetable"
    internal const val INPUT = "campus_sync_source"
    private const val PREFS = "campus_periodic_sync"
    private const val CHANNEL = "card_low_balance"
    private const val ALERT = 61310
    private val commitLock = Mutex()
    private val executionLocks = mapOf(CARD to Mutex(), TIMETABLE to Mutex())
    private val times = DateTimeFormatter.ofPattern("HH:mm").withZone(TIMETABLE_ZONE)

    fun schedule(context: Context) {
        val work = WorkManager.getInstance(context.applicationContext)
        val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        for ((name, hours) in listOf(CARD to 12L, TIMETABLE to 24L)) {
            val request = PeriodicWorkRequestBuilder<CampusSyncWorker>(hours, TimeUnit.HOURS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .setConstraints(network).setInputData(workDataOf(INPUT to name)).build()
            work.enqueueUniquePeriodicWork("campus-sync-$name", ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }

    fun status(context: Context, source: String): CampusSyncStatus {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val owner = AppGraph.account.accountReference.value?.accountId?.value
        if (owner == null || prefs.getString("$source-owner", null) != owner) {
            return CampusSyncStatus(null, "尚未同步")
        }
        val at = prefs.getLong("$source-at", 0).takeIf { it > 0 }
        return CampusSyncStatus(at, prefs.getString("$source-state", null) ?: "尚未同步")
    }

    /** A foreground return to campus can recover a periodic job that ran off campus. */
    fun catchUp(context: Context) {
        val work = WorkManager.getInstance(context.applicationContext)
        for (source in executionLocks.keys) {
            if (!due(context, source)) continue
            val request = OneTimeWorkRequestBuilder<CampusSyncWorker>()
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .setInputData(workDataOf(INPUT to source))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            work.enqueueUniqueWork("campus-catch-up-$source", ExistingWorkPolicy.KEEP, request)
        }
    }

    private fun due(context: Context, source: String): Boolean {
        val at = status(context, source).lastSuccess ?: return true
        val now = System.currentTimeMillis()
        if (at > now) return true
        val last = Instant.ofEpochMilli(at).atZone(TIMETABLE_ZONE)
        val today = Instant.ofEpochMilli(now).atZone(TIMETABLE_ZONE)
        return last.toLocalDate() != today.toLocalDate() || source == CARD && last.hour / 12 != today.hour / 12
    }

    suspend fun clearSchoolData(context: Context) {
        commitLock.withLock {
            CampusSyncNotice.clear(context)
            context.getSystemService(NotificationManager::class.java)?.cancel(ALERT)
            val store = AppGraph.todoStoreOrNull
            // Missing plugins can still have personal records on disk. The cleanup never creates a notification.
            if (store != null) store.clearSchoolImports() else if (context.getDatabasePath(TodoDatabase.DB_NAME).exists()) {
                TodoService(context, { error("No launch during account cleanup") }).clearSchoolImports()
            }
            check(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit())
        }
    }

    internal suspend fun run(context: Context, source: String): Boolean = executionLocks.getValue(source).withLock {
        val ref = AppGraph.account.accountReference.value ?: return@withLock true
        if (!due(context, source)) return@withLock true
        if (source == TIMETABLE && AppGraph.timetableServiceOrNull == null ||
            source == CARD && AppGraph.cardServiceOrNull == null) {
            record(context, source, ref, "功能未启用")
            return@withLock true
        }
        if (source == CARD && AppGraph.cardServiceOrNull?.canRefreshNow() != true) {
            record(context, source, ref, "当前账号无法查询余额")
            return@withLock true
        }
        try {
            if (!CampusNetwork.ready(context)) {
                record(context, source, ref, "等待连接校园网络", SyncAttention.NETWORK)
                return@withLock false
            }
            when (source) {
                CARD -> syncBalance(context, ref)
                TIMETABLE -> syncTimetable(context, ref)
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: TimetableSyncException) {
            val message = when (failure.connection) {
                TimetableConnection.NETWORK_UNAVAILABLE -> "网络暂不可用，稍后重试"
                TimetableConnection.INTERACTION_REQUIRED, TimetableConnection.SESSION_EXPIRED -> "需要打开课表并完成学校登录"
                TimetableConnection.AUTH_FAILED -> "课表认证失败，请核对学校账号"
                else -> "未能同步，已保留原课表"
            }
            val action = when (failure.connection) {
                TimetableConnection.INTERACTION_REQUIRED, TimetableConnection.SESSION_EXPIRED -> SyncAttention.LOGIN
                TimetableConnection.AUTH_FAILED -> SyncAttention.ACCOUNT
                else -> null
            }
            record(context, TIMETABLE, ref, message, action)
            failure.connection != TimetableConnection.NETWORK_UNAVAILABLE
        } catch (_: java.io.IOException) {
            record(context, source, ref, "网络暂不可用，稍后重试")
            false
        } catch (_: Exception) {
            record(context, source, ref, "同步失败，可打开对应功能重试")
            true
        }
    }

    private suspend fun syncTimetable(context: Context, ref: SchoolAccountReference) {
        val service = AppGraph.timetableServiceOrNull ?: return
        val week = service.syncCurrentWeek() ?: run {
            record(context, TIMETABLE, ref, "未取得本周课表")
            return
        }
        if (!current(ref)) return
        val tasks = week.occurrences().map { course ->
            val start = course.startAt
            val end = course.endAt
            val whenText = if (start != null && end != null) {
                times.format(Instant.ofEpochMilli(start)) + "–" + times.format(Instant.ofEpochMilli(end))
            } else course.periodLabel + "（时间待确认）"
            val title = listOf(course.courseName, course.location ?: "教室待定", "${course.date} $whenText")
                .joinToString(" · ")
            SmartTodoItem(course.id, TodoCategory.CLASS, title, course.startAt)
        }
        commitLock.withLock {
            if (!current(ref)) return
            val scope = listOf(week.term.year, week.term.term, week.week).joinToString("/")
            AppGraph.todoStoreOrNull?.let { check(it.importItems(ref.accountId.value, TodoSource.TIMETABLE, scope, tasks, true) { current(ref) }) }
            save(context, TIMETABLE, ref, "已同步", week.fetchedAtEpochMillis)
        }
        service.restoreTodayFromCache()
        WidgetUpdates.requestTimetable(context)
    }

    private suspend fun syncBalance(context: Context, ref: SchoolAccountReference) {
        val service = AppGraph.cardServiceOrNull ?: return
        val token = service.bindingToken() ?: run {
            record(context, CARD, ref, "当前账号无法查询余额")
            return
        }
        val snapshot = service.refreshCurrent()
        commitLock.withLock {
            if (!current(ref) || !service.isBindingTokenCurrent(token) || snapshot.accountId != ref.accountId.value ||
                snapshot.credentialGeneration != ref.credentialGeneration.value) return
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val manager = context.getSystemService(NotificationManager::class.java) ?: run {
                save(context, CARD, ref, "已同步，无法发送通知", snapshot.fetchedAt)
                return
            }
            val low = snapshot.belowLowBalanceThreshold
            val alreadySent = prefs.getString("low-owner", null) == ref.accountId.value
            var note = "已同步"
            if (!low) {
                manager.cancel(ALERT)
                check(prefs.edit().remove("low-owner").commit())
            } else if (!alreadySent) {
                manager.createNotificationChannel(NotificationChannel(CHANNEL, "校园卡低余额", NotificationManager.IMPORTANCE_DEFAULT))
                if (NotificationManagerCompat.from(context).areNotificationsEnabled() &&
                    manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE) {
                    val notification = NotificationCompat.Builder(context, CHANNEL)
                        .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("校园卡余额低于 30 元")
                        .setContentText("点此查看校园卡余额").setAutoCancel(true)
                        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                        .setContentIntent(WidgetIntents.openApp(context, WidgetLaunchTarget.CARD_BALANCE, 0)).build()
                    manager.notify(ALERT, notification)
                    check(prefs.edit().putString("low-owner", ref.accountId.value).commit())
                } else note = "已同步，低余额通知未开启"
            }
            save(context, CARD, ref, note, snapshot.fetchedAt)
        }
    }

    private fun current(ref: SchoolAccountReference) = AppGraph.account.accountReference.value == ref &&
        AppGraph.account.state.value.isCredentialSaved

    private suspend fun record(context: Context, source: String, ref: SchoolAccountReference, message: String,
        attention: SyncAttention? = null) {
        commitLock.withLock { save(context, source, ref, message, null, attention) }
    }

    private fun save(context: Context, source: String, ref: SchoolAccountReference, message: String, time: Long?,
        attention: SyncAttention? = null) {
        if (!current(ref)) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val edit = prefs.edit().putString("$source-owner", ref.accountId.value).putString("$source-state", message)
        if (time != null) edit.putLong("$source-at", time)
        check(edit.commit())
        CampusSyncNotice.update(context, source, ref.accountId.value, attention)
    }
}

internal enum class SyncAttention { NETWORK, LOGIN, ACCOUNT }

/** Combines both sources in one notice. A dismissed alert stays dismissed for that Shanghai date. */
internal object CampusSyncNotice {
    private const val CHANNEL = "campus_sync_action"
    private const val PREFS = "campus_sync_action"
    internal const val ID = 61311

    fun clear(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(ID)
        check(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit())
    }

    fun update(context: Context, source: String, owner: String, action: SyncAttention?, now: Instant = Instant.now()) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (prefs.getString("owner", null) != owner) clear(context)
        val before = prefs.getString(source, null)
        if (before != action?.name || prefs.getString("owner", null) != owner) {
            check(prefs.edit().putString("owner", owner).putString(source, action?.name).commit())
        }
        val timetable = prefs.getString(CampusSync.TIMETABLE, null)
        val hasCard = prefs.contains(CampusSync.CARD)
        if (timetable == null && !hasCard) {
            manager.cancel(ID)
            return
        }
        val day = now.atZone(TIMETABLE_ZONE).toLocalDate().toEpochDay()
        val shownToday = prefs.getLong("last-day", Long.MIN_VALUE) == day
        val visible = manager.activeNotifications.any { it.id == ID }
        if (!visible && (shownToday || action == null)) return
        if (visible && shownToday && before == action?.name) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "校园同步提醒", NotificationManager.IMPORTANCE_DEFAULT))
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled() ||
            manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return
        val instructions = buildList {
            if (timetable != null) add(when (timetable) {
                SyncAttention.LOGIN.name -> "打开课表，点右上角刷新，按提示完成学校登录"
                SyncAttention.ACCOUNT.name -> "打开课表，点右上角学校账号核对登录信息"
                else -> "打开课表，点右上角刷新以连接校园网"
            })
            if (hasCard) add("打开首页校园卡，点刷新以连接校园网")
        }.joinToString("。")
        val primary = if (timetable != null) WidgetLaunchTarget.TIMETABLE else WidgetLaunchTarget.CARD_BALANCE
        val notice = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("校园同步需要操作")
            .setContentText(instructions)
            .setStyle(NotificationCompat.BigTextStyle().bigText(instructions))
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(WidgetIntents.openApp(context, primary, 0))
        if (timetable != null && hasCard) {
            notice.addAction(0, "打开课表", WidgetIntents.openApp(context, WidgetLaunchTarget.TIMETABLE, 0))
            notice.addAction(0, "打开校园卡", WidgetIntents.openApp(context, WidgetLaunchTarget.CARD_BALANCE, 0))
        }
        try {
            manager.notify(ID, notice.build())
        } catch (_: SecurityException) {
            return
        }
        if (!shownToday) check(prefs.edit().putLong("last-day", day).commit())
    }
}

class CampusSyncWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val source = inputData.getString(CampusSync.INPUT) ?: return Result.failure()
        if (source != CampusSync.CARD && source != CampusSync.TIMETABLE) return Result.failure()
        AppGraph.account.restore()
        val done = CampusSync.run(applicationContext, source)
        return if (done) Result.success() else Result.retry()
    }
}
