package mirujam.mirusync

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import mirujam.mirusync.data.repository.AndroidSyncRepository
import mirujam.mirusync.domain.SyncRepository
import mirujam.mirusync.ui.MainViewModel

/** Process-scoped repository owner; ViewModels never close shared persistence resources. */
internal object SyncRepositoryProvider {
    @Volatile private var instance: SyncRepository? = null

    fun get(application: Application): SyncRepository = instance ?: synchronized(this) {
        instance ?: AndroidSyncRepository(application.applicationContext).also { instance = it }
    }
}

/** Application composition root for the screen ViewModel's data dependencies. */
internal class MainViewModelFactory(
    application: Application,
    private val repository: SyncRepository = SyncRepositoryProvider.get(application)
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(MainViewModel::class.java))
        return MainViewModel(repository) as T
    }
}
