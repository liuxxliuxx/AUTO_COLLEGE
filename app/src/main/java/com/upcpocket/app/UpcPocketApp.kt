package com.upcpocket.app

import android.app.Application
import android.webkit.WebView
import com.upcpocket.app.core.AppGraph
import com.upcpocket.app.widget.WidgetAutoRefresh
import com.upcpocket.app.widget.WidgetUpdates
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * 应用入口。
 *
 * 启动只做宿主级工作：装配插件、让已激活插件做轻量初始化、恢复各自可恢复状态。
 * 具体 feature 是否初始化由激活插件决定；未注册/未激活的 feature 不会收到回调。
 *
 * 恢复本人账号及待办归属后，登记独立于桌面组件的课表、余额和已启用的学习平台任务。
 */
class UpcPocketApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        AppGraph.init(this)
        com.upcpocket.app.recording.ClassroomAudio.host = com.upcpocket.app.smart.PocketRecordingHost
        // 诊断 sink 在所有 feature 之前安装；release 也启用，不依赖 BuildConfig.DEBUG。
        AppGraph.installDiagnostics()
        AppGraph.startPlugins()
        AppGraph.notifyPluginsCreated()
        AppGraph.todoStoreOrNull?.bindSchoolOwner(
            AppGraph.account.accountReference.map { it?.accountId?.value }
        ) { AppGraph.account.accountReference.value?.accountId?.value }

        // 仅调试包开启 WebView 远程调试，便于核对图书馆的官方登录页；
        // release 包不会开启，也不暴露任何页面内容。
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)

        // 先恢复统一账号并完成上次中断的清理，再允许插件恢复自己的业务状态。
        // 账号恢复只读本机密文/状态文件，不联网、不遍历业务。
        appScope.launch {
            AppGraph.account.restore()
            AppGraph.restorePlugins()
            AppGraph.account.accountReference.value?.let { ref ->
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    com.upcpocket.app.recording.RecordingJobs.recover(this@UpcPocketApp, ref.accountId.value)
                }
            }
            com.upcpocket.app.smart.CampusSync.schedule(this@UpcPocketApp)
            com.upcpocket.app.ui.learning.ZhihuishuSync.schedule(this@UpcPocketApp)
            com.upcpocket.app.smart.CampusSync.catchUp(this@UpcPocketApp)
            WidgetUpdates.requestTodo(this@UpcPocketApp)
            WidgetAutoRefresh.reconcile(this@UpcPocketApp)
        }

        // 诊断开关是用户偏好；DataStore 读取完成前使用默认开启，之后立即同步。
        appScope.launch {
            var lastWidgetAppearance: com.upcpocket.app.designsystem.WidgetAppearance? = null
            AppGraph.uiPrefsStore.flow.collect { prefs ->
                AppGraph.diagnostics.setEnabled(prefs.diagnosticsEnabled)
                if (lastWidgetAppearance != prefs.widgetAppearance) {
                    lastWidgetAppearance = prefs.widgetAppearance
                    WidgetUpdates.requestAppearanceRedraw(this@UpcPocketApp)
                }
            }
        }

        // 账号状态变化时只迁移本机余额缓存并重绘组件；清理中/LOADING 会让
        // 组件立即撤下旧身份数值，不等待新账号查询成功。
        appScope.launch {
            AppGraph.account.state.collect { state ->
                com.upcpocket.app.recording.ClassRecordingService.refresh()
                // 有完整有效学号的统一账号成立后，旧版明文草稿不再是任何数据源；
                // 即使余额插件未激活也在这里删除，避免遗留明文。
                if (state.isCredentialSaved && state.studentIdAvailable) {
                    runCatching { AppGraph.cardInputRepository.clear() }
                }
                runCatching { AppGraph.prepareCardForAccount() }
                AppGraph.requestCardWidgetUpdate()
                AppGraph.requestTimetableWidgetUpdate()
                WidgetUpdates.requestTodo(this@UpcPocketApp)
                WidgetAutoRefresh.reconcile(this@UpcPocketApp)
            }
        }

        // 课表查询成功后，此订阅只重绘桌面组件。
        appScope.launch {
            val service = AppGraph.timetableServiceOrNull ?: return@launch
            service.state.collect { state ->
                if (state.weekState == com.upcpocket.app.timetable.TimetableWeekState.READY ||
                    state.weekState == com.upcpocket.app.timetable.TimetableWeekState.CACHED ||
                    state.weekState == com.upcpocket.app.timetable.TimetableWeekState.EMPTY
                ) {
                    AppGraph.requestTimetableWidgetUpdate()
                }
            }
        }
    }
}
