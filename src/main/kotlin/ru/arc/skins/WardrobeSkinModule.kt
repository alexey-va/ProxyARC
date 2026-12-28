package ru.arc.skins

import com.velocitypowered.api.event.PostOrder
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ServerConnection
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier
import org.slf4j.LoggerFactory
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.core.PluginModule
import ru.arc.velocity.Velocity
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.util.UUID
import java.util.concurrent.TimeUnit

internal object WardrobeSkinModule : PluginModule {
    override val name = "WardrobeSkins"
    override val priority = 87
    private var listener: WardrobeSkinListener? = null

    override fun init() {
        val server = Velocity.requireProxyServer()
        val adapter = try {
            if (server.pluginManager.getPlugin("skinsrestorer").isPresent) SkinsRestorerWardrobe() else null
        } catch (_: LinkageError) { null }
        if (adapter == null) log.warn("Wardrobe skin changes unavailable: SkinsRestorer API missing")
        val created = WardrobeSkinListener(adapter?.let { it::change })
        server.channelRegistrar.register(CHANNEL)
        server.eventManager.register(Velocity.requirePlugin(), created)
        listener = created
    }

    override fun reload() = Unit

    override fun shutdown() {
        listener?.let {
            it.close()
            Velocity.proxyServer?.eventManager?.unregisterListener(Velocity.plugin, it)
            Velocity.proxyServer?.channelRegistrar?.unregister(CHANNEL)
        }
        listener = null
    }
}

internal val CHANNEL = MinecraftChannelIdentifier.from("arc:wardrobe_skin_v1")
private val log = LoggerFactory.getLogger(WardrobeSkinModule::class.java)
private val backends = setOf("spawn", "survival", "parkour")

internal enum class SkinAction { PRESET, NICKNAME, UPLOAD, CLEAR }
internal enum class SkinResult {
    APPLIED, CLEARED, DENIED, INVALID_NAME, INVALID_URL, NOT_FOUND, COOLDOWN, UNAVAILABLE, TIMEOUT, SAVED, CONFLICT
}

internal data class SkinRequest(val id: UUID, val action: SkinAction, val value: String) {
    fun permitted(player: Player) = player.hasPermission("skinsrestorer.command") &&
        player.hasPermission("skinsrestorer.command.gui") && player.hasPermission("skinsrestorer.command.set") &&
        when (action) {
            SkinAction.UPLOAD -> player.hasPermission("skinsrestorer.command.set.url")
            SkinAction.CLEAR -> player.hasPermission("skinsrestorer.command.clear")
            else -> true
        }

    fun invalid(): SkinResult? = when (action) {
        SkinAction.NICKNAME -> if (nickname.matches(value)) null else SkinResult.INVALID_NAME
        SkinAction.PRESET -> if (value in presets) null else SkinResult.NOT_FOUND
        SkinAction.CLEAR -> if (value.isEmpty()) null else SkinResult.DENIED
        SkinAction.UPLOAD -> if (validUpload(value)) null else SkinResult.INVALID_URL
    }

    fun reply(result: SkinResult): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use {
            it.writeLong(id.mostSignificantBits)
            it.writeLong(id.leastSignificantBits)
            it.writeUTF(result.name)
        }
        return buffer.toByteArray()
    }

    companion object {
        private val nickname = Regex("[A-Za-z0-9_]{3,16}")
        private val presets = setOf(
            "knight", "pirate", "boy-viking", "girl-wizzard", "investigator",
            "space-suit", "fox", "panda", "capybara", "frog",
            "pinguin", "polar-bear", "mc-cat", "desert-cat", "cat-with-boots",
            "dog-meme", "dog-boss", "green-bird", "bear", "angry-bear",
            "russian-bear", "turtle", "sad-frog", "boy-axolotl", "king-pig",
            "stylish-pig-king", "pig-with-frog-shit", "boss-chicken", "chicken-boss", "chicken-light-blue-sweater",
            "blue-creeper", "creeper-boss", "rainbow-slime", "zombie-bot", "villager",
            "mc-steve", "medival", "old-wizard", "boy-wizzard", "gnome",
            "vampire", "skull-boy", "girl-jedi", "star-trooper", "police",
            "incognito", "boy-prizoner", "girl-prizoner", "boy-white-shirt", "boy-black-sweater",
            "boy-blue-sweater", "girl-brown-sweater", "girl-dark-red", "flower-girl", "girl-emo",
            "school-girl", "boy-nike", "boy-footballer", "boy-fighting-sport", "older-guy",
            "frog-girl", "shark-girl", "spider-girl", "anime-girl", "anime-boy",
            "power-anime-girl", "zenitsu", "rem", "person-white-shirt", "person-black-shirt",
            "red-steve", "herobrine", "minion", "discord-wumpus", "kermit",
            "samus", "pokemon", "yoshi-mario", "bluey", "link",
            "mario", "teemo", "ninja-trurtle", "squidward", "spider-man",
            "squid-game", "perry", "deadpool", "donald-duck", "tv",
            "tree", "smily-face", "sandwich",
        )

        // The relay also validates the destination and pins the resolved public IP.
        private fun validUpload(value: String): Boolean {
            if (value.length > 512 || !value.startsWith("https://")) return false
            val uri = try { URI(value) } catch (_: URISyntaxException) { return false }
            val host = uri.host ?: return false
            return uri.userInfo == null && uri.fragment == null && uri.port in listOf(-1, 443) &&
                '.' in host && host.last().isLetter() && !host.endsWith(".local", true) &&
                uri.path.endsWith(".png", true)
        }

        fun decode(bytes: ByteArray): SkinRequest? {
            if (bytes.size !in 25..1564) return null
            val input = DataInputStream(bytes.inputStream())
            return try {
                val id = UUID(input.readLong(), input.readLong())
                val name = input.readUTF()
                val action = SkinAction.entries.firstOrNull { it.name == name } ?: return null
                val value = input.readUTF()
                if (input.available() == 0) SkinRequest(id, action, value) else null
            } catch (_: IOException) { null }
        }
    }
}

/** Drop client payloads before parsing. No player or target supplied by the backend is trusted. */
internal class WardrobeSkinListener(
    private val change: ((Player, SkinRequest, () -> Boolean) -> SkinResult)?,
    private val nanos: () -> Long = System::nanoTime,
) : AutoCloseable {
    private val workers = BoundedAsyncExecutor("wardrobe-skins", threads = 2, capacity = 24)
    private val uploads = BoundedAsyncExecutor("wardrobe-uploads", threads = 2, capacity = 2)
    private val busy = mutableSetOf<UUID>()
    private val cooldowns = mutableMapOf<UUID, Long>()
    @Volatile private var closed = false

    @Subscribe(order = PostOrder.FIRST, async = false)
    fun onPluginMessage(event: PluginMessageEvent) {
        if (event.identifier != CHANNEL) return
        event.result = PluginMessageEvent.ForwardResult.handled()
        val source = event.source as? ServerConnection ?: return
        val player = source.player
        if (event.target !== player || source.serverInfo.name !in backends) return
        fun connected() = !closed && player.isActive && player.currentServer.orElse(null) === source
        if (!connected()) return
        val request = SkinRequest.decode(event.data) ?: return
        fun reply(result: SkinResult) {
            if (connected()) source.sendPluginMessage(CHANNEL, request.reply(result))
        }
        if (!request.permitted(player)) return reply(SkinResult.DENIED)
        val apply = change ?: return reply(SkinResult.UNAVAILABLE)
        val start = nanos()
        val uuid = player.uniqueId
        val bypass = player.hasPermission("skinsrestorer.bypasscooldown")
        val accepted = synchronized(busy) {
            cooldowns.entries.removeIf { start - it.value >= 0 }
            (bypass || uuid !in cooldowns) && busy.add(uuid)
        }
        if (!accepted) return reply(SkinResult.COOLDOWN)
        fun finish(result: SkinResult) {
            synchronized(busy) {
                val seconds = when (result) {
                    SkinResult.APPLIED, SkinResult.CLEARED, SkinResult.SAVED -> 30L
                    else -> 5L
                }
                cooldowns[uuid] = nanos() + TimeUnit.SECONDS.toNanos(seconds)
                busy.remove(uuid)
            }
            reply(result)
        }
        request.invalid()?.let { return finish(it) }
        fun expired() = nanos() - start >= TimeUnit.SECONDS.toNanos(60)
        fun current() = connected() && request.permitted(player) && !expired()
        val executor = if (request.action == SkinAction.UPLOAD) uploads else workers
        executor.submit {
            if (!current()) SkinResult.DENIED else apply(player, request, ::current)
        }.whenComplete { result, failure ->
            if (failure != null) log.warn("Wardrobe skin request failed: {}", failure.javaClass.simpleName)
            finish(if ((result == null || result == SkinResult.DENIED) && expired()) SkinResult.TIMEOUT
                else result ?: SkinResult.UNAVAILABLE)
        }
    }

    override fun close() {
        closed = true
        workers.close()
        uploads.close()
    }
}
