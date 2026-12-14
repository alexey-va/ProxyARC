package ru.arc.ai.routing.history

import ru.arc.ai.routing.router.RouteIntent
import java.util.concurrent.ConcurrentHashMap

class RouteHistoryStore(maxPerPlayer: Int) {
    private val capacity = maxPerPlayer.coerceAtLeast(1)
    private val byPlayer = ConcurrentHashMap<String, ArrayDeque<RouteRecord>>()

    fun append(
        player: String,
        intent: RouteIntent,
        messageSnippet: String,
        confidence: Double,
        timestampMs: Long = System.currentTimeMillis(),
    ) {
        val key = player.lowercase()
        val deque = byPlayer.computeIfAbsent(key) { ArrayDeque(capacity.coerceAtMost(4)) }
        synchronized(deque) {
            if (deque.size == capacity) deque.removeFirst()
            deque.addLast(RouteRecord(timestampMs, intent, messageSnippet, confidence))
        }
    }

    fun snapshot(player: String, limit: Int = capacity): List<RouteRecord> {
        val deque = byPlayer[player.lowercase()] ?: return emptyList()
        return synchronized(deque) { deque.takeLast(limit.coerceAtLeast(1)) }
    }

    fun clear() {
        byPlayer.clear()
    }
}
