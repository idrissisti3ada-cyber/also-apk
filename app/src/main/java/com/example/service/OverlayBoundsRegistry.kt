package com.example.service

import android.graphics.Rect
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks screen-space bounds of our own app's floating overlays (main bubble, TeamCode bubble,
 * and floating browser windows/bubbles across all slots) so Screen OCR can cleanly ignore them.
 * Keeps allocation overhead minimal during bubble drags and OCR polling.
 */
object OverlayBoundsRegistry {
    private val rectByKey = ConcurrentHashMap<String, Rect>()

    fun updateRect(key: String, rect: Rect?) {
        if (rect == null || rect.isEmpty) {
            rectByKey.remove(key)
        } else {
            val existing = rectByKey[key]
            if (existing != null) {
                existing.set(rect)
            } else {
                rectByKey[key] = Rect(rect)
            }
        }
    }

    fun updateRectCoords(key: String, left: Int, top: Int, right: Int, bottom: Int) {
        if (right <= left || bottom <= top) {
            rectByKey.remove(key)
            return
        }
        val existing = rectByKey[key]
        if (existing != null) {
            existing.set(left, top, right, bottom)
        } else {
            rectByKey[key] = Rect(left, top, right, bottom)
        }
    }

    fun replacePrefixedRects(prefix: String, entries: List<Pair<String, Rect>>) {
        if (entries.isEmpty()) {
            val it = rectByKey.keys.iterator()
            while (it.hasNext()) {
                if (it.next().startsWith(prefix)) it.remove()
            }
            return
        }
        val keepKeys = HashSet<String>(entries.size * 2)
        for ((suffix, rect) in entries) {
            val fullKey = prefix + suffix
            keepKeys.add(fullKey)
            if (!rect.isEmpty) {
                val existing = rectByKey[fullKey]
                if (existing != null) existing.set(rect) else rectByKey[fullKey] = Rect(rect)
            }
        }
        val it = rectByKey.keys.iterator()
        while (it.hasNext()) {
            val k = it.next()
            if (k.startsWith(prefix) && k !in keepKeys) it.remove()
        }
    }

    fun snapshotExcludedRects(): List<Rect> {
        if (rectByKey.isEmpty()) return emptyList()
        val out = ArrayList<Rect>(rectByKey.size)
        for (rect in rectByKey.values) {
            out.add(Rect(rect))
        }
        return out
    }
}
