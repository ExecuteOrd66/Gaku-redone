package app.gaku.dictionary

import android.content.Context

/** Identifies the installed APK build; extracted assets are refreshed when it changes. */
object AssetStamp {
    fun of(context: Context): String {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION") val code = if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
        return "$code:${pi.lastUpdateTime}"
    }
}
