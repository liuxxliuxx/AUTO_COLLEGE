package com.upcpocket.app.campus

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.upcpocket.app.MainActivity
import com.upcpocket.app.data.wechat.WeChatDirect
import kotlinx.coroutines.*

enum class CampusMiniProgram(val title: String, val originalId: String, vararg val directoryNames: String) {
    ID_CARD("i石大电子身份卡", "gh_7ca6b1365b77", "i石大", "i石大电子身份卡", "i石大·电子身份卡"),
    KUXUETU("酷学途", "gh_e0cc9df9a54e", "酷学途"),
}

/** One user-initiated navigation at a time. No notification events, gesture injection or saved UI data. */
class CampusNavigationService : AccessibilityService() {
    private enum class Step { DISCOVER, DIRECTORY, SEARCH, TYPE, RESULT, CONNECT, REQUEST_CODE, WAIT_VPN, VPN_SETTINGS, LOGOUT, CONFIRM }
    private data class Request(val step: Step, val program: CampusMiniProgram?, val until: Long, val backs: Int = 0)
    private var pending: Request? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val advance = Runnable { advance() }
    private val timeout = Runnable { fail() }
    private val watchConnection = object : Runnable {
        override fun run() {
            if (pending?.step !in setOf(Step.CONNECT, Step.REQUEST_CODE, Step.WAIT_VPN)) return
            advance()
            if (pending != null) handler.postDelayed(this, 900L)
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var verification: Job? = null

    override fun onServiceConnected() { instance = this }
    override fun onInterrupt() = fail()
    override fun onDestroy() {
        clear()
        scope.cancel()
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun clear() {
        pending = null
        handler.removeCallbacks(advance)
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(watchConnection)
        verification?.cancel()
        verification = null
    }

    private fun arm(step: Step, program: CampusMiniProgram? = null) {
        clear()
        issue = null
        pending = Request(step, program, SystemClock.elapsedRealtime() + 25_000L)
        handler.postDelayed(timeout, 25_000L)
        handler.postDelayed(advance, 450L)
        if (step == Step.CONNECT) handler.postDelayed(watchConnection, 900L)
    }

    private fun fail() {
        val request = pending ?: return
        issue = Issue(request.program, request.step in setOf(Step.VPN_SETTINGS, Step.LOGOUT, Step.CONFIRM))
        clear()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val request = pending ?: return
        if (event?.packageName?.toString() != expectedPackage(request)) return
        handler.removeCallbacks(advance)
        handler.postDelayed(advance, 180L)
    }

    private fun expectedPackage(request: Request) =
        if (request.program == null) CampusNetwork.VPN_PACKAGE else WeChatDirect.PACKAGE_NAME

    private fun advance() {
        val request = pending ?: return
        if (SystemClock.elapsedRealtime() >= request.until) return fail()
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != expectedPackage(request)) return
        fun labelled(label: String) = root.findAccessibilityNodeInfosByText(label).filter {
            it.isVisibleToUser && !it.isPassword && !it.isEditable &&
                (it.text?.toString() == label || it.contentDescription?.toString() == label)
        }
        val screen = Rect().also(root::getBoundsInScreen)
        fun inTabBar(node: AccessibilityNodeInfo): Boolean {
            val rect = Rect().also(node::getBoundsInScreen)
            return !rect.isEmpty && rect.centerY() > screen.top + screen.height() * 0.77
        }
        fun click(label: String, bottomTab: Boolean = false): Boolean {
            val nodes = labelled(label).filter { !bottomTab || inTabBar(it) }
            if (nodes.size != 1) return false
            var node: AccessibilityNodeInfo? = nodes.single()
            repeat(4) {
                val target = node ?: return false
                if (target.packageName?.toString() != expectedPackage(request)) return false
                if (target.isClickable) return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                node = target.parent
            }
            return false
        }
        if (request.step in setOf(Step.CONNECT, Step.REQUEST_CODE, Step.WAIT_VPN)) {
            val vpn = CampusNetwork.activeVpn(this)
            val connected = listOf("已连接", "连接成功", "登录成功").any { labelled(it).isNotEmpty() }
            if (vpn != null && connected && labelled("设置").isNotEmpty()) {
                val schoolHostShown = listOf("sslvpn.upc.edu.cn", "vpn.upc.edu.cn").any { host ->
                    labelled(host).isNotEmpty() || labelled("https://$host").isNotEmpty()
                }
                if (verification?.isActive != true) verification = scope.launch {
                    val reachable = if (schoolHostShown) {
                        CampusNetwork.schoolReachable(this@CampusNavigationService, vpn, privateOnly = false)
                    } else CampusNetwork.ready(this@CampusNavigationService)
                    if (!reachable) return@launch
                    if (pending !== request || CampusNetwork.activeVpn(this@CampusNavigationService) != vpn) return@launch
                    confirmedNetwork = vpn
                    verification = null
                    clear()
                    // Restore only our own activity after a verified, user-initiated connection.
                    // Android may defer the foreground launch; returning by hand uses the same gate.
                    runCatching { startActivity(Intent(this@CampusNavigationService, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
                }
                return
            }
        }
        val next: Step? = when (request.step) {
            Step.DISCOVER -> {
                val mainTabs = listOf("通讯录", "发现", "我").all { label -> labelled(label).any(::inTabBar) }
                if (mainTabs) {
                    if (click("发现", bottomTab = true)) Step.DIRECTORY else return
                } else {
                    // Use Back only to return to navigation. Never click chat contents, send,
                    // discard, or acknowledge a payment. Leave focused editors and dialogs to the user.
                    if (request.backs >= 4 || root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.isEditable == true ||
                        root.className?.toString()?.contains("Dialog") == true ||
                        listOf("支付", "付款", "放弃编辑", "保存草稿", "确认离开").any { labelled(it).isNotEmpty() }) {
                        return fail()
                    }
                    if (!performGlobalAction(GLOBAL_ACTION_BACK)) return fail()
                    pending = request.copy(backs = request.backs + 1)
                    handler.removeCallbacks(advance)
                    handler.postDelayed(advance, 650L)
                    return
                }
            }
            Step.DIRECTORY -> {
                if (!labelled("发现").any(::inTabBar) || labelled("朋友圈").isEmpty()) return
                if (click("小程序")) Step.SEARCH else return
            }
            Step.SEARCH -> {
                val program = request.program ?: return
                if (listOf("小程序", "最近使用", "我的小程序").none { labelled(it).isNotEmpty() }) return
                if (program.directoryNames.any { click(it) }) { clear(); return }
                if (click("搜索小程序") || click("搜索")) Step.TYPE else return
            }
            Step.TYPE -> {
                val field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
                if (!field.isEditable || field.isPassword || !field.isVisibleToUser) return
                if (field.hintText?.toString() !in setOf("搜索", "搜索小程序", "搜索小程序名称")) return
                val term = request.program?.directoryNames?.first() ?: return
                val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, term) }
                if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return
                Step.RESULT
            }
            Step.RESULT -> if (request.program?.directoryNames?.any { click(it) } == true) null else return
            Step.CONNECT, Step.REQUEST_CODE -> {
                if (click("获取验证码") || click("发送动态码")) {
                    pending = request.copy(step = Step.WAIT_VPN, until = SystemClock.elapsedRealtime() + 120_000L)
                    handler.removeCallbacks(timeout)
                    handler.postDelayed(timeout, 120_000L)
                    return
                }
                if (request.step == Step.CONNECT && (click("连接") || click("连接VPN"))) Step.REQUEST_CODE else return
            }
            Step.WAIT_VPN -> return
            Step.VPN_SETTINGS -> if (click("设置")) Step.LOGOUT else return
            Step.LOGOUT -> if (click("退出登录")) Step.CONFIRM else return
            Step.CONFIRM -> {
                if (!listOf("退出登录", "确认退出登录", "确定退出登录？").any { labelled(it).isNotEmpty() }) return
                if (click("退出") || click("确定")) null else return
            }
        }
        if (next == null) clear() else {
            pending = request.copy(step = next)
            handler.removeCallbacks(advance)
            handler.postDelayed(advance, 400L)
        }
    }

    companion object {
        internal data class Issue(val program: CampusMiniProgram?, val disconnect: Boolean)
        internal var issue by mutableStateOf<Issue?>(null)
        private var instance: CampusNavigationService? = null
        @Volatile internal var confirmedNetwork: android.net.Network? = null
            private set
        internal val enabled get() = instance != null
        internal fun findMiniProgram(program: CampusMiniProgram) = instance?.arm(Step.DISCOVER, program)
        internal fun requestCode() = instance?.arm(Step.CONNECT)
        internal fun endVpn() = instance?.arm(Step.VPN_SETTINGS)
        internal fun cancel() = instance?.clear()
    }
}

internal fun openPackage(context: Context, name: String): Boolean = runCatching {
    val intent: Intent = context.packageManager.getLaunchIntentForPackage(name) ?: return false
    if (intent.component?.packageName != name) return false
    context.startActivity(intent)
    true
}.getOrDefault(false)
