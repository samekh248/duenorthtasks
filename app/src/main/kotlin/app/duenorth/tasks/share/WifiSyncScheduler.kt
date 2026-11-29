package app.duenorth.tasks.share

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.duenorth.tasks.data.repo.AccountRepository
import app.duenorth.tasks.data.repo.RoomShareStore
import app.duenorth.tasks.provider.api.ProviderKind
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * When Wi-Fi sync runs (spec 013 FR-1307):
 *
 * - While Due North is on screen, the phone listens and looks the whole time.
 * - In the background, a WorkManager job wakes on the next quarter-hour slot, only on unmetered
 *   Wi-Fi with the battery not low, holds [WifiSync] for [WifiSlots.WINDOW_MS], and books the
 *   slot after. Every phone uses the same wall-clock slots, so two closed phones still meet.
 * - None of it is booked unless the phone is "this phone only" with a paired phone and a shared
 *   list, so everyone else pays nothing.
 */
@Singleton
class WifiSyncScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: RoomShareStore,
    private val accounts: AccountRepository,
    private val wifi: WifiSync
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Called once from the Application, on the main thread. */
    fun start() {
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) = wifi.hold()

                override fun onStop(owner: LifecycleOwner) = wifi.release()
            }
        )
        context.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = wifi.refresh()

                override fun onLost(network: Network) = wifi.refresh()
            }
        )
        scope.launch {
            combine(accounts.account, store.observePeers(), store.observeSharedLists()) { account, peers, lists ->
                account?.provider == ProviderKind.LOCAL && peers.isNotEmpty() && lists.any { !it.left }
            }.distinctUntilChanged().collect { on ->
                if (on) {
                    // Restart the chain at the next slot.
                    WorkManager.getInstance(context).cancelUniqueWork(SECOND)
                    book(FIRST, System.currentTimeMillis())
                    wifi.refresh()
                } else {
                    cancel()
                }
            }
        }
    }

    /** Books the next slot under [name] (the chain alternates two names, so a run never replaces itself). */
    fun book(name: String, nowMs: Long) {
        val other = if (name == FIRST) SECOND else FIRST
        val work = OneTimeWorkRequestBuilder<WifiSyncWorker>()
            .setInitialDelay(WifiSlots.delayToNext(nowMs), TimeUnit.MILLISECONDS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.UNMETERED)
                    .setRequiresBatteryNotLow(true)
                    .build()
            )
            .setInputData(workDataOf(KEY_NEXT to other))
            .build()
        val wm = WorkManager.getInstance(context)
        wm.enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, work)
    }

    private fun cancel() {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(FIRST)
        wm.cancelUniqueWork(SECOND)
    }

    companion object {
        const val FIRST = "wifi-sync-a"
        const val SECOND = "wifi-sync-b"
        internal const val KEY_NEXT = "next"
    }
}

/** One background window: listen and look for [WifiSlots.WINDOW_MS], then book the next slot. */
class WifiSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val entry = EntryPointAccessors.fromApplication(applicationContext, WifiSyncEntryPoint::class.java)
        if (!entry.wifiSync().worthRunning()) return Result.success()
        entry.wifiSync().window(WifiSlots.WINDOW_MS)
        val next = inputData.getString(WifiSyncScheduler.KEY_NEXT) ?: WifiSyncScheduler.FIRST
        entry.scheduler().book(next, System.currentTimeMillis())
        return Result.success()
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface WifiSyncEntryPoint {
    fun wifiSync(): WifiSync

    fun scheduler(): WifiSyncScheduler
}
