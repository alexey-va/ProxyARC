package ru.arc.velocity.listeners

import com.velocitypowered.api.event.EventHandler
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import org.slf4j.Logger
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** VRP sends this event before it selects a protocol variant. Never edit its shared pack registry. */
internal class VelocityPackMirrorHook(
    private val server: ProxyServer,
    plugin: Any,
    log: Logger,
    private val mirror: (Player, UUID, String, String) -> String?,
) : AutoCloseable {
    private val hook = PackSendHook(
        server, plugin, log, "Resource pack mirror", { MirrorApi(it.javaClass.classLoader) }, ::route,
    )

    fun install() = hook.install()
    override fun close() = hook.close()

    private fun route(api: MirrorApi, event: Any, pack: Any) {
        val player = server.getPlayer(api.playerId.invoke(event) as UUID).orElse(null) ?: return
        val copy = api.routedCopy(pack, player, mirror) ?: return
        if (hook.current(api)) api.setPack.invoke(event, copy)
    }
}

/** Limbo owns the global offer. VRP still owns the live registry, including generatehashes. */
internal class LimboPackSource(server: ProxyServer, plugin: Any, log: Logger) : AutoCloseable {
    private val hook = PackSendHook(server, plugin, log, "Limbo pack source", ::RegistryApi) { api, event, _ ->
        api.cancel.invoke(event, true)
    }

    fun install() = hook.install()
    fun hash(id: UUID, url: String): String? = hook.read { it.sha1(id, url.substringBefore('#')) }
    override fun close() = hook.close()
}

/** Each consumer owns its subscription. Either integration can run without the other. */
private class PackSendHook<A : PackSendApi>(
    private val server: ProxyServer,
    private val plugin: Any,
    private val log: Logger,
    private val label: String,
    private val resolve: (Any) -> A,
    private val onGlobal: (A, Any, Any) -> Unit,
) : AutoCloseable {
    @Volatile private var binding: A? = null
    private val warned = AtomicBoolean()
    private val handler = EventHandler<Any> { event ->
        read { api ->
            if (api.cancelled.invoke(event) == true) return@read
            val pack = api.pack.invoke(event) ?: return@read
            if (api.name.invoke(pack) == GLOBAL) onGlobal(api, event, pack)
        }
    }

    fun current(api: A) = binding === api

    fun <T> read(action: (A) -> T): T? {
        val api = binding ?: return null
        try {
            return action(api).takeIf { current(api) }
        } catch (failure: Exception) {
            report(failure)
        } catch (failure: LinkageError) {
            report(failure)
        }
        return null
    }

    @Synchronized
    fun install(): Boolean {
        if (binding != null) return true
        try {
            val provider = server.pluginManager.getPlugin("velocityresourcepacks").orElse(null)?.instance?.orElse(null)
            if (provider == null) {
                log.warn("$label inactive because VelocityResourcepacks is unavailable")
                return false
            }
            val api = resolve(provider)
            server.eventManager.register(plugin, api.eventType, LATE_PRIORITY, handler)
            binding = api
            return true
        } catch (failure: Exception) {
            report(failure, attaching = true)
        } catch (failure: LinkageError) {
            report(failure)
        }
        return false
    }

    @Synchronized
    override fun close() {
        if (binding == null) return
        binding = null
        server.eventManager.unregister(plugin, handler)
    }

    private fun report(failure: Throwable, attaching: Boolean = false) {
        val cause = (failure as? InvocationTargetException)?.targetException ?: failure
        if (cause is Error && cause !is LinkageError) throw cause
        if (cause is InterruptedException) Thread.currentThread().interrupt()
        if (warned.compareAndSet(false, true)) {
            // Only startup signature errors are safe to describe. A per-player failure may contain an IP.
            val detail = when (failure) {
                is NoSuchMethodException, is ClassNotFoundException -> if (attaching) failure.message else null
                else -> null
            }
            log.warn("$label unavailable ({})", detail ?: cause.javaClass.simpleName)
        }
    }

    private companion object {
        const val LATE_PRIORITY: Short = -16_384
    }
}

private const val GLOBAL = "global"

/** Resolve the optional plugin's public ABI once using its own class loader. */
private open class PackSendApi(loader: ClassLoader?) {
    @Suppress("UNCHECKED_CAST")
    val eventType = Class.forName("de.themoep.resourcepacksplugin.velocity.events.ResourcePackSendEvent", false, loader) as Class<Any>
    val cancelled = eventType.operation("isCancelled", Boolean::class.javaPrimitiveType)
    val pack = eventType.operation("getPack")
    protected val packType = pack.returnType
    val name = packType.operation("getName", String::class.java)
    protected val variants = packType.operation("getVariants", List::class.java)
    protected val uuid = packType.operation("getUuid", UUID::class.java)
    protected val url = packType.operation("getUrl", String::class.java)
    protected val hash = packType.operation("getHash", String::class.java)

    protected fun Class<*>.operation(name: String, result: Class<*>? = null, vararg args: Class<*>) =
        getMethod(name, *args).also {
            if (Modifier.isStatic(it.modifiers) || (result != null && it.returnType != result)) {
                throw NoSuchMethodException("${simpleName}.$name with result ${result?.simpleName}")
            }
        }
}

private class RegistryApi(private val provider: Any) : PackSendApi(provider.javaClass.classLoader) {
    val cancel = eventType.operation("setCancelled", Void.TYPE, java.lang.Boolean.TYPE)
    private val manager = provider.javaClass.operation("getPackManager")
    private val packs = manager.returnType.operation("getPacks", List::class.java)

    init {
        // A provider can be installed but still initializing. Keep native delivery until it is readable.
        check(globalVariants().any { variant ->
            variant != null && uuid.invoke(variant) is UUID &&
                !(url.invoke(variant) as? String).isNullOrBlank() && digest(variant) != null
        })
    }

    private fun digest(variant: Any) = (hash.invoke(variant) as? String)?.lowercase()?.takeIf(SHA1::matches)

    private fun globalVariants(): List<*> {
        val roots = packs.invoke(manager.invoke(provider)) as List<*>
        val global = roots.singleOrNull { it != null && name.invoke(it) == GLOBAL } ?: return emptyList<Any>()
        return variants.invoke(global) as List<*>
    }

    fun sha1(id: UUID, address: String): String? {
        // VRP reuses the universal variant as a fallback. Only identical hashes are unambiguous.
        var result: String? = null
        for (variant in globalVariants()) {
            if (variant == null || uuid.invoke(variant) != id) continue
            val source = url.invoke(variant) as? String ?: continue
            if (source.substringBefore('#') != address) continue
            val current = digest(variant) ?: return null
            if (result != null && result != current) return null
            result = current
        }
        return result
    }

    private companion object {
        val SHA1 = Regex("[0-9a-f]{40}")
    }
}

private class MirrorApi(loader: ClassLoader?) : PackSendApi(loader) {
    val playerId = eventType.operation("getPlayerId", UUID::class.java)
    val setPack = eventType.operation("setPack", Void.TYPE, packType)
    private val localPath = packType.operation("getLocalPath", String::class.java)
    private val format = packType.operation("getFormatArray", IntArray::class.java)
    private val version = packType.operation("getVersion", Int::class.javaPrimitiveType)
    private val restricted = packType.operation("isRestricted", Boolean::class.javaPrimitiveType)
    private val permission = packType.operation("getPermission", String::class.java)
    private val type = packType.operation("getType")
    private val constructor = packType.getConstructor(
        packType, String::class.java, UUID::class.java, String::class.java, String::class.java, String::class.java,
        IntArray::class.java, Integer.TYPE, java.lang.Boolean.TYPE, String::class.java, type.returnType,
    )

    fun routedCopy(original: Any, player: Player, mirror: (Player, UUID, String, String) -> String?): Any? {
        val children = variants.invoke(original) as List<*>
        var changed = false
        val routes = children.map { child ->
            require(child != null && (variants.invoke(child) as List<*>).isEmpty())
            val id = uuid.invoke(child) as UUID
            val source = url.invoke(child) as String
            val sha1 = (hash.invoke(child) as String).lowercase()
            val target = mirror(player, id, source, sha1)?.substringBefore('#') ?: source
            if (target != source) changed = true
            Route(child, id, target, sha1)
        }
        if (!changed) return null

        val root = copy(original, null, uuid.invoke(original), url.invoke(original), hash.invoke(original))
        @Suppress("UNCHECKED_CAST")
        val list = variants.invoke(root) as MutableList<Any>
        routes.forEach { list.add(copy(it.child, root, it.id, it.url, it.hash)) }
        return root
    }

    private class Route(val child: Any, val id: UUID, val url: String, val hash: String)

    private fun copy(source: Any, parent: Any?, id: Any?, address: Any?, digest: Any?): Any =
        constructor.newInstance(
            parent, name.invoke(source), id, address, digest, localPath.invoke(source),
            (format.invoke(source) as IntArray?)?.copyOf(), version.invoke(source), restricted.invoke(source),
            permission.invoke(source), type.invoke(source),
        )
}
