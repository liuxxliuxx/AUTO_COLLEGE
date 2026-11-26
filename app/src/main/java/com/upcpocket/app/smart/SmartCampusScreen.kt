package com.upcpocket.app.smart

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.upcpocket.app.core.AppGraph
import com.upcpocket.app.recording.*
import com.upcpocket.app.todo.SmartTodoItem
import com.upcpocket.app.todo.TodoCategory
import com.upcpocket.app.todo.TodoSource
import com.upcpocket.app.ui.learning.ZhihuishuSyncSection
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay

object PocketRecordingHost : RecordingHost {
    override fun currentOwner() = AppGraph.account.accountReference.value?.accountId?.value

    override fun openRecordings(context: android.content.Context) =
        SmartCampusActivity.open(context)

    override suspend fun classes(date: LocalDate) =
        AppGraph.timetableServiceOrNull?.cachedClasses(date).orEmpty().flatMap { course ->
            val meeting =
                RecordingClass(
                    course.id,
                    course.courseName,
                    course.startAt,
                    course.endAt,
                    course.location.orEmpty(),
                )
            if (course.recordingPeriods.size <= 1) listOf(meeting)
            else
                course.recordingPeriods.mapIndexed { index, (start, end) ->
                    meeting.copy(key = course.id + "-" + index, start = start, end = end)
                }
        }

    override suspend fun addExam(owner: String, key: String, title: String, dueAt: Long?): Boolean {
        val ref = AppGraph.account.accountReference.value ?: return false
        if (ref.accountId.value != owner) return false
        return AppGraph.todoStoreOrNull?.importItems(
            owner,
            TodoSource.RECORDING,
            "exams",
            listOf(SmartTodoItem(key, TodoCategory.EXAM, title, dueAt)),
            isCurrent = { AppGraph.account.accountReference.value == ref },
        ) == true
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartCampusScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val ref by AppGraph.account.accountReference.collectAsStateWithLifecycle()
    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val time = remember { DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(schoolZone) }
    var status by remember { mutableStateOf(emptyList<Pair<String, CampusSyncStatus>>()) }
    LaunchedEffect(ref) {
        while (true) {
            status =
                listOf(
                    "课表" to CampusSync.status(context, CampusSync.TIMETABLE),
                    "余额" to CampusSync.status(context, CampusSync.CARD),
                )
            delay(3_000)
        }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("智能校园") },
                navigationIcon = { TextButton(onClick = onBack) { Text("返回") } },
            )
        }
    ) { insets ->
        Column(
            Modifier.fillMaxSize()
                .padding(insets)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for ((name, sync) in status) {
                val date =
                    sync.lastSuccess
                        ?.let { " · 上次成功 " + time.format(Instant.ofEpochMilli(it)) }
                        .orEmpty()
                Text("$name · " + sync.message + date)
            }
            if (Build.VERSION.SDK_INT >= 33)
                TextButton(onClick = { notify.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                    Text("开启余额和同步通知")
                }
            HorizontalDivider()
            ZhihuishuSyncSection()
            HorizontalDivider()
            Text("QQ 回消息", style = MaterialTheme.typography.titleLarge)
            Text("收到 QQ 私聊或群聊通知时，同一会话合并为一条待办。")
            TextButton(
                onClick = {
                    context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                }
            ) {
                Text("管理 QQ 通知读取权限")
            }
            HorizontalDivider()
            key(ref?.accountId?.value) { RecordingPanel(ref?.accountId?.value) }
        }
    }
}
