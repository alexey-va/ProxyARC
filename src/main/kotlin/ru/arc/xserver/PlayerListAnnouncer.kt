package ru.arc.xserver

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import ru.arc.redis.RedisOperations
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class PlayerListAnnouncer(
    private val redisManager: RedisOperations,
    private val channel: String,
) {
    private val gson = Gson()
    private val playersType = TypeToken.getParameterized(Collection::class.java, PlayerData::class.java).type
    private val map: MutableMap<UUID, PlayerData> = ConcurrentHashMap()
    private var serialized: String? = null

    @Synchronized
    fun addPlayer(uuid: UUID, username: String, server: String) {
        map[uuid] = PlayerData(username, server, uuid, System.currentTimeMillis())
        serialized = null
    }

    @Synchronized
    fun updatePlayer(uuid: UUID, username: String, server: String) {
        val data = map[uuid]
        if (data == null) {
            addPlayer(uuid, username, server)
        } else if (data.server != server || data.username != username) {
            data.server = server
            data.username = username
            serialized = null
        }
    }

    @Synchronized
    fun removePlayer(uuid: UUID) {
        if (map.remove(uuid) != null) serialized = null
    }

    @Synchronized
    fun removeAllPlayers() {
        if (map.isEmpty()) return
        map.clear()
        serialized = null
    }

    fun announce() {
        val payload = synchronized(this) {
            serialized ?: gson.toJson(map.values, playersType).also { serialized = it }
        }
        redisManager.publish(channel, payload)
    }

    @Synchronized
    fun serverForUsername(username: String): String? =
        map.values.firstOrNull { it.username.equals(username, ignoreCase = true) }?.server

    data class PlayerData(
        var username: String,
        var server: String,
        val uuid: UUID,
        val joinTime: Long,
    )
}
