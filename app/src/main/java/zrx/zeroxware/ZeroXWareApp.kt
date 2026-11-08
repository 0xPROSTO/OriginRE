package zrx.zeroxware

import android.app.Application

class ZeroXWareApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppLanguage.init(this)
        SettingsMigration.run(this)
        LsposedScopeSync.start(this)
        // Preserve preferences on updates. No implicit root writes or process kills.
    }
}
