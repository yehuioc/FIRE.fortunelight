package local.fortunelight.mobile

import android.app.Application
import android.os.UserManager

class FortuneApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Notices.channels(this)
        ReminderScheduler.catchUp(this)
        ReminderScheduler.schedule(this)
        if (!getSystemService(UserManager::class.java).isUserUnlocked) return
        SyncScheduler.restore(this)
    }
}
