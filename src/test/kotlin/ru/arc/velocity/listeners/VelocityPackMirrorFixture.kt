package de.themoep.resourcepacksplugin.velocity.events

import java.util.UUID

/** Test-only public contract. The optional vendor JAR test loads its own event and pack classes. */
class ResourcePackSendEvent(val playerId: UUID, var pack: TestPack?, var isCancelled: Boolean = false)

enum class TestClientType { ORIGINAL, BEDROCK }

class TestPack(
    val parent: TestPack?,
    val name: String,
    val uuid: UUID?,
    val url: String?,
    var hash: String?,
    val localPath: String?,
    val formatArray: IntArray,
    val version: Int,
    val isRestricted: Boolean,
    val permission: String?,
    val type: TestClientType,
) {
    val variants = mutableListOf<TestPack>()
}
