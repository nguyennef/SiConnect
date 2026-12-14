package com.siconnect.receiver.util

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import java.net.URLEncoder
import java.text.Normalizer

/**
 * Launches installed TV apps (YouTube, TV360, VTV Go, FPT Play, Netflix, Coc Coc, etc.)
 * or opens YouTube search directly on the Android TV Box when requested by voice from SiConnect.
 */
object TvAppLauncher {
    private const val TAG = "TvAppLauncher"

    private val YOUTUBE_PACKAGES = listOf(
        "com.google.android.youtube.tv",
        "com.teamsmart.videomanager.tv",
        "com.liskovsoft.smarttubetv",
        "com.liskovsoft.smarttubetv.beta",
        "com.google.android.youtube"
    )

    private val KNOWN_APP_PACKAGES = mapOf(
        "youtube" to YOUTUBE_PACKAGES,
        "tv360" to listOf("com.viettel.tv360.tv", "com.viettel.tv360", "vn.viettel.tv360"),
        "vtv go" to listOf("com.vtv.vtvgo.tv", "vn.vtv.vtvgo", "com.vtv.vtvgo"),
        "vtvgo" to listOf("com.vtv.vtvgo.tv", "vn.vtv.vtvgo", "com.vtv.vtvgo"),
        "fpt play" to listOf("com.fptplay.activity", "com.fptplay.tv", "fpt.fptplay"),
        "fptplay" to listOf("com.fptplay.activity", "com.fptplay.tv"),
        "netflix" to listOf("com.netflix.ninja", "com.netflix.mediaclient"),
        "coc coc" to listOf("com.coccoc.trinhduyet_tv", "com.coccoc.trinhduyet"),
        "mytv" to listOf("vn.vnpt.mytv", "com.vnpt.mytv.tv"),
        "vieon" to listOf("com.vieon.tv", "com.vieon.app"),
        "k+" to listOf("com.kplus.tv", "com.kplus.android")
    )

    fun openYouTube(context: Context, searchQuery: String?): Boolean {
        val pm = context.packageManager
        val cleanQuery = searchQuery?.trim().orEmpty()

        if (cleanQuery.isEmpty()) {
            for (pkg in YOUTUBE_PACKAGES) {
                val launch = getTvOrStandardLaunchIntent(context, pkg)
                if (launch != null) {
                    return startSafely(context, launch)
                }
            }
            val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com"))
            return startSafely(context, webIntent)
        }

        // 1. Prefer official Android TV ACTION_SEARCH intent on YouTube TV / SmartTube
        for (pkg in YOUTUBE_PACKAGES) {
            if (isPackageInstalled(context, pkg)) {
                val searchIntent = Intent(Intent.ACTION_SEARCH).apply {
                    setPackage(pkg)
                    putExtra(SearchManager.QUERY, cleanQuery)
                }
                if (searchIntent.resolveActivity(pm) != null && startSafely(context, searchIntent)) {
                    return true
                }
            }
        }

        // 2. Fallback: ACTION_VIEW search URL targeted to installed YouTube package
        val encoded = URLEncoder.encode(cleanQuery, "UTF-8")
        val uri = Uri.parse("https://www.youtube.com/results?search_query=$encoded")
        for (pkg in YOUTUBE_PACKAGES) {
            if (isPackageInstalled(context, pkg)) {
                val targeted = Intent(Intent.ACTION_VIEW, uri).apply {
                    setPackage(pkg)
                }
                if (targeted.resolveActivity(pm) != null && startSafely(context, targeted)) {
                    return true
                }
            }
        }

        // 3. Generic ACTION_VIEW fallback
        return startSafely(context, Intent(Intent.ACTION_VIEW, uri))
    }

    fun launchAppByName(context: Context, keyword: String): Boolean {
        val normKey = normalize(keyword)
        if (normKey.isBlank()) return false

        // 1. Check known packages first
        for ((alias, packages) in KNOWN_APP_PACKAGES) {
            if (normKey == alias || normKey.contains(alias)) {
                for (pkg in packages) {
                    val intent = getTvOrStandardLaunchIntent(context, pkg)
                    if (intent != null && startSafely(context, intent)) {
                        return true
                    }
                }
            }
        }

        // 2. Dynamically scan installed Android TV (Leanback) & standard launcher apps
        val pm = context.packageManager
        val launcherIntents = listOf(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        )
        for (queryIntent in launcherIntents) {
            val activities = try {
                pm.queryIntentActivities(queryIntent, 0)
            } catch (_: Exception) {
                emptyList()
            }
            for (ri in activities) {
                val label = normalize(ri.loadLabel(pm)?.toString().orEmpty())
                val pkg = ri.activityInfo?.packageName?.lowercase().orEmpty()
                if (label.contains(normKey) || pkg.contains(normKey.replace(" ", ""))) {
                    val launch = getTvOrStandardLaunchIntent(context, ri.activityInfo.packageName)
                    if (launch != null && startSafely(context, launch)) {
                        return true
                    }
                }
            }
        }
        return false
    }

    private fun getTvOrStandardLaunchIntent(context: Context, packageName: String): Intent? {
        val pm = context.packageManager
        return pm.getLeanbackLaunchIntentForPackage(packageName)
            ?: pm.getLaunchIntentForPackage(packageName)
    }

    private fun isPackageInstalled(context: Context, packageName: String): Boolean {
        return try {
            context.packageManager.getPackageInfo(packageName, 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun startSafely(context: Context, intent: Intent): Boolean {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to launch TV intent: ${e.message}")
            false
        }
    }

    private fun normalize(input: String): String {
        val nfd = Normalizer.normalize(input, Normalizer.Form.NFD)
        return nfd.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace('đ', 'd')
            .replace('Đ', 'D')
            .lowercase()
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
