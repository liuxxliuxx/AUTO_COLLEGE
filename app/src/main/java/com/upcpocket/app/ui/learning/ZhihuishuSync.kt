package com.upcpocket.app.ui.learning

import android.annotation.SuppressLint
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.view.View.MeasureSpec
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.work.*
import com.upcpocket.app.account.api.SchoolAccountReference
import com.upcpocket.app.core.AppGraph
import com.upcpocket.app.todo.*
import com.upcpocket.app.upcauth.UpcAuthFailure
import com.upcpocket.app.upcauth.ZhihuishuInstitutionAuth
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import org.json.JSONTokener
import java.time.LocalDateTime
import java.time.ZoneId
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

object ZhihuishuSync {
    private const val WORK = "zhihuishu-pending-v1"
    private const val PROFILE = "upcpocket_zhs_v1"
    private const val HALF_DAY = 12 * 60 * 60 * 1000L
    private const val CHANNEL = "zhihuishu-auth"
    private const val NOTICE = 60834
    private val lock = Mutex()
    private val status = MutableStateFlow("等待同步")
    val state = status.asStateFlow()
    private val lastSuccess = MutableStateFlow(0L)
    val lastSuccessfulSync = lastSuccess.asStateFlow()
    private var active: WebView? = null
    private var runJob: Job? = null
    private fun prefs(c: Context) = c.getSharedPreferences(WORK, Context.MODE_PRIVATE)
    fun enabled(c: Context) = prefs(c).getBoolean("enabled", false)
    fun restoreStatus(c: Context) {
        if (runJob == null && enabled(c)) {
            status.value = prefs(c).getString("status","等待同步") ?: "等待同步"
            lastSuccess.value = prefs(c).getLong("success",0)
        }
    }
    fun schedule(c: Context) {
        if (!enabled(c)) return
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        WorkManager.getInstance(c).enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<ZhihuishuWorker>(12, TimeUnit.HOURS).setConstraints(constraints)
                .setInitialDelay(12,TimeUnit.HOURS).build())
    }

    suspend fun setEnabled(c: Context, value: Boolean) {
        if (value) {
            prefs(c).edit().putBoolean("enabled", true).apply()
            schedule(c)
        } else invalidate(c)
    }

    suspend fun invalidate(c: Context): Boolean = withContext(Dispatchers.Main.immediate) {
        prefs(c).edit().putBoolean("enabled",false).commit()
        runJob?.cancelAndJoin()
        WorkManager.getInstance(c).cancelUniqueWork(WORK)
        c.getSystemService(NotificationManager::class.java).cancel(NOTICE)
        status.value = "等待同步"
        lastSuccess.value = 0
        val hadProfile = prefs(c).getBoolean("profile", false)
        if (hadProfile) {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return@withContext false
            val removed = runCatching {
                val store = ProfileStore.getInstance()
                if (PROFILE in store.allProfileNames) store.deleteProfile(PROFILE)
            }.isSuccess
            if (!removed) return@withContext false
        }
        prefs(c).edit().clear().commit()
    }

    private fun current(ref: SchoolAccountReference) = AppGraph.account.accountReference.value == ref

    private fun verification(c: Context, ref: SchoolAccountReference, background: Boolean) {
        if (!current(ref) || !enabled(c)) return
        val pref = prefs(c)
        pref.edit().putBoolean("interaction",true).apply()
        if (!background) return
        val today = java.time.LocalDate.now(ZoneId.of("Asia/Shanghai")).toEpochDay()
        if (pref.getLong("noticeDay",-1) == today ||
            (Build.VERSION.SDK_INT >= 33 && c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)) return
        val manager = c.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL,"智慧树账号验证",NotificationManager.IMPORTANCE_DEFAULT))
        if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return
        val posted = runCatching { manager.notify(NOTICE,Notification.Builder(c,CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("智慧树需要本人验证").setContentText("点此打开智能校园，完成机构验证后继续同步。")
            .setVisibility(Notification.VISIBILITY_PRIVATE).setAutoCancel(true)
            .setContentIntent(com.upcpocket.app.smart.SmartCampusActivity.open(c)).build()) }.isSuccess
        if(posted) pref.edit().putLong("noticeDay",today).apply()
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun sync(context: Context, onBrowser: ((WebView?) -> Unit)? = null) = withContext(Dispatchers.Main.immediate) {
        if (!lock.tryLock()) { if (onBrowser != null) status.value = "正在同步，请稍后重试"; return@withContext }
        var started = false
        try {
            if (AppGraph.account.state.value.status == com.upcpocket.app.account.api.SchoolAccountStatus.LOADING)
                AppGraph.account.restore()
            val ref = AppGraph.account.accountReference.value
            if (!enabled(context) || ref == null) {status.value = "请先保存学校账号并启用同步";return@withContext}
            val pref = prefs(context)
            val now = System.currentTimeMillis()
            if (onBrowser == null && now - pref.getLong("attempt", 0) in 0 until HALF_DAY) return@withContext
            if (onBrowser == null && pref.getBoolean("interaction", false)) {
                verification(context,ref,true)
                return@withContext
            }
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) ||
                !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                status.value = "请更新 Android 系统 WebView 后重试";return@withContext
            }
            runJob = currentCoroutineContext()[Job]
            started = true
            val old = pref.getString("owner", null)
            val binding = ref.accountId.value + "." + ref.credentialGeneration.value
            if (old != null && old != binding) {status.value = "旧账号会话待清理";return@withContext}
            if (!pref.edit().putString("owner",binding).putBoolean("profile",true).putLong("attempt",now).commit()) {
                status.value = "会话设置保存失败";return@withContext
            }
            val web = WebView(context)
            active = web
            WebViewCompat.setProfile(web,PROFILE)
            WebViewCompat.addDocumentStartJavaScript(web,ZhihuishuPages.observe,ZhihuishuPages.origins)
            web.settings.apply {
                javaScriptEnabled = true; domStorageEnabled = true
                allowContentAccess = false; allowFileAccess = false
                mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = false
            }
            val metrics = context.resources.displayMetrics
            val width = metrics.widthPixels.coerceAtLeast(360)
            val height = metrics.heightPixels.coerceAtLeast(640)
            web.measure(MeasureSpec.makeMeasureSpec(width,MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height,MeasureSpec.EXACTLY))
            web.layout(0,0,width,height)
            web.onResume()
            var blocked = false
            var casSeen = false
            var attempted = false
            var resolvedInstitution = false
            var challenge = false
            var casComplete = false
            var institutionReturned = false
            val identity = AppGraph.account.studentIdentity.value?.takeIf {
                it.accountId == ref.accountId && it.credentialGeneration == ref.credentialGeneration
            }?.studentId?.let { id ->
                MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
            }
            web.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (!request.isForMainFrame) return !request.url.scheme.equals("https", true)
                    val raw = request.url.toString()
                    val upgraded = ZhihuishuPages.tlsUpgrade(raw)
                    if (upgraded != null) { view.loadUrl(upgraded);return true }
                    val allow = current(ref) && ZhihuishuPages.canNavigate(raw)
                    if (allow && casSeen && request.url.host in setOf("upcsso.zhihuishu.com","oc.zhihuishu.com"))
                        institutionReturned = true
                    if (!allow) blocked = true
                    return !allow
                }
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    if (request.url.scheme == "http" || request.url.host == "collector.zhihuishu.com" || (request.isForMainFrame &&
                            !ZhihuishuPages.canNavigate(request.url.toString()))) {
                        return WebResourceResponse("text/plain","UTF-8",403,"Blocked", emptyMap(),null)
                    }
                    return null
                }
            }
            if (onBrowser != null) onBrowser(web)
            var shown = "正在读取本人课程"
            status.value = shown
            web.loadUrl(ZhihuishuPages.center)
            var catalog: JSONObject? = null
            val timeout = if (onBrowser == null) 60_000L else 240_000L
            withTimeoutOrNull(timeout) {
                while (current(ref) && !blocked && catalog == null) {
                    val raw = web.url.orEmpty()
                    val host = Uri.parse(raw).host
                    when {
                        ZhihuishuInstitutionAuth.isInstitutionEntry(raw) -> {
                            casSeen = true
                            if (!attempted) {
                                attempted = true
                                when (val auth = ZhihuishuInstitutionAuth(AppGraph.account).login(ref,raw)) {
                                    is ZhihuishuInstitutionAuth.Result.Callback -> {
                                        if (!current(ref) || web.url != raw) {blocked=true;continue}
                                        casComplete = true
                                        institutionReturned = true
                                        web.loadUrl(auth.url)
                                    }
                                    is ZhihuishuInstitutionAuth.Result.Failure -> {
                                        if(auth.reason in setOf(UpcAuthFailure.NETWORK_UNAVAILABLE, UpcAuthFailure.TLS_ERROR,
                                                UpcAuthFailure.UPSTREAM_ERROR, UpcAuthFailure.ACCOUNT_CHANGED,
                                                UpcAuthFailure.ACCOUNT_UNAVAILABLE)) {
                                            shown = "认证服务暂不可用，保留已有待办"
                                            return@withTimeoutOrNull
                                        }
                                        challenge = true
                                        verification(context,ref,onBrowser==null)
                                        shown = if(auth.reason == UpcAuthFailure.INVALID_CREDENTIALS)
                                            "学校账号或密码未通过，请检查账号设置" else "请在学校页面完成机构验证"
                                        status.value = shown
                                        if(onBrowser == null) return@withTimeoutOrNull
                                    }
                                }
                            }
                        }
                        host in setOf("login.zhihuishu.com","passport.zhihuishu.com") -> {
                            pref.edit().putBoolean("bound",false).apply()
                            casComplete = false
                            institutionReturned = false
                            shown = "请通过机构登录，选择中国石油大学（华东）"
                            status.value = shown
                            if (!resolvedInstitution) {
                                resolvedInstitution = true
                                val entry = ZhihuishuInstitutionAuth.officialEntry()
                                if (entry != null && current(ref) && raw == web.url) web.loadUrl(entry)
                                else web.evaluateJavascript(institutionChoice,null)
                            } else web.evaluateJavascript(institutionChoice,null)
                        }
                        host in setOf("hub.polymas.com","www.zhihuishu.com","onlineh5.zhihuishu.com","onlineweb.zhihuishu.com") -> {
                            web.loadUrl(ZhihuishuPages.center);delay(1000)
                        }
                        host == "hike-teaching-center.polymas.com" -> {
                            val data = read(web)
                            if (data != null && data.optString("document").substringBefore('?').endsWith("/ai-course-center") &&
                                !data.isNull("total") && data.getInt("seen") >= data.getInt("total")) {
                                if (data.optBoolean("invalid")) {blocked=true;continue}
                                val reported = data.optString("identity")
                                if (reported.isNotEmpty() && identity != null && reported != identity) {
                                    pref.edit().putBoolean("bound",false).putBoolean("interaction",true).apply()
                                    shown = "请使用当前保存的学校账号，平台返回的学号不匹配";return@withTimeoutOrNull
                                }
                                if (!pref.getBoolean("bound",false) && !casComplete) {
                                    if (!casSeen || !institutionReturned || !challenge || onBrowser == null) {
                                        shown = "请使用当前学校账号完成机构登录";return@withTimeoutOrNull
                                    }
                                    if(identity == null || reported != identity) {
                                        shown = "请在机构登录中核对学号，平台尚未确认当前账号"
                                        delay(450);continue
                                    }
                                }
                                if (current(ref)) pref.edit().putBoolean("bound",true).putBoolean("interaction",false).apply()
                                catalog = data
                            } else if (data != null && !data.isNull("total")) web.evaluateJavascript(ZhihuishuPages.scroll,null)
                        }
                    }
                    if(catalog == null) delay(450)
                }
            }
            if (!current(ref)) {status.value="学校账号已变更";return@withContext}
            if (blocked || catalog == null) {
                if (!blocked && (shown.startsWith("请") || challenge)) verification(context,ref,onBrowser==null)
                status.value = if (blocked) "机构登录或课程页已变化，保留已有待办"
                    else if(shown.startsWith("请") || challenge || shown.startsWith("认证服务")) shown else "未取得完整课程列表，保留已有待办"
                return@withContext
            }
            // Authentication UI is complete. The reader alone controls each pending-list route from here on.
            onBrowser?.invoke(null)
            val snapshot = catalog!!
            val courses = snapshot.getJSONArray("courses")
            var count = 0
            var partial = snapshot.optInt("other") > 0
            var readScope = courses.length() == 0 && !partial
            val store = AppGraph.todoStoreOrNull ?: run {status.value="待办模块不可用";return@withContext}
            for(i in 0 until courses.length()) {
                if (!current(ref) || !enabled(context)) return@withContext
                val course = courses.getJSONObject(i)
                val id = course.getString("id")
                val activity = course.optBoolean("activity")
                if(!id.matches(if(activity) ZhihuishuPages.courseKey else ZhihuishuPages.digits)) {partial=true;continue}
                status.value = "正在读取作业和考试（${i+1}/${courses.length()}）"
                val target = if(activity) ZhihuishuPages.courseTasks(id) else ZhihuishuPages.pendingList(id)
                web.loadUrl(target)
                var rows: JSONObject? = null
                withTimeoutOrNull(22_000) {
                    while(current(ref) && !blocked) {
                        if(web.url == target) {
                            val data = read(web)
                            if(data != null && data.optString("document") == target) {
                                rows = data
                                if (data.optBoolean("homework") && data.optBoolean("examination")) break
                                web.evaluateJavascript(ZhihuishuPages.scroll,null)
                            }
                        }
                        delay(400)
                    }
                }
                val data = rows
                if(data == null || blocked || !current(ref)) {partial=true;continue}
                val items = mutableListOf<SmartTodoItem>()
                val array = data.getJSONArray("items")
                var supported = !data.optBoolean("invalid")
                for(j in 0 until array.length()) {
                    val row = array.getJSONObject(j)
                    val date = row.optString("end")
                    val due = deadline(date)
                    if(date.isNotBlank() && due == null) supported = false
                    items += SmartTodoItem(row.getString("id"), if(row.getBoolean("exam")) TodoCategory.EXAM else TodoCategory.HOMEWORK,
                        (course.getString("title")+" · "+row.getString("title")).take(140),due)
                }
                val complete = supported && data.optBoolean("homework") && data.optBoolean("examination")
                val replace = complete
                if ((items.isNotEmpty() || replace) && !store.importItems(ref.accountId.value,TodoSource.ZHIHUISHU,
                        (if(activity) "activity:" else "share:") + id,items,replace) {current(ref)}) supported=false
                if(complete && supported) readScope = true
                count += items.size
                if(!supported || !data.optBoolean("homework") || !data.optBoolean("examination")) partial=true
            }
            if(current(ref)) {
                val expired = Uri.parse(web.url.orEmpty()).host in setOf("cas.upc.edu.cn","login.zhihuishu.com","passport.zhihuishu.com")
                if(expired) verification(context,ref,onBrowser==null)
                else context.getSystemService(NotificationManager::class.java).cancel(NOTICE)
                if(readScope) {
                    lastSuccess.value = System.currentTimeMillis()
                    pref.edit().putLong("success",lastSuccess.value).apply()
                }
                status.value = when {
                    expired -> "智慧树会话已过期，请完成机构验证"
                    partial -> "已读取 $count 项，部分课程未同步"
                    else -> "同步完成，共 $count 项"
                }
            }
        } catch(e: CancellationException) { status.value = "同步已停止，保留已有待办"; throw e }
        catch(_: Exception) {status.value = "同步失败，保留已有待办"}
        finally {
            onBrowser?.invoke(null)
            active?.apply { (parent as? android.view.ViewGroup)?.removeView(this);stopLoading();destroy() }
            active = null
            runJob = null
            if (started && enabled(context)) prefs(context).edit().putString("status",status.value).apply()
            lock.unlock()
        }
    }

    private suspend fun read(web: WebView): JSONObject? = suspendCancellableCoroutine { continuation ->
        web.evaluateJavascript("window.pocketPendingTasks && window.pocketPendingTasks()") { raw ->
            if(continuation.isActive) continuation.resumeWith(Result.success(runCatching {
                if(raw.length > 2_000_000) return@runCatching null
                JSONObject(JSONTokener(raw).nextValue() as String)
            }.getOrNull()))
        }
    }

    internal fun deadline(raw: String): Long? = runCatching {
        val value = raw.trim()
        when {
            value.matches(Regex("[0-9]{13}")) -> value.toLong()
            value.matches(Regex("[0-9]{10}")) -> value.toLong() * 1000
            value.endsWith("Z") -> java.time.Instant.parse(value).toEpochMilli()
            else -> LocalDateTime.parse(value.replace(' ','T').replace('/','-')).atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()
        }
    }.getOrNull()

    private const val institutionChoice = """(() => {
      const elements = Array.from(document.querySelectorAll('button,a,li,[role=option],.el-select-dropdown__item,span'));
      const visible = e => e.getClientRects().length && getComputedStyle(e).visibility !== 'hidden';
      const school = Array.from(document.querySelectorAll('.group-item')).find(e=>
        visible(e) && e.querySelector('.shcool-name')?.textContent.trim()==='中国石油大学（华东）');
      if(school && !window.pocketChoseSchool) {
        const go=school.querySelector('.go-login');if(go){window.pocketChoseSchool=true;go.click();}return;
      }
      const input = Array.from(document.querySelectorAll('input')).find(e=>visible(e)&&/学校|机构/.test(e.placeholder));
      if(input && !input.value){input.focus();input.value='中国石油大学';input.dispatchEvent(new Event('input',{bubbles:true}));return;}
      const entry=document.querySelector('.login-by-group') || elements.find(e=>visible(e)&&e.textContent.trim()==='通过机构登录');
      if(entry && !window.pocketChoseInstitution){window.pocketChoseInstitution=true;entry.click();}
    })()"""
}

class ZhihuishuWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context,params) {
    override suspend fun doWork(): Result {
        ZhihuishuSync.sync(applicationContext)
        return Result.success()
    }
}
