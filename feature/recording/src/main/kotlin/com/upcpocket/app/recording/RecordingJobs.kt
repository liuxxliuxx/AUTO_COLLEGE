package com.upcpocket.app.recording

import android.content.Context
import android.os.SystemClock
import androidx.work.*
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.time.Instant
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

object RecordingJobs {
    internal fun model(context: Context) = File(context.noBackupFilesDir, "whisper-base.bin")

    fun download(context: Context) {
        val work =
            OneTimeWorkRequestBuilder<SpeechModelWorker>()
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork("class-speech-model", ExistingWorkPolicy.KEEP, work)
    }

    internal fun process(context: Context, id: String) {
        val work =
            OneTimeWorkRequestBuilder<ClipWorker>().setInputData(workDataOf("clip" to id)).build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork("class-audio-$id", ExistingWorkPolicy.KEEP, work)
    }

    fun recover(context: Context, owner: String) {
        val db = RecordingStore.get(context)
        for (clip in db.clips(owner)) {
            if (clip.status == "录音中" && !ClassRecordingService.armed())
                db.update(clip.id, "中断，正在恢复")
            if (
                clip.status in listOf("正在保存", "中断，正在恢复") ||
                    clip.status == "录音中" && !ClassRecordingService.armed()
            )
                process(context, clip.id)
        }
    }

    internal fun modelStatus(context: Context) = context.getSharedPreferences("speech-model", 0)

    internal fun setModelStatus(context: Context, value: String) {
        modelStatus(context).edit().putString("status", value).apply()
        ClassroomAudio.updated()
    }
}

class SpeechModelWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        withContext(Dispatchers.IO) {
            val model = RecordingJobs.model(applicationContext)
            if (model.exists()) return@withContext Result.success()
            val pending = File(model.parentFile, "whisper-base.download")
            try {
                RecordingJobs.setModelStatus(applicationContext, "正在下载中文离线模型")
                val url =
                    URL(
                        "https://huggingface.co/ggerganov/whisper.cpp/resolve/fb5ed9369c26eaf08392504d8446da431e0fffb9/ggml-base.bin"
                    )
                val connection = url.openConnection() as HttpsURLConnection
                connection.connectTimeout = 15000
                connection.readTimeout = 30000
                val digest = MessageDigest.getInstance("SHA-256")
                try {
                    connection.inputStream.use { input ->
                        pending.outputStream().use { output ->
                            val buffer = ByteArray(65536)
                            var size = 0L
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                size += count
                                check(size <= 147951465L)
                                digest.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                            }
                            check(size == 147951465L)
                        }
                    }
                } finally {
                    connection.disconnect()
                }
                check(
                    digest.digest().joinToString("") { "%02x".format(it) } ==
                        "60ed5bc3dd14eea856493d334349b405782ddcaf0028d4b5df4088345fba2efe"
                )
                check(pending.renameTo(model))
                RecordingJobs.setModelStatus(applicationContext, "离线模型已就绪")
                ClassroomAudio.host.currentOwner()?.let { owner ->
                    RecordingStore.get(applicationContext)
                        .clips(owner)
                        .filter { it.analyzed == "需要下载离线模型" }
                        .forEach { RecordingJobs.process(applicationContext, it.id) }
                }
                Result.success()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                RecordingJobs.setModelStatus(applicationContext, "模型下载或校验失败，可重新下载")
                Result.failure()
            } finally {
                pending.delete()
            }
        }
}

class ClipWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val context = applicationContext

    override suspend fun doWork(): Result =
        withContext(Dispatchers.IO) {
            val db = RecordingStore.get(context)
            val clip =
                inputData.getString("clip")?.let(db::clip) ?: return@withContext Result.success()
            val file = clip.audio(context)
            try {
                if (!file.isFile) {
                    RecordedAudio.seal(clip.raw(context), file)
                    clip.raw(context).delete()
                }
                db.update(clip.id, if (clip.status.contains("中断")) "已保存中断前录音" else "已保存")
            } catch (_: Exception) {
                db.update(clip.id, "音频未能封装，已保留原始片段", "等待恢复")
                return@withContext Result.failure()
            }

            if (ClassroomAudio.host.currentOwner() != clip.owner)
                return@withContext Result.success()
            serial.withLock { analyze(clip, db, file) }
        }

    private suspend fun analyze(clip: Clip, db: RecordingStore, file: File): Result {
        val model = RecordingJobs.model(context)
        if (!model.isFile) {
            db.update(clip.id, analysis = "需要下载离线模型")
            return Result.success()
        }
        val progress = context.getSharedPreferences("speech-progress", 0)
        val previous = progress.getLong(clip.id, -1)
        val origin = Instant.ofEpochMilli(clip.started).atZone(schoolZone).toLocalDate()
        var handle = 0L
        val started = SystemClock.elapsedRealtime()
        try {
            db.update(clip.id, analysis = "正在本机转写")
            RecordedAudio.windows(file) { offset, samples ->
                if (offset <= previous) return@windows
                if (ClassroomAudio.host.currentOwner() != clip.owner) throw OwnerChanged()
                if (SystemClock.elapsedRealtime() - started > 300_000) throw ContinueLater()
                if (handle == 0L) {
                    if (!model.isFile) throw NeedModel()
                    handle = WhisperNative.open(model.absolutePath)
                    check(handle != 0L)
                }
                val text =
                    requireNotNull(WhisperNative.decode(handle, samples)).toString(Charsets.UTF_8)
                ExamSpeech.identify(text, origin).forEachIndexed { index, exam ->
                    val key = offset + index
                    db.mention(clip.id, key, exam.text, exam.dueAt)
                    if (
                        exam.dueAt != null &&
                            ClassroomAudio.host.addExam(
                                clip.owner,
                                clip.id + "-" + key,
                                clip.title + " · " + exam.text,
                                exam.dueAt,
                            )
                    )
                        db.markAdded(clip.id, key)
                }
                progress.edit().putLong(clip.id, offset).commit()
            }
            db.update(clip.id, analysis = "已分析")
            return Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: NeedModel) {
            db.update(clip.id, analysis = "需要下载离线模型")
            return Result.success()
        } catch (_: OwnerChanged) {
            db.update(clip.id, analysis = "已暂停")
            return Result.success()
        } catch (_: ContinueLater) {
            db.update(clip.id, analysis = "等待继续转写")
            return Result.retry()
        } catch (_: Exception) {
            db.update(clip.id, analysis = "转写失败，可重试")
            return Result.failure()
        } catch (_: LinkageError) {
            db.update(clip.id, analysis = "本机无法载入语音引擎")
            return Result.failure()
        } finally {
            if (handle != 0L) WhisperNative.close(handle)
        }
    }

    private class NeedModel : Exception()

    private class OwnerChanged : Exception()

    private class ContinueLater : Exception()

    private companion object {
        val serial = Mutex()
    }
}
