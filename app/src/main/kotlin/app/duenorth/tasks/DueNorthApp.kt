package app.duenorth.tasks

import android.app.Application
import app.duenorth.tasks.badge.TodayBadge
import app.duenorth.tasks.share.WifiSyncScheduler
import app.duenorth.tasks.sync.SyncScheduler
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class DueNorthApp : Application() {
    @Inject lateinit var syncScheduler: SyncScheduler

    @Inject lateinit var todayBadge: TodayBadge

    @Inject lateinit var wifiSync: WifiSyncScheduler

    override fun onCreate() {
        super.onCreate()
        DebugTools.install()
        syncScheduler.start()
        todayBadge.start()
        wifiSync.start()
    }
}
