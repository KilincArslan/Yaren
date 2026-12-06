package com.agenticdroid

import android.content.Context
import android.os.SystemClock
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/** The family dashboard owns the selection. Neither a model argument nor an activity intent can set it. */
internal object GuardianRoutineTarget {
    private fun prefs(ctx: Context, uid: String) = ctx.getSharedPreferences("family-voice-$uid", Context.MODE_PRIVATE)
    fun choose(ctx: Context, link: FamilyLink) {
        if (!matches(ctx, link)) RecentRoutine.clear()
        prefs(ctx, link.guardian).edit().putString("owner", link.owner).putString("room", link.room).apply()
    }
    fun hasSelection(ctx: Context, uid: String) = prefs(ctx, uid).contains("room")
    fun matches(ctx: Context, link: FamilyLink): Boolean {
        val p = prefs(ctx, link.guardian)
        return p.getString("owner", null) == link.owner && p.getString("room", null) == link.room
    }

    suspend fun session(ctx: Context): RoutineWriteSession? {
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return null
        if (familyDeviceMode(ctx, uid) != FamilyMode.FAMILY) return null
        val owner = prefs(ctx, uid).getString("owner", null) ?: return null
        return try {
            withTimeoutOrNull(4_000L) {
                val doc = FirebaseFirestore.getInstance().collection("familyLinks").document(owner).get(Source.SERVER).await()
                val link = doc.familyLink() ?: return@withTimeoutOrNull null
                if (doc.metadata.isFromCache || doc.metadata.hasPendingWrites() || link.guardian != uid ||
                    !matches(ctx, link) || FirebaseAuth.getInstance().currentUser?.uid != uid) null
                else RoutineWriteSession(link, guardian = true)
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    }
}

/** A short, private conversational reference to an exact saved revision. */
internal object RecentRoutine {
    private data class Saved(val link: FamilyLink, val plan: FamilyRoutine, val sensitive: Boolean, val at: Long)
    @Volatile private var saved: Saved? = null
    fun remember(link: FamilyLink, plan: FamilyRoutine, sensitive: Boolean) {
        saved = Saved(link, plan, sensitive, SystemClock.elapsedRealtime())
    }
    private fun current(link: FamilyLink): Saved? = saved?.takeIf {
        it.link == link && SystemClock.elapsedRealtime() - it.at in 0L..300_000L
    }
    fun get(link: FamilyLink): FamilyRoutine? = current(link)?.plan
    fun sensitive(link: FamilyLink, plan: FamilyRoutine?): Boolean? = current(link)?.takeIf { it.plan == plan }?.sensitive
    fun clear() { saved = null }
}
