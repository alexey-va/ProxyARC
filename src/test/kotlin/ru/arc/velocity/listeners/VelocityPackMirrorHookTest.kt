package ru.arc.velocity.listeners

import com.velocitypowered.api.event.EventHandler
import com.velocitypowered.api.event.EventManager
import com.velocitypowered.api.plugin.PluginContainer
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import de.themoep.resourcepacksplugin.velocity.events.ResourcePackSendEvent
import de.themoep.resourcepacksplugin.velocity.events.TestClientType
import de.themoep.resourcepacksplugin.velocity.events.TestPack
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.Runs
import io.mockk.slot
import io.mockk.verify
import org.slf4j.Logger
import java.lang.reflect.Proxy
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.Optional
import java.util.UUID

class VelocityPackMirrorHookTest : FreeSpec({
    "routes both universal entries without changing protocol selection, other players or the shared pack" {
        val fixture = MirrorServer()
        val original = packTree()
        val seen = mutableListOf<UUID>()
        val hook = fixture.hook { player, id, url, hash ->
            seen += id
            if (player === fixture.player && id == UNIVERSAL && hash == SHA1) {
                url.replace("origin.example", "mirror.example") + "#old"
            } else null
        }
        hook.install() shouldBe true
        hook.install() shouldBe true
        val event = ResourcePackSendEvent(fixture.id, original)
        fixture.fire(event)
        val routed = checkNotNull(event.pack)
        (routed === original) shouldBe false
        seen shouldBe original.variants.map { it.uuid }
        routed.name shouldBe "global"
        routed.permission shouldBe original.permission
        routed.isRestricted shouldBe true
        routed.variants.size shouldBe 6
        routed.variants.zip(original.variants).forEach { (copy, source) ->
            (copy.parent === routed) shouldBe true
            (source.parent === original) shouldBe true
            copy.uuid shouldBe source.uuid
            copy.name shouldBe source.name
            copy.version shouldBe source.version
            copy.formatArray.toList() shouldBe source.formatArray.toList()
            copy.type shouldBe source.type
            copy.localPath shouldBe source.localPath
            copy.hash shouldBe SHA1
            copy.permission shouldBe source.permission
            copy.isRestricted shouldBe source.isRestricted
            val host = if (source.uuid == UNIVERSAL) "mirror" else "origin"
            copy.url shouldBe "https://$host.example/${source.uuid}.zip"
            source.url shouldBe "https://origin.example/${source.uuid}.zip"
        }
        val other = ResourcePackSendEvent(fixture.otherId, original)
        fixture.fire(other)
        (other.pack === original) shouldBe true
        original.variants.filter { it.uuid == UNIVERSAL }.forEach { it.hash = "ff".repeat(20) }
        val refreshed = ResourcePackSendEvent(fixture.id, original)
        fixture.fire(refreshed)
        (refreshed.pack === original) shouldBe true

        hook.close()
        hook.close()
        verify(exactly = 1) { fixture.events.register(fixture.owner, any<Class<Any>>(), any<Short>(), any<EventHandler<Any>>()) }
        verify(exactly = 1) { fixture.events.unregister(fixture.owner, fixture.listener.captured) }
        val count = seen.size
        fixture.fire(ResourcePackSendEvent(fixture.id, original))
        seen.size shouldBe count
    }

    "skips cancelled, unrelated, missing and disconnected offers and never installs a partial edit" {
        val fixture = MirrorServer()
        var calls = 0
        val hook = fixture.hook { _, _, _, _ ->
            ++calls
            if (calls % 2 == 0) error("private message")
            "https://mirror.example/universal.zip"
        }
        hook.install() shouldBe true
        val original = packTree()
        fixture.fire(ResourcePackSendEvent(fixture.id, original, isCancelled = true))
        fixture.fire(ResourcePackSendEvent(fixture.id, packTree("unrelated")))
        fixture.fire(ResourcePackSendEvent(fixture.id, null))
        fixture.fire(ResourcePackSendEvent(UUID.randomUUID(), original))
        calls shouldBe 0
        repeat(2) {
            val event = ResourcePackSendEvent(fixture.id, original)
            fixture.fire(event)
            (event.pack === original) shouldBe true
        }
        calls shouldBe 4
        verify(exactly = 1) { fixture.log.warn(any<String>(), "IllegalStateException") }
        hook.close()
    }

    "an absent provider or missing event keeps native delivery even under the usual build label" {
        for (provider in listOf(null, Any())) {
            val fixture = MirrorServer(provider, "1.9.1-SNAPSHOT (build 682)")
            val hook = fixture.hook { _, _, _, _ -> error("unreachable") }
            hook.install() shouldBe false
            hook.close()
            verify(exactly = 0) { fixture.events.register(any(), any<Class<Any>>(), any<Short>(), any<EventHandler<Any>>()) }
            if (provider == null) {
                verify(exactly = 1) { fixture.log.warn(any<String>()) }
            } else {
                verify(exactly = 1) {
                    fixture.log.warn(any<String>(), match<String> { it.replace('/', '.') == ResourcePackSendEvent::class.java.name })
                }
            }
        }
    }

    System.getenv("PROXYARC_TEST_VRP_JAR")?.let { jar ->
        "routes an offer with the isolated VelocityResourcepacks JAR and no shared vendor classes" {
            val loader = object : URLClassLoader(arrayOf(Path.of(jar).toUri().toURL()), MirrorServer::class.java.classLoader) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (name.startsWith("de.themoep.resourcepacksplugin.")) return findLoadedClass(name) ?: findClass(name)
                    return super.loadClass(name, resolve)
                }
            }
            loader.use {
                val provider = Proxy.newProxyInstance(loader, arrayOf(Runnable::class.java)) { _, _, _ -> null }
                val fixture = MirrorServer(provider)
                val eventType = loader.loadClass(ResourcePackSendEvent::class.java.name)
                val packType = loader.loadClass("de.themoep.resourcepacksplugin.core.ResourcePack")
                val clientType = loader.loadClass("de.themoep.resourcepacksplugin.core.ClientType")
                val create = packType.getConstructor(
                    packType, String::class.java, UUID::class.java, String::class.java, String::class.java, String::class.java,
                    IntArray::class.java, Integer.TYPE, java.lang.Boolean.TYPE, String::class.java, clientType,
                )
                fun route(parent: Any?, url: String?) = create.newInstance(
                    parent, "global", UNIVERSAL, url, if (url == null) "" else SHA1, null,
                    intArrayOf(0), 0, false, null, clientType.getField("ORIGINAL").get(null),
                )
                @Suppress("UNCHECKED_CAST")
                fun children(root: Any) = packType.getMethod("getVariants").invoke(root) as MutableList<Any>
                val root = route(null, null)
                children(root).add(route(root, "https://origin.example/test.zip"))
                val event = eventType.getConstructor(UUID::class.java, packType).newInstance(fixture.id, root)
                val hook = fixture.hook { _, _, url, _ -> url.replace("origin.example", "mirror.example") }
                hook.install() shouldBe true
                fixture.fire(event)
                val child = children(eventType.getMethod("getPack").invoke(event)).single()
                packType.getMethod("getUrl").invoke(child) shouldBe "https://mirror.example/test.zip"
                packType.getMethod("getUrl").invoke(children(root).single()) shouldBe "https://origin.example/test.zip"
                packType.getMethod("getUuid").invoke(child) shouldBe UNIVERSAL
                packType.getMethod("getHash").invoke(child) shouldBe SHA1
                hook.close()
            }
        }
    }
})

private val UNIVERSAL = UUID.randomUUID()
private val SHA1 = "ae".repeat(20)

private fun packTree(name: String = "global"): TestPack {
    val root = TestPack(null, name, null, null, "", null, intArrayOf(0), 0, true, "arc.apply-rp", TestClientType.ORIGINAL)
    for (protocol in listOf(778, 777, 776, 775, 774, 0)) {
        val id = if (protocol == 778 || protocol == 0) UNIVERSAL else UUID.randomUUID()
        root.variants += TestPack(
            root, "$name-$protocol", id, "https://origin.example/$id.zip", SHA1.uppercase(), "local/$protocol",
            intArrayOf(protocol, 1), protocol, false, null, TestClientType.ORIGINAL,
        )
    }
    return root
}

private object TestProvider

private class MirrorServer(provider: Any? = TestProvider, label: String = "vendor-fork") {
    val id: UUID = UUID.randomUUID()
    val otherId: UUID = UUID.randomUUID()
    val player = mockk<Player>()
    val owner = Any()
    val events = mockk<EventManager>()
    val log = mockk<Logger>(relaxed = true)
    val listener = slot<EventHandler<Any>>()
    private val server = mockk<ProxyServer>()

    init {
        val plugin = provider?.let { providerInstance ->
            mockk<PluginContainer> {
                every { instance } returns Optional.of(providerInstance)
                every { description.version } returns Optional.of(label)
            }
        }
        every { server.pluginManager.getPlugin("velocityresourcepacks") } returns Optional.ofNullable(plugin)
        every { server.getPlayer(any<UUID>()) } returns Optional.empty()
        every { server.getPlayer(id) } returns Optional.of(player)
        every { server.getPlayer(otherId) } returns Optional.of(mockk<Player>())
        every { server.eventManager } returns events
        every { events.register(owner, any<Class<Any>>(), any<Short>(), capture(listener)) } just Runs
        every { events.unregister(owner, any<EventHandler<Any>>()) } just Runs
    }

    fun hook(route: (Player, UUID, String, String) -> String?) = VelocityPackMirrorHook(server, owner, log, route)
    fun fire(event: Any) = listener.captured.execute(event)
}
