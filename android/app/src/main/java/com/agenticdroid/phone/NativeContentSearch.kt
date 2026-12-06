package com.agenticdroid.phone

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.MediaStore
import org.json.JSONObject

internal object NativeContentSearch {
    val actions = setOf("search_content", "play_audio", "play_video")

    fun open(context: Context, action: String, packageName: String, query: String, canLaunch: () -> Boolean): JSONObject {
        if (action !in actions || !validQuery(query)) return result(false, "invalid_content_query")
        val intentActions = when (action) {
            "play_audio" -> listOf(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            "play_video" -> listOf(MediaStore.INTENT_ACTION_VIDEO_PLAY_FROM_SEARCH)
            else -> listOf(MediaStore.INTENT_ACTION_MEDIA_SEARCH, Intent.ACTION_SEARCH, Intent.ACTION_WEB_SEARCH)
        }
        val manager = context.packageManager
        if (BankAppPolicy.isBankApp(manager, packageName)) return result(false, BankAppPolicy.REASON)
        val flags = PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
        val stores = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MARKET)
        val isStore = action == "search_content" && manager.queryIntentActivities(stores, PackageManager.ResolveInfoFlags.of(0))
            .any { it.activityInfo.packageName == packageName }
        val candidates = intentActions.map { Intent(it).putExtra(SearchManager.QUERY, query.trim()) }
        val storeSearch = android.net.Uri.parse("market://search").buildUpon().appendQueryParameter("q", query.trim()).build()
        for (candidate in (if (isStore) listOf(Intent(Intent.ACTION_VIEW, storeSearch)) + candidates else candidates)) {
            val intent = candidate.setPackage(packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (action == "play_audio") {
                intent.putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            }
            val target = manager.resolveActivity(intent, flags)?.activityInfo
                ?: manager.queryIntentActivities(intent, flags).singleOrNull()?.activityInfo
            if (target?.packageName != packageName || !target.exported || !target.enabled ||
                target.permission?.let { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED } == true
            ) continue
            val explicit = intent.setClassName(packageName, target.name)
            if (BankAppPolicy.isBlockedIntent(manager, explicit)) return result(false, BankAppPolicy.REASON)
            if (!canLaunch()) return result(false, "cancelled")
            try {
                context.startActivity(explicit)
                return result(true, "content_route_requested").apply {
                    if (isStore) put("installationControlledByStore", true)
                }
            } catch (_: ActivityNotFoundException) {
                continue
            } catch (_: SecurityException) {
                continue
            }
        }
        return result(false, "content_route_unavailable")
    }

    internal fun validQuery(query: String): Boolean =
        query.isNotBlank() && query.length <= 240 && !hasHiddenControls(query, allowMultiline = false)

    private fun result(ok: Boolean, reason: String) = JSONObject()
        .put("ok", ok).put("reason", reason).put("resultVerified", false)
}
