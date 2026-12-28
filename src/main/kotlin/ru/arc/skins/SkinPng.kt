package ru.arc.skins

import java.nio.ByteBuffer

internal const val MAX_SKIN_BYTES = 64 * 1024

/** Check the PNG header and Minecraft dimensions before submitting bytes to MineSkin. */
internal fun validSkinPng(bytes: ByteArray, allowLegacy: Boolean): Boolean {
    if (bytes.size !in 33..MAX_SKIN_BYTES) return false
    val header = ByteBuffer.wrap(bytes)
    if (header.long != 0x89504e470d0a1a0auL.toLong() || header.int != 13 || header.int != 0x49484452) return false
    if (header.int != 64) return false
    val height = header.int
    return height == 64 || height == 32 && allowLegacy
}
