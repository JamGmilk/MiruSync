package mirujam.mirusync.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun OperationLogDialog(log: OperationLog, onAction: (MainAction) -> Unit) {
    val close = { onAction(MainAction.CloseOperations) }
    val page = log.result
    AlertDialog(
        onDismissRequest = close,
        title = { Text("文件操作 · 第 ${log.page + 1} 页") },
        text = {
            key(log.run.id, log.page) {
                LazyColumn(Modifier.fillMaxWidth()) {
                    item {
                        Text("按记录时间倒序显示本地日志，不连接服务器。暂存或回收路径是计划位置，不代表文件仍存在。")
                    }
                    when {
                        log.failed -> item {
                            Text("无法读取记录，请检查本地存储。")
                            TextButton(onClick = { onAction(MainAction.RetryPage) }) { Text("重试读取") }
                        }
                        page == null -> item { Text("正在读取…") }
                        page.entries.isEmpty() -> item { Text("没有文件操作记录。跳过项及写入前的失败不一定有记录。") }
                        else -> items(page.entries.size) { index ->
                            val entry = page.entries[index]
                            val move = entry.stagingPath.startsWith(".mirusync-trash/")
                            HorizontalDivider()
                            Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text((if (move) "回收" else "上传") + " · " + phaseName(entry.phase), style = MaterialTheme.typography.titleSmall)
                                Text(entry.path)
                                Text((if (move) "回收路径：" else "暂存路径：") + entry.stagingPath, style = MaterialTheme.typography.bodySmall)
                                entry.observation?.let { Text("上次对账：${observationName(it)}") }
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            if (log.page > 0) TextButton(enabled = page != null || log.failed, onClick = { onAction(MainAction.PreviousPage) }) { Text("上一页") }
        },
        confirmButton = {
            if (page?.hasNext == true) TextButton(onClick = { onAction(MainAction.NextPage) }) { Text("下一页") }
            TextButton(onClick = close) { Text("关闭") }
        }
    )
}

private fun phaseName(phase: String) = when (phase) {
    "TEMP_UPLOAD" -> "暂存未确认"
    "VERIFIED" -> "已校验，尚未发布"
    "PUBLISH_INTENT" -> "发布结果待核对"
    "MOVE_INTENT" -> "移动结果待核对"
    "COMMITTED" -> "已完成并记账"
    "NOT_APPLIED" -> "未记为完成，可重新预览"
    else -> "未知状态"
}

private fun observationName(observation: String) = when (observation) {
    "NO_RENAME_INTENT" -> "未记录发布意图"
    "FORMAL_ABSENT" -> "正式路径不存在"
    "ORIGINAL_PRESENT_TRASH_ABSENT" -> "原件匹配，回收路径不存在"
    "FORMAL_MATCHES" -> "正式文件摘要相符，归属未确认"
    "FORMAL_DIFFERS" -> "正式文件与记录不符"
    "TRASH_PRESENT" -> "回收路径已占用，移动结果不明"
    "MOVE_UNCLEAR" -> "无法确认原件与回收状态"
    else -> "未知结果"
}
