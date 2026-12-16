package mirujam.mirusync

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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
import mirujam.mirusync.ui.MiruSyncScreen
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
    val treePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val label = uri?.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':').orEmpty()
        viewModel.dispatch(MainAction.SourcePicked(uri?.toString(), label))
    }

    val localNetwork = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        viewModel.dispatch(MainAction.NetworkPermissionResult(granted))
    }

    MiruSyncScreen(
        uiState = uiState,
        onAction = { action ->
            val needsNetwork = action == MainAction.TestConnection || action == MainAction.Preview ||
                action == MainAction.PreviewPartialUpload || action == MainAction.Execute || action == MainAction.ConfirmExecution
            if (needsNetwork && Build.VERSION.SDK_INT >= 37 &&
                context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
                viewModel.dispatch(MainAction.NetworkPermissionRequired)
                localNetwork.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            } else viewModel.dispatch(action)
        },
        onPickSource = { sourceId ->
            viewModel.dispatch(MainAction.PickSource(sourceId))
            treePicker.launch(null)
        }
    )
}
