package com.agenticdroid

import kotlinx.coroutines.withTimeoutOrNull

internal class TaskDeadlineReached : Exception()

internal class TaskDeadline(private val limitMs: Long, private val now: () -> Long) {
    private val started = now()
    private var userWaitMs = 0L

    private fun remainingMs(): Long = limitMs - (now() - started - userWaitMs)

    fun check() {
        if (remainingMs() <= 0) throw TaskDeadlineReached()
    }

    suspend fun <T> run(block: suspend () -> T): T {
        val completed = withTimeoutOrNull(remainingMs()) { Completed(block()) } ?: throw TaskDeadlineReached()
        check()
        return completed.value
    }

    suspend fun <T> waitForUser(block: suspend () -> T): T {
        check()
        val startedWaiting = now()
        try {
            return block()
        } finally {
            userWaitMs += now() - startedWaiting
        }
    }

    private data class Completed<T>(val value: T)
}

internal data class ProgressScreen(
    val windowId: Int,
    val app: String,
    val treeHash: Int?,
    val fontScale: Double,
    val width: Int,
    val height: Int,
    val truncated: Boolean,
) {
    fun sameWindow(other: ProgressScreen): Boolean =
        windowId == other.windowId && app == other.app && width == other.width && height == other.height
}

internal data class ProgressStep(val tool: String, val arguments: Map<String, Any>, val reason: String)

internal enum class EvidenceComparison(val wireValue: String) {
    UNKNOWN("unknown"), UNCHANGED("unchanged"), CHANGED("changed"),
}

internal data class ObservationProgress(
    val tree: EvidenceComparison,
    val image: EvidenceComparison,
    val sameScreenReads: Int,
) {
    val stagnant: Boolean get() = sameScreenReads >= 4
}

internal class TaskProgress {
    private var lastScreen: ProgressScreen? = null
    private val repeats = mutableMapOf<ProgressStep, Int>()
    private var lastObservation: ObservedEvidence? = null
    private var sameScreenReads = 0

    fun observe(screen: ProgressScreen?, treeAttached: Boolean, imageDigest: String?, explicit: Boolean): ObservationProgress {
        updateScreen(screen)
        val previous = lastObservation?.takeIf { screen?.sameWindow(it.screen) == true }
        val tree = compare(previous?.screen?.treeHash, screen?.treeHash)
        val image = compare(previous?.imageDigest, imageDigest)
        val differentState = previous?.screen != screen
        val newEvidence = screen != null && (
            differentState || (treeAttached && previous?.treeAttached != true) ||
                (imageDigest != null && image != EvidenceComparison.UNCHANGED)
            )
        if (newEvidence) {
            sameScreenReads = 0
        } else if (explicit) {
            sameScreenReads++
        }

        lastObservation = screen?.let {
            val sameState = previous?.takeUnless { differentState }
            ObservedEvidence(it, treeAttached || sameState?.treeAttached == true, imageDigest ?: sameState?.imageDigest)
        }
        return ObservationProgress(tree, image, sameScreenReads)
    }

    fun record(screen: ProgressScreen?, step: ProgressStep): Boolean {
        updateScreen(screen)
        val count = repeats.getOrDefault(step, 0) + 1
        repeats[step] = count
        return count >= 4
    }

    private fun updateScreen(screen: ProgressScreen?) {
        if (screen != lastScreen) {
            repeats.clear()
            lastScreen = screen
        }
    }

    private fun compare(previous: Any?, current: Any?): EvidenceComparison = when {
        previous == null || current == null -> EvidenceComparison.UNKNOWN
        previous == current -> EvidenceComparison.UNCHANGED
        else -> EvidenceComparison.CHANGED
    }

    private data class ObservedEvidence(val screen: ProgressScreen, val treeAttached: Boolean, val imageDigest: String?)
}
