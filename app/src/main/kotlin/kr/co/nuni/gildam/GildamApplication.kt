package kr.co.nuni.gildam

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import dagger.hilt.android.HiltAndroidApp
import kr.co.nuni.gildam.data.diagnostics.ExitLogStore
import kr.co.nuni.gildam.data.diagnostics.RuntimeDiagnostics
import javax.inject.Inject

@HiltAndroidApp
class GildamApplication : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var exitLogStore: ExitLogStore

    override fun onCreate() {
        super.onCreate()
        // 앱 종료 기록(원인 확인용): 직전 세션 진단 스냅샷 로드 + 크래시 스택 저장 + 지난 종료 이유 기록
        exitLogStore.initDiagnostics()
        exitLogStore.installCrashHandler()
        registerLifecycleDiagnostics()
        Thread({ exitLogStore.recordHistoricalExits() }, "exit-log").start()
    }

    private fun registerLifecycleDiagnostics() {
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var startedActivities = 0
            override fun onActivityCreated(a: Activity, savedInstanceState: Bundle?) {
                RuntimeDiagnostics.recordEvent("${a.javaClass.simpleName}:CREATED")
            }
            override fun onActivityStarted(a: Activity) {
                startedActivities++
                if (startedActivities == 1) RuntimeDiagnostics.recordForegroundTransition(true)
            }
            override fun onActivityResumed(a: Activity) {
                RuntimeDiagnostics.recordEvent("${a.javaClass.simpleName}:RESUMED")
            }
            override fun onActivityPaused(a: Activity) = Unit
            override fun onActivityStopped(a: Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                if (startedActivities == 0) RuntimeDiagnostics.recordForegroundTransition(false)
            }
            override fun onActivitySaveInstanceState(a: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) {
                RuntimeDiagnostics.recordEvent("${a.javaClass.simpleName}:DESTROYED")
            }
        })
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()
}
