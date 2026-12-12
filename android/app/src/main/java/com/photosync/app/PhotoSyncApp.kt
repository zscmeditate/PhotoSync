package com.photosync.app

import android.app.Application
import com.photosync.app.di.AppContainer
import com.photosync.app.data.sync.SyncScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class PhotoSyncApp : Application() {

    /** 应用级作用域：界面销毁后仍需继续的同步等长任务使用。 */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.syncProgressNotifier.start()
        appScope.launch {
            // 上次进程被杀时中断的传输不会继续，退回队列，避免界面把陈旧任务显示成「进行中」
            container.syncEngine.recoverAbortedTasksIfIdle()
            SyncScheduler.reschedule(this@PhotoSyncApp)
            // 仅在用户开启「自动同步」时，进 App 才自动触发一次全量同步；
            // 关闭后只在用户手动点击同步按钮时执行。
            if (container.settingsRepository.getSyncPreferences().autoSyncEnabled) {
                SyncScheduler.enqueue(this@PhotoSyncApp)
            }
        }
        container.syncRealtimeClient.start()
    }
}
