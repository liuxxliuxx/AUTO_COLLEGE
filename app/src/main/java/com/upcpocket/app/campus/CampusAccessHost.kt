package com.upcpocket.app.campus

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.upcpocket.app.data.wechat.WeChatDirect
import com.upcpocket.app.data.wechat.WeChatSendResult
import com.upcpocket.app.plugin.ui.CampusAccess
import com.upcpocket.app.plugin.ui.LocalCampusAccess
import com.upcpocket.app.plugin.ui.LocalDockClearance
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.collect

internal class CampusAccessSession(private val context: Context, private val scope: CoroutineScope) : CampusAccess {
    var waiting by mutableStateOf(false)
        private set
    var miniProgram by mutableStateOf<CampusMiniProgram?>(null)
    var missingVpn by mutableStateOf(false)
        private set
    private var check: Job? = null
    private var generation = 0L
    private var pending: (() -> Unit)? = null
    private var startedVpn = false
    private var schoolNetwork: Network? = null
    private var candidateNetwork: Network? = null
    var showDisconnect by mutableStateOf(false)
        private set
    private var externalStarted = false
    private var externalLeft = false
    private var foreground = true

    override suspend fun ready() = CampusNetwork.ready(context)

    override fun request(action: () -> Unit) {
        generation++
        pending = action
        verify(openClient = true)
    }

    fun verify(openClient: Boolean = false) {
        if (pending == null || !foreground) return
        check?.cancel()
        val ticket = generation
        check = scope.launch {
            val access = CampusNetwork.access(context)
            if (!foreground || ticket != generation) return@launch
            if (access != CampusNetwork.Access.UNAVAILABLE) {
                if (CampusNavigationService.issue?.program == null) CampusNavigationService.issue = null
                if (startedVpn) {
                    val vpn = CampusNetwork.activeVpn(context)
                    if (access == CampusNetwork.Access.SCHOOL_VPN) schoolNetwork = vpn
                    else if (access == CampusNetwork.Access.PRIVATE_CAMPUS_ROUTE) candidateNetwork = vpn
                }
                val action = pending
                cancelWait()
                action?.invoke()
            } else {
                waiting = true
                if (openClient && !needsLocation && CampusNetwork.activeVpn(context) == null) launchVpn()
            }
        }
    }

    val needsLocation: Boolean get() {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        return manager.getNetworkCapabilities(manager.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
    }

    fun launchVpn() {
        val initial = CampusNetwork.activeVpn(context)
        if (initial == null) CampusNavigationService.requestCode()
        val opened = openPackage(context, CampusNetwork.VPN_PACKAGE)
        missingVpn = !opened
        if (!opened) CampusNavigationService.cancel()
        if (opened && initial == null) startedVpn = true
    }

    fun cancelWait() {
        generation++
        val wasWaiting = pending != null
        pending = null
        waiting = false
        missingVpn = false
        startedVpn = false
        if (wasWaiting) CampusNavigationService.cancel()
    }

    override fun finish() {
        cancelWait()
        val active = CampusNetwork.activeVpn(context)
        val owned = schoolNetwork
        schoolNetwork = null
        val candidate = candidateNetwork
        candidateNetwork = null
        if (active == null || (active != owned && active != candidate)) return
        if (active == owned && CampusNavigationService.enabled) {
            CampusNavigationService.endVpn()
            if (!openPackage(context, CampusNetwork.VPN_PACKAGE)) CampusNavigationService.cancel()
        } else showDisconnect = true
    }

    fun dismissDisconnect() { showDisconnect = false }

    fun onPause() {
        foreground = false
        if (externalStarted) externalLeft = true
    }

    fun onResume() {
        foreground = true
        if (externalLeft) {
            externalLeft = false
            externalStarted = false
            CampusNavigationService.cancel()
            finish()
        } else verify()
    }

    fun external() { externalStarted = true }

    fun launchMiniProgram(program: CampusMiniProgram) {
        if (WeChatDirect.openMiniProgram(context, program.originalId) == WeChatSendResult.Sent) {
            external()
        } else if (CampusNavigationService.enabled) {
            CampusNavigationService.findMiniProgram(program)
            if (openPackage(context, WeChatDirect.PACKAGE_NAME)) external() else {
                CampusNavigationService.cancel()
                miniProgram = program
            }
        } else miniProgram = program
    }
}

internal val LocalCampusSession = staticCompositionLocalOf<CampusAccessSession?> { null }

@Composable
internal fun CampusAccessHost(route: String?, page: Int, dockClearance: Dp, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val session = remember(context, scope) { CampusAccessSession(context, scope) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, session) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> session.onResume()
                Lifecycle.Event.ON_PAUSE -> session.onPause()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var previous by remember { mutableStateOf<Pair<String?, Int>?>(null) }
    LaunchedEffect(route, page) {
        val old = previous
        previous = route to page
        if (old != null && old != previous && (old.first == route || !requiresCampusRoute(route))) session.finish()
    }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        session.verify()
    }
    LaunchedEffect(session.waiting, session, lifecycle) {
        if (session.waiting) campusChanges(context, lifecycle).collect { session.verify() }
    }
    CompositionLocalProvider(LocalCampusAccess provides session, LocalCampusSession provides session,
        LocalDockClearance provides dockClearance, content = content)

    if (session.waiting) {
        AlertDialog(onDismissRequest = session::cancelWait, title = { Text("连接校园网") },
            text = {
                Column {
                    Text(if (session.missingVpn) "请安装学校发布的「安全接入」客户端，然后重新检测。"
                        else "连接 UPC 无线网或在安全接入中完成动态码验证，再返回这里。")
                    if (CampusNavigationService.issue?.let { it.program == null && !it.disconnect } == true)
                        Text("自动导航已停止。可在客户端手动连接，或再次打开安全接入重试。")
                    if (session.needsLocation) TextButton(onClick = {
                        permissions.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
                    }) { Text("允许识别当前 Wi-Fi") }
                    TextButton(onClick = session::launchVpn) { Text("打开安全接入") }
                    if (!CampusNavigationService.enabled) TextButton(onClick = {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }) { Text("设置可选的校园入口导航") }
                }
            },
            confirmButton = { TextButton(onClick = { session.verify() }) { Text("重新检测") } },
            dismissButton = { TextButton(onClick = session::cancelWait) { Text("取消") } })
    }
    val issue = CampusNavigationService.issue
    if (issue != null && !session.waiting && session.miniProgram == null) {
        AlertDialog(onDismissRequest = { CampusNavigationService.issue = null },
            title = { Text("自动导航已停止") }, text = { Text(
                if (issue.program != null) "可在微信「发现 → 小程序」中搜索“${issue.program.directoryNames.first()}”。"
                else if (issue.disconnect) "请在安全接入中检查连接状态，按需选择「设置 → 退出登录」。"
                else "请在安全接入中完成验证，然后返回应用。") },
            confirmButton = { TextButton(onClick = {
                CampusNavigationService.issue = null
                if (issue.program != null) {
                    if (issue.program == CampusMiniProgram.ID_CARD) session.request { session.launchMiniProgram(issue.program) }
                    else session.launchMiniProgram(issue.program)
                } else openPackage(context, CampusNetwork.VPN_PACKAGE)
            }) { Text(if (issue.program != null) "重试" else "打开安全接入") } },
            dismissButton = { TextButton(onClick = { CampusNavigationService.issue = null }) { Text("关闭") } })
    }
    if (session.showDisconnect) AlertDialog(onDismissRequest = session::dismissDisconnect,
        title = { Text("结束校园访问") }, text = { Text("要断开连接，请在安全接入中选择「设置 → 退出登录」。") },
        confirmButton = { TextButton(onClick = {
            session.dismissDisconnect()
            openPackage(context, CampusNetwork.VPN_PACKAGE)
        }) { Text("打开安全接入") } }, dismissButton = {
            TextButton(onClick = session::dismissDisconnect) { Text("保持连接") }
        })
    session.miniProgram?.let { target ->
        AlertDialog(onDismissRequest = { session.miniProgram = null }, title = { Text(target.title) },
            text = {
                Column {
                    Text("在微信的「发现 → 小程序」中搜索“${target.title}”。")
                    if (!CampusNavigationService.enabled) TextButton(onClick = {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }) { Text("设置可选的校园入口导航") }
                }
            }, confirmButton = { TextButton(onClick = {
                session.miniProgram = null
                CampusNavigationService.findMiniProgram(target)
                if (openPackage(context, WeChatDirect.PACKAGE_NAME)) session.external()
                else {
                    CampusNavigationService.cancel()
                    Toast.makeText(context, "未安装微信", Toast.LENGTH_SHORT).show()
                }
            }) { Text("打开微信") } }, dismissButton = {
                TextButton(onClick = { session.miniProgram = null }) { Text("取消") }
            })
    }
}

internal fun requiresCampusRoute(route: String?): Boolean = route != null &&
    (route.startsWith("library.") || route.startsWith("power.") || route.startsWith("classroom.") ||
        route.startsWith("shiguang.") || route.startsWith("serviceportal.") || route.startsWith("card."))

private fun campusChanges(context: Context, lifecycle: Lifecycle) = callbackFlow {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { trySend(Unit) }
        override fun onLost(network: Network) { trySend(Unit) }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { trySend(Unit) }
    }
    val observer = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_RESUME) trySend(Unit)
    }
    manager.registerDefaultNetworkCallback(callback)
    lifecycle.addObserver(observer)
    trySend(Unit)
    awaitClose { manager.unregisterNetworkCallback(callback); lifecycle.removeObserver(observer) }
}.conflate()

@Composable
internal fun CampusRoute(onBack: () -> Unit, content: @Composable () -> Unit) {
    val gate = LocalCampusAccess.current
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var allowed by remember { mutableStateOf(false) }
    LaunchedEffect(gate, lifecycle) {
        var first = true
        campusChanges(context, lifecycle).collectLatest {
            val ready = gate.ready()
            val resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            if (!ready || resumed) allowed = ready
            if (first && resumed) {
                first = false
                if (!ready) gate.request { allowed = true }
            }
        }
    }
    if (allowed) content() else {
        androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize(),
            contentAlignment = androidx.compose.ui.Alignment.Center) {
            Column {
                Text("需要连接校园网")
                TextButton(onClick = { gate.request { allowed = true } }) { Text("连接并继续") }
                TextButton(onClick = onBack) { Text("返回") }
            }
        }
    }
}
