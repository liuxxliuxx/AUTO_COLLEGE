package com.upcpocket.app.recording

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.IBinder
import java.time.LocalDate
import java.util.concurrent.Executors
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

class ClassBoundaryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        ClassRecordingService.refresh()
    }
}

class ClassRecordingService : Service() {
    private val audioThread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + audioThread)
    private val finished = mutableSetOf<String>()
    private var owner: String? = null
    private var day: LocalDate? = null
    private var active: RecordingClass? = null
    private var recorder: MediaRecorder? = null
    private var clip: Clip? = null
    private var tick: Job? = null
    @Volatile private var closing = false

    private fun clockIntent() =
        PendingIntent.getBroadcast(
            this,
            14,
            Intent(this, ClassBoundaryReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != PREPARE) {
            scope.launch { closeDay() }
            return START_NOT_STICKY
        }
        if (live === this) {
            refresh()
            return START_NOT_STICKY
        }
        val account = ClassroomAudio.host.currentOwner()
        if (
            account == null ||
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                    PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf()
            return START_NOT_STICKY
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "课堂录音", NotificationManager.IMPORTANCE_LOW)
        )
        try {
            startForeground(
                NOTICE,
                notification("正在读取今天的课表"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } catch (_: SecurityException) {
            state.value = "请在应用内重新准备录音"
            stopSelf()
            return START_NOT_STICKY
        }
        live = this
        day = LocalDate.now(schoolZone)
        owner = account
        refresh()
        return START_NOT_STICKY
    }

    private val evaluations = kotlinx.coroutines.sync.Mutex()

    private fun update() {
        scope.launch {
            if (!evaluations.tryLock()) return@launch
            try {
                if (!closing) evaluate()
            } finally {
                evaluations.unlock()
            }
        }
    }

    private suspend fun evaluate() {
        val date = day ?: return
        if (date != LocalDate.now(schoolZone) || ClassroomAudio.host.currentOwner() != owner) {
            closeDay()
            return
        }
        val now = System.currentTimeMillis()
        val boundOwner = owner ?: return
        val rows =
            runCatching {
                    withContext(Dispatchers.IO) {
                        withChosenTimes(
                            this@ClassRecordingService,
                            boundOwner,
                            date,
                            ClassroomAudio.host.classes(date),
                        )
                    }
                }
                .getOrElse {
                    if (it is CancellationException) throw it
                    if (closing || ClassroomAudio.host.currentOwner() != boundOwner) return
                    if (active == null || (active?.end ?: 0) <= now) finishClip()
                    show("课表暂不可读，稍后重试")
                    schedule(now + 60_000)
                    return
                }
        if (closing || ClassroomAudio.host.currentOwner() != owner) {
            closeDay()
            return
        }
        val selected =
            choices(this, date, boundOwner).getStringSet("selected-classes", emptySet()).orEmpty()
        val ongoing =
            rows.filter { it.start != null && it.end != null && now >= it.start && now < it.end }
        val lesson = ongoing.singleOrNull() ?: ongoing.singleOrNull { it.key in selected }
        if (active?.key != lesson?.key) finishClip()
        if (lesson != null && active == null && lesson.key !in finished) {
            if (!startClip(lesson)) {
                finished += lesson.key
                show("麦克风未能启动，本节未录制")
            }
        }
        val next =
            rows.filter { (it.start ?: 0) > now && it.end != null }.minByOrNull { it.start!! }
        if (lesson == null && ongoing.isEmpty() && next == null) {
            closeDay()
            return
        }
        when {
            active != null -> show("正在录制 · " + active!!.name)
            ongoing.size > 1 -> show("课程时间重叠，请在课堂录音页选择")
            next != null -> show("已准备 · 下一节 " + next.name)
        }
        val edge =
            rows.flatMap { listOfNotNull(it.start, it.end) }.filter { it > now }.minOrNull()
                ?: now + 60_000
        schedule(edge)
    }

    @SuppressLint("ScheduleExactAlarm")
    private fun schedule(at: Long) {
        val alarms = getSystemService(AlarmManager::class.java)
        val action = clockIntent()
        try {
            if (alarms.canScheduleExactAlarms())
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, action)
            else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, action)
        } catch (_: SecurityException) {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, action)
        }
        tick?.cancel()
        tick =
            scope.launch {
                delay((at - System.currentTimeMillis()).coerceIn(100, 60_000))
                update()
            }
    }

    private fun startClip(lesson: RecordingClass): Boolean {
        val db = RecordingStore.get(this)
        val boundOwner = owner ?: return false
        if (boundOwner != ClassroomAudio.host.currentOwner()) return false
        val record = db.begin(boundOwner, lesson.name, System.currentTimeMillis())
        val mic = MediaRecorder(this)
        return try {
            check(record.directory(this).mkdirs())
            mic.setAudioSource(MediaRecorder.AudioSource.MIC)
            mic.setOutputFormat(MediaRecorder.OutputFormat.AAC_ADTS)
            mic.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mic.setAudioChannels(1)
            mic.setAudioSamplingRate(16000)
            mic.setAudioEncodingBitRate(48000)
            mic.setOutputFile(record.raw(this).absolutePath)
            mic.setOnErrorListener { failed, _, _ ->
                scope.launch {
                    if (failed === recorder) {
                        finishClip(true)
                        update()
                    }
                }
            }
            mic.prepare()
            mic.start()
            recorder = mic
            clip = record
            active = lesson
            true
        } catch (_: Exception) {
            mic.release()
            db.update(record.id, "录音启动失败", "无音频")
            false
        }
    }

    private fun finishClip(interrupted: Boolean = false) {
        val record = clip ?: return
        active?.let { finished += it.key }
        val mic = recorder
        val stopped = runCatching { mic?.stop() }.isSuccess
        mic?.release()
        active = null
        recorder = null
        clip = null
        RecordingStore.get(this)
            .update(record.id, if (interrupted || !stopped) "中断，正在恢复" else "正在保存")
        RecordingJobs.process(this, record.id)
    }

    private fun show(label: String) {
        if (state.value == label) return
        state.value = label
        getSystemService(NotificationManager::class.java).notify(NOTICE, notification(label))
    }

    private fun notification(label: String): Notification {
        val stop =
            PendingIntent.getService(
                this,
                12,
                Intent(this, javaClass).setAction(STOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
        val builder =
            Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("课堂录音")
                .setContentText(label)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .addAction(Notification.Action.Builder(null, "结束今天录音", stop).build())
        ClassroomAudio.host.openRecordings(this)?.let(builder::setContentIntent)
        return builder.build()
    }

    private fun closeDay() {
        closing = true
        finishClip()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        closing = true
        getSystemService(AlarmManager::class.java).cancel(clockIntent())
        tick?.cancel()
        scope.launch {
            try {
                finishClip(true)
            } finally {
                if (live === this@ClassRecordingService) {
                    live = null
                    state.value = "尚未准备"
                }
                scope.cancel()
                audioThread.close()
            }
        }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "classroom_audio"
        private const val NOTICE = 8716
        private const val PREPARE = "prepare"
        private const val STOP = "stop"
        @Volatile private var live: ClassRecordingService? = null
        val state = MutableStateFlow("尚未准备")

        fun refresh() {
            live?.update()
        }

        fun armed() = live != null

        fun prepare(context: Context) {
            context.startForegroundService(
                Intent(context, ClassRecordingService::class.java).setAction(PREPARE)
            )
        }

        fun stop(context: Context) {
            if (live != null)
                context.startService(
                    Intent(context, ClassRecordingService::class.java).setAction(STOP)
                )
        }
    }
}
