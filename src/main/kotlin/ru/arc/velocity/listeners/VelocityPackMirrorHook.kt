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
    private val plugin: Any,
    private val log: Logger,
    private val mirror: (Player, UUID, String, String) -> String?,
) : AutoCloseable {
    @Volatile private var binding: PackSendApi? = null
    private val warned = AtomicBoolean()
    private val handler = EventHandler<Any> { event ->
        val api = binding ?: return@EventHandler
        try {
            if (api.cancelled.invoke(event) == true) return@EventHandler
            val pack = api.pack.invoke(event) ?: return@EventHandler
            if (api.name.invoke(pack) != "global") return@EventHandler
            val player = server.getPlayer(api.playerId.invoke(event) as UUID).orElse(null) ?: return@EventHandler
            val copy = api.routedCopy(pack, player, mirror) ?: return@EventHandler
            if (binding === api) api.setPack.invoke(event, copy)
        } catch (failure: Exception) {
            report(failure)
        } catch (failure: LinkageError) {
            report(failure)
        }
    }

    @Synchronized
    fun install(): Boolean {
        if (binding != null) return true
        try {
            val provider = server.pluginManager.getPlugin("velocityresourcepacks").orElse(null)?.instance?.orElse(null)
            if (provider == null) {
                log.warn("Resource pack mirror inactive because VelocityResourcepacks is unavailable")
                return false
            }
            val api = PackSendApi(provider.javaClass.classLoader)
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
            log.warn("Resource pack mirror unavailable, keeping the original URLs ({})", detail ?: cause.javaClass.simpleName)
        }
    }

    private companion object {
        const val LATE_PRIORITY: Short = -16_384
    }
}

/** Resolve the optional plugin's public ABI once using its own class loader. */
private class PackSendApi(loader: ClassLoader?) {
    @Suppress("UNCHECKED_CAST")
    val eventType = Class.forName("de.themoep.resourcepacksplugin.velocity.events.ResourcePackSendEvent", false, loader) as Class<Any>
    val cancelled = eventType.operation("isCancelled", Boolean::class.javaPrimitiveType)
    val playerId = eventType.operation("getPlayerId", UUID::class.java)
    val pack = eventType.operation("getPack")
    private val packType = pack.returnType
    val setPack = eventType.operation("setPack", Void.TYPE, packType)
    val name = packType.operation("getName", String::class.java)
    private val variants = packType.operation("getVariants", List::class.java)
    private val uuid = packType.operation("getUuid", UUID::class.java)
    private val url = packType.operation("getUrl", String::class.java)
    private val hash = packType.operation("getHash", String::class.java)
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

    private fun Class<*>.operation(name: String, result: Class<*>? = null, vararg args: Class<*>) =
        getMethod(name, *args).also {
            if (Modifier.isStatic(it.modifiers) || (result != null && it.returnType != result)) {
                throw NoSuchMethodException("${simpleName}.$name with result ${result?.simpleName}")
            }
        }
}
