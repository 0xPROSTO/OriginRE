package zrx.zeroxware

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class ModuleUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED || intent.action == Intent.ACTION_BOOT_COMPLETED) {
            SettingsMigration.run(context)
            LsposedScopeSync.start(context)
            // vivo clears the predictive back property on boot; root calls stay off the main thread.
            val pending = goAsync()
            Thread {
                try { PredictiveBack.restore(context.applicationContext) } finally { pending.finish() }
            }.start()
        }
    }
}
