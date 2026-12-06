package com.agenticdroid.phone

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri

internal object NativeConversation {
    private val conversationHosts = mapOf("com.whatsapp" to "wa.me")

    fun supports(packageName: String): Boolean = packageName in conversationHosts

    fun open(context: Context, packageName: String, contact: LocalContactResolution.Unique, canLaunch: () -> Boolean): Boolean {
        val host = conversationHosts[packageName] ?: return false
        val number = contact.number.takeIf { it.startsWith("+") && normalizeDialNumber(it) == it } ?: return false
        val uri = Uri.Builder().scheme("https").authority(host).appendPath(number.drop(1)).build()
        val intent = Intent(Intent.ACTION_VIEW, uri).setPackage(packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!canLaunch()) return false
        return try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
