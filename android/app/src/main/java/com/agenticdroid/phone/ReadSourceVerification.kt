package com.agenticdroid.phone

// Read-only recovery when inserting a sibling changes child indexes without changing the source or its ancestors.
internal fun <T : Any> relocatedReadSource(
    previous: T, observed: List<T>, current: List<T>, pathOf: (T) -> List<Int>,
    sameNative: (T, T) -> Boolean, sameReadSource: (T, T) -> Boolean,
): T? {
    if (observed.count { sameNative(it, previous) } != 1) return null
    val candidate = current.singleOrNull { sameNative(it, previous) } ?: return null
    val oldPath = pathOf(previous)
    val newPath = pathOf(candidate)
    if (newPath == oldPath || newPath.size != oldPath.size || !sameReadSource(previous, candidate)) return null
    val oldNodes = observed.associateBy(pathOf)
    val newNodes = current.associateBy(pathOf)
    for (depth in oldPath.indices) {
        val oldParent = oldNodes[oldPath.take(depth)] ?: return null
        val newParent = newNodes[newPath.take(depth)] ?: return null
        if (!sameReadSource(oldParent, newParent)) return null
    }
    return candidate
}
