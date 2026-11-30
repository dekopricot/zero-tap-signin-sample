package io.github.dekopricot.zerotap.ui

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.lang.ref.WeakReference

/**
 * 前面の Activity を弱参照で持つ（Credential Manager の呼び出し用。リークさせない）。
 * track: 追跡する Activity。アプリ自身の Activity だけにする。Android 13 以下では Credential Manager が
 * Play 開発者サービス経由で動き、同じプロセスに透明な補助 Activity（HiddenActivity）を出すので、それを拾わないため。
 */
class ForegroundActivity(private val track: (Activity) -> Boolean = { true }) : Application.ActivityLifecycleCallbacks {
    @Volatile private var ref: WeakReference<Activity>? = null

    fun get(): Activity? = ref?.get()?.takeUnless { it.isFinishing || it.isDestroyed }

    // onCreate の時点で登録する（MainActivity.onCreate から始める起動時サインインで使うため）
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) { set(activity) }
    override fun onActivityStarted(activity: Activity) { set(activity) }
    override fun onActivityResumed(activity: Activity) { set(activity) }

    private fun set(activity: Activity) {
        if (track(activity)) ref = WeakReference(activity)
    }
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
