package mirujam.mirusync

import android.content.Intent
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import mirujam.mirusync.data.remote.SmbConfig
import mirujam.mirusync.ui.MainAction
import mirujam.mirusync.ui.MainViewModel
import mirujam.mirusync.ui.theme.MiruSyncTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { MiruSyncTheme { MiruSyncApp() } }
    }
}

@Composable
private fun MiruSyncApp(viewModel: MainViewModel = viewModel()) {
    val context = LocalContext.current
    val uiState by viewModel.state.collectAsStateWithLifecycle()
    val sources = uiState.sources
    val draft = uiState.draft
    val taskName = draft.taskName
    val host = draft.host
    val port = draft.port
    val share = draft.share
    val remoteRoot = draft.remoteRoot
    val username = draft.username
    val domain = draft.domain
    val password = draft.password
    val scan = uiState.scan
    val scanning = uiState.scanning
    val scanProgress = uiState.scanProgress
    val showServer = uiState.serverDialogVisible
    val message = uiState.message
    val connectionChecking = uiState.connectionChecking
    val connectionStatus = uiState.connectionStatus
    val preview = uiState.preview
    val previewOperations = uiState.previewOperations
    val confirmBulkDeletes = uiState.confirmBulkDeletes
    val syncBusy = uiState.syncBusy
    val syncStatus = uiState.syncStatus
    val lastRun = uiState.lastRun
    val confirmDeletes = uiState.confirmDeletes

    val treePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val label = uri.lastPathSegment?.substringAfterLast(':')?.ifBlank { "所选文件夹" } ?: "所选文件夹"
                val alias = label.replace(Regex("[^\\p{L}\\p{N}_-]"), "_").ifBlank { "来源${sources.size + 1}" }
                val overlapping = sources.any { existing ->
                    val existingDoc = runCatching { DocumentsContract.buildDocumentUriUsingTree(existing.uri, DocumentsContract.getTreeDocumentId(existing.uri)) }.getOrNull()
                    val selectedDoc = runCatching { DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri)) }.getOrNull()
                    existingDoc != null && selectedDoc != null && runCatching {
                        DocumentsContract.isChildDocument(context.contentResolver, existingDoc, selectedDoc) || DocumentsContract.isChildDocument(context.contentResolver, selectedDoc, existingDoc)
                    }.getOrDefault(false)
                }
                if (overlapping) viewModel.dispatch(MainAction.ShowMessage("所选目录与已有来源存在父子包含关系，不能重复映射"))
                else viewModel.dispatch(MainAction.AddSource(uri, alias, label))
            } catch (_: Exception) { viewModel.dispatch(MainAction.SourceGrantFailed) }
        }
    }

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
                    IconButton(onClick = { viewModel.dispatch(MainAction.ShowServerDialog) }) {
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
                                    Text(scan?.files?.size?.toString() ?: "—", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimary)
                                }
                            }
                        }
                        Button(
                            onClick = {
                                if (sources.isEmpty()) treePicker.launch(null)
                                else viewModel.dispatch(MainAction.Scan)
                            },
                            enabled = !scanning && !syncBusy,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.onPrimary, contentColor = MaterialTheme.colorScheme.primary)
                        ) {
                            Icon(if (sources.isEmpty()) Icons.Filled.Add else Icons.Filled.Sync, contentDescription = null)
                            androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp))
                            Text(if (sources.isEmpty()) "添加备份文件夹" else if (scan == null) "扫描并预览" else "重新扫描", modifier = Modifier.padding(vertical = 5.dp), fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
            item {
                SectionTitle("备份来源", "${sources.size} 个文件夹 · 仅授予只读访问", Icons.Filled.Folder)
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
                                    Text(source.label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                IconButton(onClick = { viewModel.dispatch(MainAction.RemoveSource(source.uri)) }) {
                                    Icon(Icons.Filled.DeleteOutline, contentDescription = "移除 ${source.alias}", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            if (index != sources.lastIndex) HorizontalDivider()
                        }
                        OutlinedButton(onClick = { treePicker.launch(null) }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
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
                        IconButton(onClick = { viewModel.dispatch(MainAction.ShowServerDialog) }) { Icon(Icons.Filled.Settings, contentDescription = "编辑连接设置") }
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
                        TextButton(onClick = { viewModel.dispatch(MainAction.CancelScan) }) { Text("取消") }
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
                            if (syncBusy) TextButton(onClick = { viewModel.dispatch(MainAction.CancelSync) }) { Text("取消") }
                        }
                    }
                }
            }
            scan?.let { result ->
                item {
                    SectionTitle("本次扫描", if (result.complete) "扫描完整 · 可进行远端差异预览" else "扫描不完整 · 已阻止删除推断", if (result.complete) Icons.Filled.CheckCircle else Icons.Filled.Warning)
                    Card(shape = RoundedCornerShape(22.dp), elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Metric("已发现文件", result.files.size.toString())
                                Metric("遍历目录", result.visitedDirectories.toString())
                                Metric("扫描结果", if (result.complete) "完整" else "需检查")
                            }
                            val knownBytes = result.files.mapNotNull { it.size }.sum()
                            val unknownSizes = result.files.count { it.size == null }
                            Text("扫描只读取 Android 设备源文件。远端差异需要先预览，确认后才会执行。", style = MaterialTheme.typography.bodySmall)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                OutlinedButton(enabled = !syncBusy && share.isNotBlank() && host.isNotBlank(), modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp), onClick = {
                                    if (password.isBlank()) { viewModel.dispatch(MainAction.ShowMessage("请输入服务器密码后再预览远端差异")); return@OutlinedButton }
                                    viewModel.dispatch(MainAction.Preview(smbConfig(host, port, share, username, domain, password, remoteRoot), taskKey(host, port, share, remoteRoot)))
                                }) { Text("远端差异预览") }
                                Button(enabled = !syncBusy && previewOperations != null, modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp), onClick = {
                                    if (password.isBlank()) viewModel.dispatch(MainAction.ShowMessage("请输入服务器密码后再执行同步"))
                                    else viewModel.dispatch(MainAction.Execute(smbConfig(host, port, share, username, domain, password, remoteRoot), taskKey(host, port, share, remoteRoot)))
                                }) { Text("查看并执行") }
                            }
                            syncStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                            previewOperations?.let { operations ->
                                HorizontalDivider()
                                Text("计划操作：${operations.size} 项", fontWeight = FontWeight.SemiBold)
                                preview?.let { plan ->
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Metric("移入回收站", plan.quarantineCount.toString())
                                        Metric("其他操作", (operations.size - plan.quarantineCount).coerceAtLeast(0).toString())
                                        Metric("额外确认", if (plan.requiresBulkDeleteConfirmation) "需要" else "无需")
                                    }
                                }
                                operations.take(12).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                                if (operations.size > 12) Text("还有 ${operations.size - 12} 项", style = MaterialTheme.typography.bodySmall)
                            }
                            Text("已知总大小：${formatBytes(knownBytes)} · 大小未知：$unknownSizes 个文件", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (result.errors.isNotEmpty()) result.errors.take(4).forEach { Text("• $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                            if (result.files.isNotEmpty()) {
                                HorizontalDivider()
                                result.files.take(8).forEach { file -> Text("${file.relativePath}  ·  ${file.size?.let(::formatBytes) ?: "大小未知"}", style = MaterialTheme.typography.bodySmall) }
                                if (result.files.size > 8) Text("还有 ${result.files.size - 8} 个文件", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
            lastRun?.let { run ->
                item {
                    SectionTitle("最近运行结果", icon = Icons.Filled.History)
                    Card(shape = RoundedCornerShape(20.dp), elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
                        Row(Modifier.fillMaxWidth().padding(18.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Surface(shape = RoundedCornerShape(14.dp), color = if (run.first == "SUCCESS") MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.errorContainer) {
                                Text(if (run.first == "SUCCESS") "✓" else "!", Modifier.padding(horizontal = 14.dp, vertical = 11.dp), fontWeight = FontWeight.Bold)
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(if (run.first == "SUCCESS") "同步成功" else "${run.first} · 未全部完成", fontWeight = FontWeight.SemiBold)
                                Text(run.second, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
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

    if (showServer) AlertDialog(
        onDismissRequest = { viewModel.dispatch(MainAction.DismissServerDialog) },
        title = { Text("服务器连接") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = draft.taskName, onValueChange = { viewModel.dispatch(MainAction.UpdateDraft(draft.copy(taskName = it))) }, label = { Text("任务名称") }, singleLine = true)
                OutlinedTextField(value = draft.host, onValueChange = { viewModel.dispatch(MainAction.UpdateDraft(draft.copy(host = it))) }, label = { Text("主机名或 IP") }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = draft.port, onValueChange = { viewModel.dispatch(MainAction.UpdateDraft(draft.copy(port = it.filter(Char::isDigit).take(5)))) }, label = { Text("端口") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = draft.share, onValueChange = { viewModel.dispatch(MainAction.UpdateDraft(draft.copy(share = it))) }, label = { Text("共享名") }, modifier = Modifier.weight(1f), singleLine = true)
                }
                OutlinedTextField(value = draft.remoteRoot, onValueChange = { viewModel.dispatch(MainAction.UpdateDraft(draft.copy(remoteRoot = it.trim('/').replace('\\', '/')))) }, label = { Text("任务专属目标目录") }, singleLine = true)
                OutlinedTextField(value = draft.username, onValueChange = { viewModel.dispatch(MainAction.UpdateDraft(draft.copy(username = it))) }, label = { Text("账号") }, singleLine = true)
                OutlinedTextField(value = draft.domain, onValueChange = { viewModel.dispatch(MainAction.UpdateDraft(draft.copy(domain = it))) }, label = { Text("域（可选）") }, singleLine = true)
                OutlinedTextField(value = draft.password, onValueChange = { viewModel.dispatch(MainAction.UpdateDraft(draft.copy(password = it))) }, label = { Text("密码（仅本次运行内存保留）") }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
                Text("连接测试仅认证并读取目标目录，不会写入远端。密码只用于本次连接。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                connectionStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = if (it.startsWith("连接成功")) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = !connectionChecking, onClick = {
                viewModel.dispatch(MainAction.TestConnection)
            }) { Text(if (connectionChecking) "测试中…" else "测试连接") }
            Button(onClick = { viewModel.dispatch(MainAction.SaveDraft) }) { Text("保存") }
        } },
        dismissButton = { TextButton(onClick = { viewModel.dispatch(MainAction.DismissServerDialog) }) { Text("取消") } }
    )
    if (confirmDeletes) AlertDialog(
        onDismissRequest = { viewModel.dispatch(MainAction.DismissExecutionConfirmation) },
        title = { Text(if (confirmBulkDeletes) "确认大量移入回收站" else "确认执行同步") },
        text = { Text(when {
            preview?.requiresBulkDeleteConfirmation == true && !confirmBulkDeletes -> "本次计划将移入回收站 ${preview.quarantineCount} 个文件，达到大量删除保护阈值。继续后还需再次确认。"
            preview?.targetWillBeCreated == true -> "任务目标目录当前不存在。执行时会在此 SMB 共享内创建目录：$remoteRoot，并按预览计划上传。"
            else -> "将按预览计划上传文件。计划中的本地删除项会移动到服务器任务回收站；远端其他文件不会删除。"
        }) },
        confirmButton = { Button(enabled = !syncBusy, onClick = {
            viewModel.dispatch(MainAction.ConfirmExecution)
        }) { Text(if (preview?.requiresBulkDeleteConfirmation == true && !confirmBulkDeletes) "继续确认" else "确认并执行") } },
        dismissButton = { TextButton(onClick = { viewModel.dispatch(MainAction.DismissExecutionConfirmation) }) { Text("取消") } }
    )
    message?.let { text -> AlertDialog(onDismissRequest = { viewModel.dispatch(MainAction.ClearMessage) }, title = { Text("提示") }, text = { Text(text) }, confirmButton = { TextButton(onClick = { viewModel.dispatch(MainAction.ClearMessage) }) { Text("确定") } }) }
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

private fun taskKey(host: String, port: String, share: String, root: String): String = "${host.trim().lowercase()}:${port.toIntOrNull() ?: 445}/${share.trim().lowercase()}/${root.trim().replace('\\', '/').trim('/')}"

private fun smbConfig(host: String, port: String, share: String, username: String, domain: String, password: String, root: String) =
    SmbConfig(host.trim(), port.toIntOrNull() ?: 445, share.trim(), username, domain, password.toCharArray(), root.trim())

private fun formatBytes(value: Long): String = when {
    value < 1024 -> "$value B"
    value < 1024 * 1024 -> "%.1f KB".format(value / 1024.0)
    value < 1024L * 1024 * 1024 -> "%.1f MB".format(value / (1024.0 * 1024))
    else -> "%.1f GB".format(value / (1024.0 * 1024 * 1024))
}
