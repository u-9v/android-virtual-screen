package io.github.lejw0925.virtualscreen.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.lejw0925.virtualscreen.VirtualScreenApplication
import io.github.lejw0925.virtualscreen.backend.BackendKind
import io.github.lejw0925.virtualscreen.core.RuntimePolicies
import io.github.lejw0925.virtualscreen.core.ScreenSummary
import io.github.lejw0925.virtualscreen.core.SessionState
import io.github.lejw0925.virtualscreen.core.SessionStatus
import io.github.lejw0925.virtualscreen.mcp.McpServerState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Phone-side control room. Every live display is visible at once; the owner can
 * explicitly take over one screen, close one screen, or close all of them.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScreensHome(
    app: VirtualScreenApplication,
    state: SessionState,
    server: McpServerState,
    backendReady: Boolean,
    accessibilityConnected: Boolean,
    busy: Boolean,
    error: String?,
    onOpen: (String) -> Unit,
    onCreate: () -> Unit,
    onClose: (String) -> Unit,
    onCloseAll: () -> Unit,
    onSettings: () -> Unit,
    onBackend: () -> Unit,
    onAccessibility: (Boolean) -> Unit,
    onMcp: () -> Unit,
) {
    val l = LocalLanguage.current
    var confirmCloseAll by remember { mutableStateOf(false) }
    val screens = state.screens
    val lifecycle = LocalLifecycleOwner.current
    LaunchedEffect(lifecycle, screens.map { it.id }) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                val ids = app.sessions.state.value.screens.map { it.id }
                if (ids.isEmpty()) break
                withContext(Dispatchers.IO) { ids.forEach { runCatching { app.sessions.preview(it) } } }
                delay(RuntimePolicies.previewIntervalMs)
            }
        }
    }
    if (confirmCloseAll) AlertDialog(
        onDismissRequest = { confirmCloseAll = false },
        title = { Text(l.text("关闭全部虚拟屏？", "Close every virtual screen?", "關閉全部虛擬螢幕？")) },
        text = { Text(l.text("屏内运行的应用会一并停止。主屏上的同一应用不会被关闭。", "Apps running only on these displays will stop. The same app on the phone display is left alone.", "螢幕內執行的應用程式會一併停止。主螢幕上的同一應用程式不會被關閉。")) },
        confirmButton = { Button(onClick = { confirmCloseAll = false; onCloseAll() }, enabled = !busy) {
            Text(l.text("全部关闭", "Close all", "全部關閉"))
        } },
        dismissButton = { TextButton(onClick = { confirmCloseAll = false }) { Text(l.text("取消", "Cancel", "取消")) } },
    )
    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(l.text("虚拟屏", "Virtual screens", "虛擬螢幕"), style = MaterialTheme.typography.headlineSmall)
                Text(l.text("${screens.size} 块屏正在运行", "${screens.size} running", "${screens.size} 個執行中"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            AssistChip(onClick = onBackend, label = { Text(state.backend.wireName.replaceFirstChar(Char::uppercase)) },
                leadingIcon = { Icon(if (backendReady) Icons.Default.CheckCircle else Icons.Default.ErrorOutline, null,
                    Modifier.size(AssistChipDefaults.IconSize)) },
                colors = AssistChipDefaults.assistChipColors(
                    containerColor = if (backendReady) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.errorContainer))
            IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, l.text("设置", "Settings", "設定")) }
        }
        error?.let {
            Surface(Modifier.fillMaxWidth().padding(horizontal = 20.dp), shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer) {
                Text(it, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.height(8.dp))
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onCreate, enabled = !busy, modifier = Modifier.weight(1f)) {
                Icon(Icons.Default.Add, null); Spacer(Modifier.width(6.dp))
                Text(l.text("新建虚拟屏", "New screen", "新增虛擬螢幕"))
            }
            OutlinedButton(onClick = { confirmCloseAll = true }, enabled = !busy, modifier = Modifier.weight(1f)) {
                Icon(Icons.Default.Close, null); Spacer(Modifier.width(6.dp))
                Text(l.text("全部关闭", "Close all", "全部關閉"))
            }
        }
        Spacer(Modifier.height(8.dp))
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            itemsIndexed(screens, key = { _, screen -> screen.id }) { index, screen ->
                ScreenCard(screen, index, busy, onOpen, onClose)
            }
            item {
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onMcp, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Default.Link, null); Spacer(Modifier.width(6.dp))
                        Text(l.text("MCP 连接设置", "MCP connection", "MCP 連線設定"))
                    }
                    TextButton(onClick = { onAccessibility(!accessibilityConnected) }) {
                        Text(if (accessibilityConnected) l.text("无障碍已开", "Accessibility on", "無障礙已開")
                            else l.text("开启无障碍", "Enable accessibility", "開啟無障礙"))
                    }
                }
            }
        }
    }
}

@Composable
private fun ScreenCard(screen: ScreenSummary, index: Int, busy: Boolean, onOpen: (String) -> Unit, onClose: (String) -> Unit) {
    val l = LocalLanguage.current
    val error = screen.errorCode?.takeIf { it !in setOf("NO_RUNNING_APP", "APP_MOVED_TO_PHONE") }
        ?.let { localizedError(l, it) }
    Card(Modifier.fillMaxWidth().clickable(enabled = !busy) { onOpen(screen.id) }) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.width(96.dp).aspectRatio(9f / 16f).clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
                val frame = screen.frame
                if (frame != null) Image(frame.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else Icon(Icons.Default.Smartphone, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(screen.label ?: l.text("虚拟屏 ${index + 1}", "Screen ${index + 1}", "虛擬螢幕 ${index + 1}"),
                        Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    StatusChip(if (screen.status == SessionStatus.RUNNING) l.text("运行中", "Running", "執行中")
                        else screen.status.name.lowercase(), if (screen.status == SessionStatus.RUNNING) StatusTone.Positive else StatusTone.Neutral)
                }
                Text("display ${screen.displayId} · ${screen.config.width}×${screen.config.height} @${screen.config.density}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(screen.packageName ?: l.text("尚未启动应用", "No app yet", "尚未啟動應用程式"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (error != null) Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalButton(onClick = { onOpen(screen.id) }, enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)) {
                        Text(l.text("接管", "Take over", "接管"))
                    }
                    TextButton(onClick = { onClose(screen.id) }, enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) {
                        Icon(Icons.Default.Close, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp))
                        Text(l.text("关闭", "Close", "關閉"))
                    }
                }
            }
        }
    }
}
