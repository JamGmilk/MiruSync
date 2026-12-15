package mirujam.mirusync

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import mirujam.mirusync.data.repository.AndroidSyncRepository
import mirujam.mirusync.ui.MainViewModel

/** Application composition root for the screen ViewModel's data dependencies. */
internal class MainViewModelFactory(
    application: Application,
    private val repository: mirujam.mirusync.data.repository.SyncRepository = AndroidSyncRepository(application)
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(MainViewModel::class.java))
        return MainViewModel(repository) as T
    }
}
