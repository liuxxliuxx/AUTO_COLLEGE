package com.upcpocket.app.recording

import android.Manifest
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun choices(context: Context, day: LocalDate, owner: String) =
    context.getSharedPreferences("class-times-" + owner + "-" + day, Context.MODE_PRIVATE)

internal fun withChosenTimes(
    context: Context,
    owner: String,
    day: LocalDate,
    rows: List<RecordingClass>,
): List<RecordingClass> {
    val prefs = choices(context, day, owner)
    return rows.map { row ->
        if (row.start != null && row.end != null) row
        else
            row.copy(
                start = prefs.getLong(row.key + ".start", -1).takeIf { it >= 0 },
                end = prefs.getLong(row.key + ".end", -1).takeIf { it >= 0 },
            )
    }
}

@Composable
fun RecordingPanel(owner: String?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val updates by ClassroomAudio.changes.collectAsState()
    val state by ClassRecordingService.state.collectAsState()
    val player = remember(owner) { MediaPlayer() }
    DisposableEffect(player) { onDispose { player.release() } }
    var message by remember { mutableStateOf("") }
    var rows by remember(owner) { mutableStateOf(emptyList<RecordingClass>()) }
    var clips by remember(owner) { mutableStateOf(emptyList<Clip>()) }
    var editing by remember { mutableStateOf<RecordingClass?>(null) }
    val day = LocalDate.now(schoolZone)
    val db = remember { RecordingStore.get(context) }
    LaunchedEffect(owner) {
        if (owner != null) withContext(Dispatchers.IO) { RecordingJobs.recover(context, owner) }
    }
    LaunchedEffect(owner, day, updates, state) {
        if (owner != null)
            withContext(Dispatchers.IO) {
                val lessons = withChosenTimes(context, owner, day, ClassroomAudio.host.classes(day))
                val audio = db.clips(owner)
                withContext(Dispatchers.Main) {
                    rows = lessons
                    clips = audio
                }
            }
    }
    val prepare = {
        val canRecord =
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        val canNotify =
            Build.VERSION.SDK_INT < 33 ||
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
        if (canRecord && canNotify) {
            try {
                ClassRecordingService.prepare(context)
                message = ""
            } catch (_: RuntimeException) {
                message = "录音服务未能启动，请在应用可见时重试"
            }
        } else message = "请允许麦克风和通知，以便锁屏录音和随时停止"
    }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            prepare()
        }
    fun playback(clip: Clip, offset: Long) {
        runCatching {
                player.reset()
                player.setDataSource(clip.audio(context).absolutePath)
                player.setOnPreparedListener {
                    it.seekTo(offset, MediaPlayer.SEEK_CLOSEST)
                    it.start()
                }
                player.prepareAsync()
            }
            .onFailure { message = "录音暂时无法播放" }
    }
    Text("课堂录音", style = MaterialTheme.typography.titleLarge)
    Text(state)
    if (owner == null) Text("请先保存学校账号并同步课表")
    if (owner != null && !ClassRecordingService.armed()) {
        Text("请在已获准录音的课堂使用。准备后锁屏也会按今天的课表录制，课间暂停。")
        Button(
            enabled =
                rows.any {
                    it.start != null && it.end != null && it.end > System.currentTimeMillis()
                },
            onClick = {
                val permissions =
                    if (Build.VERSION.SDK_INT >= 33)
                        arrayOf(
                            Manifest.permission.RECORD_AUDIO,
                            Manifest.permission.POST_NOTIFICATIONS,
                        )
                    else arrayOf(Manifest.permission.RECORD_AUDIO)
                permission.launch(permissions)
            },
        ) {
            Text("准备今天录音")
        }
        if (rows.isEmpty()) Text("本机暂无今天的课程")
    } else if (owner != null)
        OutlinedButton(onClick = { ClassRecordingService.stop(context) }) { Text("结束今天录音") }
    if (!context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()) {
        Text("当前系统可能延后锁屏时的课程边界")
        TextButton(
            onClick = {
                runCatching {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            Uri.parse("package:" + context.packageName),
                        )
                    )
                }
            }
        ) {
            Text("允许准时开停")
        }
    }
    for (row in rows) {
        val unknown = row.start == null || row.end == null
        val overlap =
            rows.any { other ->
                other.key != row.key &&
                    other.start != null &&
                    other.end != null &&
                    row.start != null &&
                    row.end != null &&
                    other.start < row.end &&
                    row.start < other.end
            }
        if (owner != null && (unknown || overlap))
            TextButton(
                onClick = {
                    if (unknown) editing = row
                    else {
                        val prefs = choices(context, day, owner)
                        val conflicts =
                            rows
                                .filter { other ->
                                    other.start != null &&
                                        other.end != null &&
                                        row.start != null &&
                                        row.end != null &&
                                        other.start < row.end &&
                                        row.start < other.end
                                }
                                .map { it.key }
                                .toSet()
                        val selected =
                            prefs.getStringSet("selected-classes", emptySet()).orEmpty() -
                                conflicts + row.key
                        prefs.edit().putStringSet("selected-classes", selected).apply()
                        ClassRecordingService.refresh()
                        message = "重叠时录制 " + row.name
                    }
                }
            ) {
                Text(
                    if (unknown) row.name + " · 设置本次时间"
                    else "重叠时选择 " + row.name + " " + row.location
                )
            }
    }
    val model = RecordingJobs.model(context)
    if (!model.isFile) {
        Text(RecordingJobs.modelStatus(context).getString("status", null) ?: "下载中文转写模型后，录音会在本机分析。")
        TextButton(onClick = { RecordingJobs.download(context) }) { Text("下载本地转写模型（148 MB）") }
    }
    if (message.isNotEmpty()) Text(message)
    if (clips.isNotEmpty()) Text("已录课程", style = MaterialTheme.typography.titleMedium)
    for (clip in clips) {
        val mentions by
            produceState(emptyList<ExamMention>(), clip.id, updates) {
                value = withContext(Dispatchers.IO) { db.mentions(clip.id) }
            }
        OutlinedCard(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Text(clip.title + clip.number, style = MaterialTheme.typography.titleMedium)
                Text(clip.status + " · " + clip.analyzed)
                if (clip.audio(context).isFile)
                    Row {
                        TextButton(onClick = { playback(clip, 0) }) { Text("播放") }
                        TextButton(
                            onClick = {
                                if (runCatching { player.isPlaying }.getOrDefault(false))
                                    player.pause()
                            }
                        ) {
                            Text("暂停")
                        }
                        if (clip.analyzed !in listOf("已分析", "正在本机转写"))
                            TextButton(onClick = { RecordingJobs.process(context, clip.id) }) {
                                Text("重试分析")
                            }
                    }
                else if (clip.status != "录音中" && clip.raw(context).isFile)
                    TextButton(onClick = { RecordingJobs.process(context, clip.id) }) {
                        Text("恢复片段")
                    }
                for (mention in mentions) {
                    Text((if (mention.added) "已加入考试 · " else "待确认 · ") + mention.text)
                    Row {
                        TextButton(onClick = { playback(clip, mention.offset) }) {
                            Text(
                                "回听 " +
                                    mention.offset / 60000 +
                                    "分" +
                                    mention.offset / 1000 % 60 +
                                    "秒"
                            )
                        }
                        if (!mention.added)
                            TextButton(
                                onClick = {
                                    scope.launch {
                                        val ok =
                                            ClassroomAudio.host.addExam(
                                                clip.owner,
                                                clip.id + "-" + mention.offset,
                                                clip.title + " · " + mention.text,
                                                mention.dueAt,
                                            )
                                        if (ok)
                                            withContext(Dispatchers.IO) {
                                                db.markAdded(clip.id, mention.offset)
                                            }
                                        else message = "待办未能保存，可重试"
                                    }
                                }
                            ) {
                                Text("加入考试待办")
                            }
                    }
                }
            }
        }
    }
    editing?.let { row ->
        var start by remember(row.key) { mutableStateOf("") }
        var end by remember(row.key) { mutableStateOf("") }
        var invalid by remember(row.key) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(row.name) },
            text = {
                Column {
                    OutlinedTextField(
                        start,
                        { start = it },
                        label = { Text("上课时间（08:00）") },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        end,
                        { end = it },
                        label = { Text("下课时间（09:40）") },
                        singleLine = true,
                    )
                    if (invalid) Text("请输入有效的起止时间")
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val fmt = DateTimeFormatter.ofPattern("H:mm")
                        val range =
                            runCatching {
                                    listOf(start, end).map {
                                        day.atTime(LocalTime.parse(it.trim(), fmt))
                                            .atZone(schoolZone)
                                            .toInstant()
                                            .toEpochMilli()
                                    }
                                }
                                .getOrNull()
                        if (range != null && range[1] > range[0] && owner != null) {
                            choices(context, day, owner)
                                .edit()
                                .putLong(row.key + ".start", range[0])
                                .putLong(row.key + ".end", range[1])
                                .apply()
                            editing = null
                            ClassroomAudio.updated()
                            ClassRecordingService.refresh()
                        } else invalid = true
                    }
                ) {
                    Text("保存")
                }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("取消") } },
        )
    }
}
