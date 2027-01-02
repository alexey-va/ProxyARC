package ru.arc.velocity.listeners

import com.velocitypowered.api.proxy.Player
import net.elytrium.limboapi.api.Limbo
import net.elytrium.limboapi.api.LimboFactory
import net.elytrium.limboapi.api.chunk.Dimension
import net.elytrium.limboapi.api.player.GameMode
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.title.Title
import java.time.Duration
import kotlin.math.abs
import kotlin.math.max

internal object PackLobbyScene {
    const val NIGHT = 18_000L
    private val loading = Title.title(
        Component.empty(),
        Component.text("Подготавливаем мир", TextColor.color(0xAFF6FF)),
        Title.Times.times(Duration.ofMillis(150), Duration.ofSeconds(6), Duration.ofMillis(350)),
    )

    fun show(player: Player) = player.showTitle(loading)

    fun create(factory: LimboFactory): Limbo {
        val world = factory.createVirtualWorld(Dimension.OVERWORLD, 8.5, 96.0, 8.5, 0f, -3f)
        val tiles = factory.createSimpleBlock("minecraft:deepslate_tiles")
        val prismarine = factory.createSimpleBlock("minecraft:dark_prismarine")
        val lamp = factory.createSimpleBlock("minecraft:sea_lantern")
        val glass = factory.createSimpleBlock("minecraft:light_blue_stained_glass")
        val wall = factory.createSimpleBlock("minecraft:barrier")
        val spark = factory.createSimpleBlock("minecraft:end_rod", mapOf("facing" to "up"))

        // An octagonal compass rose, with a transparent railing outside the luminous rim.
        for (x in -5..5) for (z in -5..5) {
            val edge = max(2 * max(abs(x), abs(z)), abs(x) + abs(z) + 2)
            if (edge > 10) continue
            val floor = when {
                edge >= 9 -> tiles
                x == 0 || z == 0 || (abs(x) == 2 && abs(z) == 2) -> lamp
                edge == 8 -> glass
                else -> prismarine
            }
            world.setBlock(8 + x, 95, 8 + z, floor)
            if (edge >= 9) for (y in 96..97) world.setBlock(8 + x, y, 8 + z, wall)
        }

        // End rods supply their own client-side motes, even before the pack has loaded.
        for (dx in listOf(-1, 1)) for (dz in listOf(-1, 1)) {
            world.setBlock(8 + 6 * dx, 96, 8 + 6 * dz, prismarine)
            world.setBlock(8 + 6 * dx, 97, 8 + 6 * dz, lamp)
            world.setBlock(8 + 6 * dx, 98, 8 + 6 * dz, spark)
            world.setBlock(8 + 4 * dx, 99, 8 + 7 * dz, spark)
            world.setBlock(8 + 2 * dx, 101, 8 + 7 * dz, spark)
        }
        // LimboAPI adds the neighbouring chunks. Only this one contains visible blocks.
        world.getChunkOrNew(8, 8).fillBlockLight(13)
        return factory.createLimbo(world)
            .setName("PackLobby")
            .setWorldTime(NIGHT)
            .setGameMode(GameMode.ADVENTURE)
            .setViewDistance(2)
    }
}
