package mirujam.mirusync

import android.content.Intent
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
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
private fun MiruSyncApp() {
    val context = LocalContext.current
    val factory = remember(context) { MainViewModelFactory(context.applicationContext as android.app.Application) }
    val viewModel: MainViewModel = viewModel(factory = factory)
    val uiState by viewModel.state.collectAsStateWithLifecycle()
    val sources = uiState.sources

    val treePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val label = uri.lastPathSegment?.substringAfterLast(':')?.ifBlank { "所选文件夹" } ?: "所选文件夹"
                val alias = label.replace(Regex("[^\\p{L}\\p{N}_-]"), "_").ifBlank { "来源${sources.size + 1}" }
                val overlapping = sources.any { existing ->
                    val existingDoc = runCatching { DocumentsContract.buildDocumentUriUsingTree(android.net.Uri.parse(existing.uri), DocumentsContract.getTreeDocumentId(android.net.Uri.parse(existing.uri))) }.getOrNull()
                    val selectedDoc = runCatching { DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri)) }.getOrNull()
                    existingDoc != null && selectedDoc != null && runCatching {
                        DocumentsContract.isChildDocument(context.contentResolver, existingDoc, selectedDoc) || DocumentsContract.isChildDocument(context.contentResolver, selectedDoc, existingDoc)
                    }.getOrDefault(false)
                }
                if (overlapping) viewModel.dispatch(MainAction.ShowMessage("所选目录与已有来源存在父子包含关系，不能重复映射"))
                else viewModel.dispatch(MainAction.AddSource(uri.toString(), alias, label))
            } catch (_: Exception) { viewModel.dispatch(MainAction.SourceGrantFailed) }
        }
    }

    MiruSyncScreen(
        uiState = uiState,
        onAction = viewModel::dispatch,
        onPickSource = { treePicker.launch(null) }
    )
}