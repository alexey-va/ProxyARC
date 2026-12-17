package ru.arc.telegram

import org.telegram.telegrambots.bots.DefaultBotOptions
import org.telegram.telegrambots.meta.api.objects.File
import org.telegram.telegrambots.meta.api.objects.Message
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI

internal const val MAX_BRIDGE_PHOTO_BYTES = 10 * 1024 * 1024

internal class TelegramBridgePhoto(val id: String, val name: String, val size: Long?)

// The SDK's file downloader omits the proxy context used by its Bot API requests.
internal fun TelegramBot.downloadBridgePhoto(file: File): ByteArray {
    require((file.fileSize ?: 0L) <= MAX_BRIDGE_PHOTO_BYTES)
    val proxy = if (options.proxyType == DefaultBotOptions.ProxyType.HTTP) {
        Proxy(Proxy.Type.HTTP, InetSocketAddress(options.proxyHost, options.proxyPort))
    } else Proxy.NO_PROXY
    val connection = URI.create(file.getFileUrl(botToken)).toURL().openConnection(proxy) as HttpURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 8_000
        connection.readTimeout = 15_000
        check(connection.responseCode == HttpURLConnection.HTTP_OK)
        val bytes = connection.inputStream.use { it.readNBytes(MAX_BRIDGE_PHOTO_BYTES + 1) }
        require(bytes.size in 1..MAX_BRIDGE_PHOTO_BYTES)
        return bytes
    } finally {
        connection.disconnect()
    }
}

internal fun Message.bridgePhoto(): TelegramBridgePhoto? {
    // Telegram provides several resolutions of one photo, not separate attachments.
    val sizes = photo.orEmpty()
    val best = sizes.filter { (it.fileSize ?: 0) <= MAX_BRIDGE_PHOTO_BYTES }
        .maxByOrNull { it.width.toLong() * it.height } ?: sizes.firstOrNull()
    if (best != null) return TelegramBridgePhoto(best.fileId, "photo.jpg", best.fileSize?.toLong())

    val image = document ?: return null
    val extension = when (image.mimeType?.lowercase()) {
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        else -> return null
    }
    return TelegramBridgePhoto(image.fileId, "photo.$extension", image.fileSize)
}
