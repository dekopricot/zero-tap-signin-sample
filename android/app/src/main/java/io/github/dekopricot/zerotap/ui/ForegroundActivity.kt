package io.github.dekopricot.zerotap.ui

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.lang.ref.WeakReference

/** 前面の Activity を弱参照で持つ（Credential Manager の呼び出し用。リークさせない）。 */
class ForegroundActivity : Application.ActivityLifecycleCallbacks {
    @Volatile private var ref: WeakReference<Activity>? = null

    fun get(): Activity? = ref?.get()?.takeUnless { it.isFinishing || it.isDestroyed }

    // onCreate の時点で登録する（MainActivity.onCreate から始める起動時サインインで使うため）
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) { ref = WeakReference(activity) }
    override fun onActivityStarted(activity: Activity) { ref = WeakReference(activity) }
    override fun onActivityResumed(activity: Activity) { ref = WeakReference(activity) }
    override fun onActivityPaused(activity: Activity) {}
    /** 背景に回った Activity から Credential Manager の UI を出さない。 */
    override fun onActivityStopped(activity: Activity) {
        if (ref?.get() === activity) ref = null
    }
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {
        if (ref?.get() === activity) ref = null
    }
}
