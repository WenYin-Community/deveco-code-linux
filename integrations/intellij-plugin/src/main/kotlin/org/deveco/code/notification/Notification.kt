package org.deveco.code.notification

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

internal data class Notification(
    val notificationId: String,
    val title: String,
    val content: String,
    val publishTime: Long,
) {
    // Notifications are created while parsing the response on a worker thread.
    val balloonHtml = notificationBalloonHtml(content)
}

internal data class NotificationResponse(val items: List<Notification>) {
    fun unread(readIds: Set<String>): Map<String, Notification> = items
        .filterNot { it.notificationId in readIds }
        .associateBy { it.notificationId }
        .values
        .sortedWith(compareByDescending<Notification> { it.publishTime }.thenBy { it.title })
        .take(100)
        .associateBy { it.notificationId }

    companion object {
        fun parse(json: String): NotificationResponse {
            val root = JsonParser.parseString(json).asJsonObject
            require(root.get("code") == JsonPrimitive(200)) { "Notification request returned an unsuccessful status" }
            val body = requireNotNull(root.get("body")) { "Notification response is missing its body" }
            require(body.isJsonArray) { "Invalid notification response body" }
            return NotificationResponse(
                body.asJsonArray.map {
                    val obj = it.asJsonObject
                    val notificationId = obj.string("notificationId")
                    require(notificationId.isNotBlank()) { "notificationId must not be blank" }
                    Notification(notificationId, obj.string("title"), obj.string("content"), obj.publishTime())
                },
            )
        }
    }
}

internal data class NotificationState(val unread: Map<String, Notification> = emptyMap(), val language: String? = null)

private fun JsonObject.string(name: String): String {
    val value = requireNotNull(get(name)) { "Notification is missing $name" }
    require(value.isJsonPrimitive && value.asJsonPrimitive.isString) { "Notification field $name must be a string" }
    return value.asString
}

private fun JsonObject.publishTime(): Long {
    val time = requireNotNull(get("publishTime"))
    require(time.isJsonPrimitive && time.asJsonPrimitive.isNumber)
    return time.asBigDecimal.longValueExact().also { require(it in 0..9007199254740991L) }
}

/** The file lock keeps read updates atomic across IDE processes. */
internal class NotificationStore(private val directory: Path) {
    companion object {
        private val monitor = Any()
    }
    private val file = directory.resolve("notifications.json")

    fun loadReadIds(): Set<String> = transaction { readIds() }

    fun markRead(notificationId: String): Set<String> = transaction {
        val ids = readIds()
        if (notificationId in ids) return@transaction ids
        val next = ids + notificationId
        write(next)
        next
    }

    private fun readIds(): Set<String> {
        if (!Files.exists(file)) return emptySet()
        val json = Files.readString(file)
        val root = runCatching { JsonParser.parseString(json) }.getOrNull()
        if (root !is JsonArray) return emptySet()
        return root.mapNotNullTo(mutableSetOf()) {
            it.takeIf { it is JsonPrimitive && it.isString }?.asString?.takeIf(String::isNotBlank)
        }
    }

    private fun write(ids: Set<String>) {
        val root = JsonArray()
        ids.forEach { root.add(it) }
        val temporary = Files.createTempFile(directory, "notifications-", ".tmp")
        try {
            Files.writeString(temporary, root.toString())
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun <T> transaction(action: () -> T): T = synchronized(monitor) {
        Files.createDirectories(directory)
        FileChannel.open(
            directory.resolve("notifications.lock"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
        ).use { channel ->
            channel.lock().use { action() }
        }
    }
}
