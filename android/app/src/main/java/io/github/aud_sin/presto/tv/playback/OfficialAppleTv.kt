package io.github.aud_sin.presto.tv.playback

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import okhttp3.HttpUrl

internal enum class AppleTvDispatch { REQUESTED, UNAVAILABLE, FAILED }

internal class OfficialAppleTv(
    private val canHandle: (String, HttpUrl) -> Boolean,
    private val start: (String, HttpUrl) -> Unit,
) {
    fun isAvailable(url: HttpUrl): Boolean = resolve(url) != null

    fun dispatch(url: HttpUrl): AppleTvDispatch {
        val target = resolve(url) ?: return AppleTvDispatch.UNAVAILABLE
        return try {
            start(target, url)
            AppleTvDispatch.REQUESTED
        } catch (_: ActivityNotFoundException) {
            AppleTvDispatch.UNAVAILABLE
        } catch (_: RuntimeException) {
            AppleTvDispatch.FAILED
        }
    }

    private fun resolve(url: HttpUrl): String? = try {
        packages.firstOrNull { canHandle(it, url) }
    } catch (_: RuntimeException) {
        null
    }

    companion object {
        // Apple publishes separate Sony and general Android TV listings on Google Play.
        private val packages = listOf("com.apple.atve.sony.appletv", "com.apple.atve.androidtv.appletv")

        fun forActivity(activity: Activity) = OfficialAppleTv(
            canHandle = { target, url ->
                val handler = activity.packageManager.resolveActivity(webIntent(target, url), PackageManager.MATCH_DEFAULT_ONLY)
                val component = handler?.activityInfo
                component?.packageName == target && component.exported && component.enabled &&
                    component.applicationInfo.enabled
            },
            start = { target, url -> activity.startActivity(webIntent(target, url)) },
        )

        private fun webIntent(target: String, url: HttpUrl) = Intent(Intent.ACTION_VIEW, Uri.parse(url.toString())).apply {
            setPackage(target)
            addCategory(Intent.CATEGORY_BROWSABLE)
            if (Build.VERSION.SDK_INT >= 30) {
                addFlags(Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER or Intent.FLAG_ACTIVITY_REQUIRE_DEFAULT)
            }
        }
    }
}
