package mirujam.mirusync.ui

import mirujam.mirusync.domain.PlannedAction
import mirujam.mirusync.domain.model.RunSummary
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import java.text.DateFormat
import java.util.Date
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
fun MiruSyncScreen(
    uiState: MainUiState,
    onAction: (MainAction) -> Unit,
    onPickSource: (String?) -> Unit
) {
    val sources = uiState.sources
    val draft = uiState.settings
    val taskName = draft.taskName
    val host = draft.host
    val port = draft.port
    val share = draft.share
    val remoteRoot = draft.remoteRoot
    val username = draft.username
    val password = uiState.password
    val scan = uiState.scan
    val scanning = uiState.operation == Operation.SCANNING
    val scanProgress = uiState.scanProgress
    val message = uiState.message
    val preview = uiState.preview
    val previewOperations = preview?.operations
    val syncBusy = uiState.syncBusy
    val syncStatus = uiState.syncStatus
    val history = uiState.history
    var showHistory by remember(history) { mutableStateOf(false) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.primaryContainer) {
                            Icon(Icons.Filled.CloudSync, contentDescription = null, modifier = Modifier.padding(8.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
                        }
                        Column {
                            Text("MiruSync", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                            Text("个人备份空间", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                },
                actions = {
                    IconButton(enabled = uiState.canEdit, onClick = { onAction(MainAction.ShowServerDialog) }) {
                        Icon(Icons.Filled.Settings, contentDescription = "服务器设置")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            if (uiState.operation == Operation.LOAD_FAILED) item {
                Button(onClick = { onAction(MainAction.RetryLoad) }) { Text("重新加载设置") }
            }
            item {
                Card(shape = RoundedCornerShape(28.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primary)) {
                    Column(Modifier.fillMaxWidth().padding(22.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text("同步任务", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onPrimary.copy(alpha = .76f))
                                Text(taskName, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimary)
                                Text(if (share.isBlank()) "配置远程位置以开始备份" else "${host}:${port}  ·  $share / $remoteRoot", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onPrimary.copy(alpha = .82f))
                            }
                            Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.onPrimary.copy(alpha = .14f)) {
                                Text(if (syncBusy) "进行中" else if (scan?.complete == true) "已扫描" else "待同步", Modifier.padding(horizontal = 11.dp, vertical = 7.dp), color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Surface(Modifier.weight(1f), shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.onPrimary.copy(alpha = .12f)) {
                                Column(Modifier.padding(14.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Icon(Icons.Filled.Folder, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onPrimary.copy(alpha = .75f))
                                        Text("来源目录", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimary.copy(alpha = .75f))
                                    }
                                    Text("${sources.size}", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimary)
                                }
                            }
                            Surface(Modifier.weight(1f), shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.onPrimary.copy(alpha = .12f)) {
                                Column(Modifier.padding(14.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Icon(Icons.Filled.Storage, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onPrimary.copy(alpha = .75f))
                                        Text("扫描文件", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimary.copy(alpha = .75f))
                                    }
                                    Text(scan?.fileCount?.toString() ?: "—", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimary)
                                }
                            }
                        }
                        Button(
                            onClick = {
                                if (sources.isEmpty()) onPickSource(null)
                                else onAction(MainAction.Scan)
                            },
                            enabled = uiState.canEdit,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.onPrimary, contentColor = MaterialTheme.colorScheme.primary)
                        ) {
                            Icon(if (sources.isEmpty()) Icons.Filled.Add else Icons.Filled.Sync, contentDescription = null)
                            androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp))
                            Text(if (sources.isEmpty()) "添加备份文件夹" else if (scan == null) "扫描文件夹" else "重新扫描", modifier = Modifier.padding(vertical = 5.dp), fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
            item {
                SectionTitle("备份来源", "${sources.size} 个文件夹 · 仅授予只读访问", Icons.Filled.Folder)
                Text("单向镜像：在 Android 设备上删除已备份文件后，下次确认同步时会移入服务器回收站。移除来源不会删除备份。", style = MaterialTheme.typography.bodySmall)
                Card(shape = RoundedCornerShape(22.dp), elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (sources.isEmpty()) Text("添加 DCIM、Pictures、Movies 或其他文件夹。来源内容只读，不会被修改。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        sources.forEachIndexed { index, source ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                                    Icon(Icons.Filled.Folder, contentDescription = null, modifier = Modifier.padding(10.dp).size(20.dp), tint = MaterialTheme.colorScheme.primary)
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(source.alias, fontWeight = FontWeight.SemiBold)
                                    Text("${source.label} → $remoteRoot/${source.alias}/", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    if (!source.hasReadPermission) {
                                        Text("需要重新授权", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                        TextButton(enabled = uiState.canEdit, onClick = { onPickSource(source.sourceId) }) { Text("重新授权原目录") }
                                    }
                                }
                                IconButton(enabled = uiState.canEdit, onClick = { onAction(MainAction.RemoveSource(source.sourceId)) }) {
                                    Icon(Icons.Filled.DeleteOutline, contentDescription = "移除 ${source.alias}", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            if (index != sources.lastIndex) HorizontalDivider()
                        }
                        OutlinedButton(enabled = uiState.canEdit, onClick = { onPickSource(null) }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
                            Icon(Icons.Filled.Add, contentDescription = null)
                            androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp))
                            Text("添加文件夹")
                        }
                    }
                }
            }
            item {
                SectionTitle("远程目标", "SMB 共享配置", Icons.Filled.Storage)
                Card(shape = RoundedCornerShape(22.dp), elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
                    Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                            Icon(Icons.Filled.Storage, contentDescription = null, modifier = Modifier.padding(12.dp).size(22.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(if (host.isBlank() || share.isBlank()) "尚未配置服务器" else "${host}:${port}  ·  $share / $remoteRoot", fontWeight = FontWeight.SemiBold)
                            Text(if (username.isBlank()) "连接凭据未设置" else "账号：$username", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(enabled = uiState.canEdit, onClick = { onAction(MainAction.ShowServerDialog) }) { Icon(Icons.Filled.Settings, contentDescription = "编辑连接设置") }
                    }
                }
            }
            if (scanning) item {
                Card(shape = RoundedCornerShape(18.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                    Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("正在读取来源", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSecondaryContainer)
                            Text(scanProgress, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                        }
                        TextButton(onClick = { onAction(MainAction.CancelOperation) }) { Text("取消") }
                    }
                }
            }
            syncStatus?.let { status ->
                item {
                    Card(shape = RoundedCornerShape(18.dp), colors = CardDefaults.cardColors(containerColor = if (syncBusy) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface)) {
                        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(if (syncBusy) "同步正在进行" else "最近状态", fontWeight = FontWeight.SemiBold)
                                Text(status, style = MaterialTheme.typography.bodySmall)
                            }
                            if (syncBusy) TextButton(onClick = { onAction(MainAction.CancelOperation) }) { Text("取消") }
                        }
                    }
                }
            }
            scan?.let { result ->
                item {
                    SectionTitle("本次扫描", when {
                        result.complete -> "扫描完整 · 可进行远端差异预览"
                        result.partialUploadAvailable -> "部分来源失败 · 可单独预览仅上传"
                        else -> "扫描不完整 · 无可用来源"
                    }, if (result.complete) Icons.Filled.CheckCircle else Icons.Filled.Warning)
                    Card(shape = RoundedCornerShape(22.dp), elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Metric("已发现文件", result.fileCount.toString())
                                Metric("遍历目录", result.visitedDirectories.toString())
                                Metric("扫描结果", if (result.complete) "完整" else "需检查")
                            }
                            val knownBytes = result.knownBytes
                            val unknownSizes = result.unknownSizes
                            val canPreview = result.complete || result.partialUploadAvailable
                            if (canPreview && uiState.editor == null) {
                                if (uiState.useSavedPassword) Text("🔒 已记住密码（本设备加密保存，留空即可连接）", style = MaterialTheme.typography.bodySmall)
                                PasswordField(password, uiState.canEdit, onAction,
                                    if (uiState.useSavedPassword) "输入密码可临时覆盖已保存密码" else "服务器密码")
                            }
                            Text("扫描只读取 Android 设备源文件。连接 SMB 时可能需要局域网权限，预览并确认后才会写入。", style = MaterialTheme.typography.bodySmall)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                OutlinedButton(enabled = uiState.canEdit && canPreview && share.isNotBlank() && host.isNotBlank(), modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp), onClick = {
                                    onAction(if (result.complete) MainAction.Preview else MainAction.PreviewPartialUpload)
                                }) { Text(if (result.complete) "远端差异预览" else "预览仅上传") }
                                Button(enabled = uiState.canEdit && preview != null, modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp), onClick = {
                                    onAction(MainAction.Execute)
                                }) { Text(if (preview?.partialUpload == true) "核对仅上传" else "查看并执行") }
                            }
                            previewOperations?.let { operations ->
                                HorizontalDivider()
                                Text("计划操作：${operations.size} 项", fontWeight = FontWeight.SemiBold)
                                preview.let { plan ->
                                    Text("新增 ${plan.additions} · 远端缺失补传 ${plan.missing} · 跳过 ${plan.skips}")
                                    Text("预计上传 ${formatBytes(plan.knownUploadBytes)}，另有 ${plan.unknownUploadSizes} 个大小未知（执行前需核实）")
                                    Text("冲突 ${plan.conflicts}（含更新受阻 ${plan.blockedUpdates}）· 移入回收站 ${plan.quarantineCount}")
                                    if (plan.conflicts > 0) Text("不会覆盖已有文件，本次不移入回收站。请核对冲突，解决后重新扫描预览。", color = MaterialTheme.colorScheme.error)
                                    if (plan.targetWillBeCreated && plan.additions + plan.missing > 0) Text("执行时创建目标目录：$remoteRoot")
                                    if (plan.partialUpload) {
                                        Text("仅上传完整来源的新增与缺失文件。不回收、不覆盖；结果不会计为完整成功。")
                                        plan.skippedSources.forEach { Text("跳过 $it", color = MaterialTheme.colorScheme.error) }
                                    } else Text("达到 ${plan.bulkDeleteThreshold} 个文件时需再次确认。本次${if (plan.requiresBulkDeleteConfirmation) "需要" else "无需"}二次确认。", style = MaterialTheme.typography.bodySmall)
                                }
                                Text("完整操作列表见下方", style = MaterialTheme.typography.bodySmall)
                            }
                            Text("扫描已知总大小：${formatBytes(knownBytes)} · 大小未知：$unknownSizes 个文件", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (result.errors.isNotEmpty()) Text("发现 ${result.errors.size} 个问题，详见下方。", color = MaterialTheme.colorScheme.error)
                            if (result.sample.isNotEmpty()) {
                                HorizontalDivider()
                                result.sample.forEach { file -> Text("${file.relativePath}  ·  ${file.size?.let(::formatBytes) ?: "大小未知"}", style = MaterialTheme.typography.bodySmall) }
                                if (result.fileCount > result.sample.size) Text("还有 ${result.fileCount - result.sample.size} 个文件", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
            scan?.errors?.let { errors ->
                items(errors.size) { Text("• ${errors[it]}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
            history?.recent?.firstOrNull()?.let { latest ->
                item {
                    SectionTitle("当前目标 · 最近运行结果", icon = Icons.Filled.History)
                    Text("上次完整成功：${history.lastSuccessFinished?.let(::displayTime) ?: "暂无完成时间"}")
                    RunCard(latest, uiState.canEdit, onAction)
                    if (latest.status != "SUCCESS" && sources.isNotEmpty()) {
                        TextButton(enabled = uiState.canEdit, onClick = { onAction(MainAction.Scan) }) { Text("重新扫描后预览重试") }
                    }
                    if (history.recent.size > 1) TextButton(onClick = { showHistory = !showHistory }) {
                        Text(if (showHistory) "收起历史" else "查看最近 ${history.recent.size} 次运行")
                    }
                }
                if (showHistory) items(history.recent.size - 1) { RunCard(history.recent[it + 1], uiState.canEdit, onAction) }
            }
            if (previewOperations == null && (sources.isNotEmpty() || host.isNotBlank())) item {
                TextButton(enabled = uiState.canEdit, onClick = { onAction(MainAction.RemoveTask) }) { Text("移除本地任务配置") }
            }
            previewOperations?.let { operations ->
                items(operations.size) { index ->
                    val operation = operations[index]
                    Text("${operation.action.displayName()} · ${operation.relativePath} · ${operation.reason}", style = MaterialTheme.typography.bodySmall)
                }
            }
            item {
                Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                    Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
                        Text("✓", color = MaterialTheme.colorScheme.secondary, fontWeight = FontWeight.Bold)
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("只读来源保护", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSecondaryContainer)
                            Text("Android 设备上的源文件不会被修改。已确认的远端删除会进入任务回收站。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                        }
                    }
                }
            }
        }
    }

    uiState.operationLog?.let { OperationLogDialog(it, onAction) }
    if (uiState.editor != null) ServerEditorDialog(uiState, onAction)
    if (uiState.sourceDraft != null || uiState.removing != null) SourceDialog(uiState, onAction)
    if (uiState.confirmation == Confirmation.REMOVE_TASK) {
        val dismiss = { if (uiState.idle) onAction(MainAction.DismissRemoveTask) }
        AlertDialog(onDismissRequest = dismiss, title = { Text("移除本地任务配置？") },
            text = { Text("将移除「$taskName」的服务器配置和 ${sources.size} 个来源的读取授权，不连接服务器，不改动两端文件。历史记录保留，重新添加来源不会接管旧备份。") },
            confirmButton = { Button(enabled = uiState.idle, onClick = { onAction(MainAction.ConfirmRemoveTask) }) { Text("移除配置") } },
            dismissButton = { TextButton(enabled = uiState.idle, onClick = dismiss) { Text("取消") } })
    } else if (uiState.confirmation != Confirmation.NONE && preview != null) {
        ExecutionConfirmationDialog(preview, uiState.confirmation, remoteRoot, onAction)
    }
    message?.let { text -> AlertDialog(onDismissRequest = { onAction(MainAction.ClearMessage) }, title = { Text("提示") }, text = { Text(text) }, confirmButton = { TextButton(onClick = { onAction(MainAction.ClearMessage) }) { Text("确定") } }) }
}

@Composable private fun SectionTitle(title: String, subtitle: String? = null, icon: androidx.compose.ui.graphics.vector.ImageVector? = null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
        if (icon != null) {
            Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                Icon(icon, contentDescription = null, modifier = Modifier.padding(8.dp).size(18.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable private fun Metric(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SourceDialog(state: MainUiState, onAction: (MainAction) -> Unit) {
    val draft = state.sourceDraft
    val dismiss = { if (state.idle) onAction(MainAction.DismissSource) }
    val title = when {
        draft == null -> "移除来源？"
        draft.reauthorizeId != null -> "重新授权原目录"
        else -> "确认来源映射"
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (draft == null) {
                    Text("只移除「${state.removing?.alias}」的配置和读取授权，保留本地与远端文件。重新添加将作为新来源，不接管旧文件。")
                } else {
                    Text("只读来源：${draft.label}")
                    OutlinedTextField(value = draft.alias, onValueChange = { onAction(MainAction.EditAlias(it)) },
                        enabled = state.idle && draft.reauthorizeId == null, singleLine = true, label = { Text("目录别名") })
                    Text("映射到：${state.settings.remoteRoot}/${draft.alias}/")
                    if (draft.reauthorizeId != null) Text("确认这是原来的目录。重新授权将沿用原来源的备份记录。")
                    Text("本地删除将在下次预览并确认后移入服务器回收站。保存后需重新扫描。")
                }
            }
        },
        confirmButton = { Button(enabled = state.idle, onClick = { onAction(MainAction.ConfirmSource) }) { Text(if (draft == null) "移除" else "确认") } },
        dismissButton = { TextButton(enabled = state.idle, onClick = dismiss) { Text("取消") } }
    )
}

@Composable
private fun PasswordField(password: String, enabled: Boolean, onAction: (MainAction) -> Unit, label: String = "服务器密码") {
    OutlinedTextField(
        value = password, enabled = enabled, singleLine = true,
        onValueChange = { onAction(MainAction.UpdatePassword(it)) },
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = PasswordVisualTransformation()
    )
}

private fun formatBytes(value: Long): String = when {
    value < 1024 -> "$value B"
    value < 1024 * 1024 -> "%.1f KB".format(value / 1024.0)
    value < 1024L * 1024 * 1024 -> "%.1f MB".format(value / (1024.0 * 1024))
    else -> "%.1f GB".format(value / (1024.0 * 1024 * 1024))
}

@Composable
private fun ServerEditorDialog(uiState: MainUiState, onAction: (MainAction) -> Unit) {
    val draft = uiState.editor ?: return
    val enabled = uiState.idle
    AlertDialog(
        onDismissRequest = { if (enabled) onAction(MainAction.DismissServerDialog) },
        title = { Text("服务器连接") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(enabled = enabled, value = draft.taskName, onValueChange = { onAction(MainAction.UpdateDraft(draft.copy(taskName = it))) }, label = { Text("任务名称") }, singleLine = true)
                OutlinedTextField(enabled = enabled, value = draft.host, onValueChange = { onAction(MainAction.UpdateDraft(draft.copy(host = it))) }, label = { Text("主机名或 IP") }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(enabled = enabled, value = draft.port, onValueChange = { onAction(MainAction.UpdateDraft(draft.copy(port = it.filter(Char::isDigit).take(5)))) }, label = { Text("端口") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(enabled = enabled, value = draft.share, onValueChange = { onAction(MainAction.UpdateDraft(draft.copy(share = it))) }, label = { Text("共享名") }, modifier = Modifier.weight(1f), singleLine = true)
                }
                OutlinedTextField(enabled = enabled, value = draft.remoteRoot, onValueChange = { onAction(MainAction.UpdateDraft(draft.copy(remoteRoot = it.replace('\\', '/')))) }, label = { Text("任务专属目标目录") }, singleLine = true)
                OutlinedTextField(enabled = enabled, value = draft.username, onValueChange = { onAction(MainAction.UpdateDraft(draft.copy(username = it))) }, label = { Text("账号") }, singleLine = true)
                OutlinedTextField(enabled = enabled, value = draft.domain, onValueChange = { onAction(MainAction.UpdateDraft(draft.copy(domain = it))) }, label = { Text("域（可选）") }, singleLine = true)
                PasswordField(uiState.password, enabled, onAction,
                    if (uiState.rememberPassword && draft.sameAccount(uiState.settings) && uiState.settings.hasSavedPassword) "输入新密码以更新（留空保留已保存密码）" else "服务器密码")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = uiState.rememberPassword,
                        enabled = enabled,
                        onCheckedChange = { onAction(MainAction.RememberPassword(it)) }
                    )
                    Column {
                        Text("记住密码")
                        Text("使用 Android Keystore 加密保存在此设备。取消勾选并保存可删除密码。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (uiState.rememberPassword && uiState.settings.hasSavedPassword && !draft.sameAccount(uiState.settings)) {
                    Text("服务器地址、端口、账号或域已更改；请输入新密码后保存，旧密码不会用于新配置。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                if (draft.host != uiState.settings.host || draft.port != uiState.settings.port || draft.share != uiState.settings.share || draft.remoteRoot != uiState.settings.remoteRoot) {
                    val old = uiState.settings
                    if (old.host.isNotBlank()) Text("原目标：${old.host}:${old.port} · ${old.share}/${old.remoteRoot}")
                    Text("新目标：${draft.host}:${draft.port} · ${draft.share}/${draft.remoteRoot}。保存后需重新扫描和预览。")
                }
                Text("连接 SMB 可能需要局域网权限。测试仅认证、读取目录并核对未完成操作，不写远端。未保存的密码在操作后清空。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                uiState.connectionStatus?.let { Text(it.message, style = MaterialTheme.typography.bodySmall, color = if (it.succeeded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = enabled, onClick = {
                onAction(MainAction.TestConnection)
            }) { Text(if (uiState.operation == Operation.TESTING) "测试中…" else "测试连接") }
            Button(enabled = enabled, onClick = { onAction(MainAction.SaveDraft) }) { Text("保存") }
        } },
        dismissButton = { TextButton(enabled = enabled, onClick = { onAction(MainAction.DismissServerDialog) }) { Text("取消") } }
    )
}

@Composable
private fun ExecutionConfirmationDialog(
    preview: SyncPreviewUiState,
    confirmation: Confirmation,
    remoteRoot: String,
    onAction: (MainAction) -> Unit
) {
    val confirmBulkDeletes = confirmation == Confirmation.BULK_DELETE
    AlertDialog(
        onDismissRequest = { onAction(MainAction.DismissExecutionConfirmation) },
        title = { Text(when (confirmation) {
            Confirmation.PARTIAL_UPLOAD -> "确认仅上传"
            Confirmation.BULK_DELETE -> "确认大量移入回收站"
            else -> "确认执行同步"
        }) },
        text = { Text(when {
            preview.requiresBulkDeleteConfirmation ->
                "计划将 ${preview.quarantineCount} 个文件移入回收站，已达到本次确认阈值（${preview.bulkDeleteThreshold} 个文件）。" +
                    if (confirmBulkDeletes) "确认执行此计划？" else "继续后还需再次确认。"
            else -> buildString {
                if (preview.targetWillBeCreated && preview.additions + preview.missing > 0) append("将创建目标目录：$remoteRoot。\n")
                append("上传 ${preview.additions + preview.missing} 个文件，跳过 ${preview.skips} 个，移入服务器回收站 ${preview.quarantineCount} 个。")
                if (preview.conflicts > 0) append("\n冲突 ${preview.conflicts} 项将保留原件，不能全部完成。")
                if (preview.partialUpload) {
                    append("\n不回收、不覆盖。结果不会计为完整成功。跳过来源：")
                    preview.skippedSources.forEach { append("\n• $it") }
                }
            }
        }, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { Button(onClick = {
            onAction(MainAction.ConfirmExecution)
        }) { Text(if (preview.requiresBulkDeleteConfirmation && !confirmBulkDeletes) "继续确认" else "确认并执行") } },
        dismissButton = { TextButton(onClick = { onAction(MainAction.DismissExecutionConfirmation) }) { Text("取消") } }
    )
}

private fun displayTime(millis: Long) = DateFormat.getDateTimeInstance().format(Date(millis))

@Composable
private fun RunCard(run: RunSummary, enabled: Boolean, onAction: (MainAction) -> Unit) {
    Card(shape = RoundedCornerShape(20.dp), elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
        Row(Modifier.fillMaxWidth().padding(18.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = RoundedCornerShape(14.dp), color = if (run.status == "SUCCESS") MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.errorContainer) {
                Text(if (run.status == "SUCCESS") "✓" else "!", Modifier.padding(horizontal = 14.dp, vertical = 11.dp), fontWeight = FontWeight.Bold)
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(runStatusName(run.status), fontWeight = FontWeight.SemiBold)
                Text("开始于 ${displayTime(run.started)}", style = MaterialTheme.typography.bodySmall)
                run.problemPath?.let { Text("首个异常或中止位置：$it", color = MaterialTheme.colorScheme.error) }
                Text(run.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(enabled = enabled, onClick = { onAction(MainAction.ShowOperations(run.id)) }) { Text("查看文件操作记录") }
            }
        }
    }
}

private fun PlannedAction.displayName() = when (this) {
    PlannedAction.UPLOAD -> "新增上传"
    PlannedAction.RESTORE_MISSING -> "远端缺失补传"
    PlannedAction.UPDATE_BLOCKED -> "更新受阻（冲突）"
    PlannedAction.SKIP -> "跳过"
    PlannedAction.QUARANTINE -> "移入回收站"
    PlannedAction.CONFLICT -> "冲突（保留远端原文件）"
}

private fun runStatusName(status: String) = when (status) {
    "SUCCESS" -> "同步成功"
    "PARTIAL" -> "部分完成"
    "CANCELLED" -> "已取消 · 已确认完成的文件保留"
    "INTERRUPTED" -> "上次同步中断 · 请重新预览以核对远端"
    "FAILED" -> "同步未完成 · 请排查原因后重新扫描"
    else -> "同步未全部完成"
}
