package com.upcpocket.app.ui.learning

import android.webkit.WebView
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.upcpocket.app.core.AppGraph
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
fun ZhihuishuSyncSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val school by AppGraph.account.accountReference.collectAsState()
    LaunchedEffect(school) { ZhihuishuSync.restoreStatus(context) }
    var enabled by remember(school) { mutableStateOf(ZhihuishuSync.enabled(context)) }
    val state by ZhihuishuSync.state.collectAsState()
    val successful by ZhihuishuSync.lastSuccessfulSync.collectAsState()
    var browser by remember { mutableStateOf<WebView?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text("智慧树作业与考试", style = MaterialTheme.typography.titleMedium)
            Text("每 12 小时读取课程作业与考试清单", style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = enabled, enabled = school != null, onCheckedChange = { value ->
            scope.launch {
                ZhihuishuSync.setEnabled(context, value)
                enabled = ZhihuishuSync.enabled(context)
                if (enabled && value) job = scope.launch { ZhihuishuSync.sync(context) { browser = it } }
            }
        })
    }
    if (school == null) Text("请先在学校账号设置中保存账号", style = MaterialTheme.typography.bodySmall)
    if (enabled) {
        Text(state, style = MaterialTheme.typography.bodySmall)
        if(successful > 0) {
            val time = java.time.Instant.ofEpochMilli(successful).atZone(java.time.ZoneId.of("Asia/Shanghai"))
                .format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm"))
            Text("最近成功同步 $time",style = MaterialTheme.typography.bodySmall)
        }
        TextButton(onClick = {
            if (job?.isActive != true) job = scope.launch { ZhihuishuSync.sync(context) { browser = it } }
        }) { Text("同步或完成机构验证") }
    }
    val page = browser
    if (page != null) Dialog(
        onDismissRequest = { job?.cancel(); browser = null },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(state, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = { job?.cancel(); browser = null }) { Text("关闭") }
                }
                AndroidView(factory = { page }, modifier = Modifier.fillMaxSize())
            }
        }
    }
}
