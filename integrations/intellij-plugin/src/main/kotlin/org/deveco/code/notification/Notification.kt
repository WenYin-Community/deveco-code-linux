package org.deveco.code.notification

import com.google.gson.GsonBuilder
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
    val read: Boolean = false,
) {
    // Notifications are created while loading the response or cache on a worker thread.
    val balloonHtml = notificationBalloonHtml(content)
}

private val notificationGson = GsonBuilder().disableHtmlEscaping().create()

internal data class NotificationTranslation(val title: String, val content: String)

internal data class CachedNotification(
    val publishTime: Long,
    val read: Boolean,
    val translations: Map<String, NotificationTranslation>,
)

internal data class NotificationResponse(val items: List<Notification>) {
    fun merge(previous: Map<String, CachedNotification>, language: String): Map<String, CachedNotification> {
        val merged = previous.toMutableMap()
        items.forEach { item ->
            val cached = merged[item.notificationId]
            merged[item.notificationId] = CachedNotification(
                item.publishTime,
                cached?.read == true || item.read,
                cached?.translations.orEmpty() + (language to NotificationTranslation(item.title, item.content)),
            )
        }
        return limitNotifications(merged)
    }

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

internal data class NotificationState(val items: List<Notification> = emptyList(), val language: String? = null) {
    val unread = items.filterNot { it.read }.associateBy { it.notificationId }
}

internal data class NotificationCache(val items: Map<String, CachedNotification> = emptyMap()) {
    fun forLanguage(language: String): NotificationState = NotificationState(
        items.mapNotNull { (notificationId, item) ->
            item.translations[language]?.let {
                Notification(notificationId, it.title, it.content, item.publishTime, item.read)
            }
        }.sortedWith(compareByDescending<Notification> { it.publishTime }.thenBy { it.title }),
        language,
    )
}

private fun limitNotifications(items: Map<String, CachedNotification>): Map<String, CachedNotification> = items
    .toList()
    .sortedWith(compareByDescending<Pair<String, CachedNotification>> { it.second.publishTime }.thenBy { it.first })
    .take(100)
    .toMap()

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

/** The file lock keeps incremental queries and read updates atomic across IDE processes. */
internal class NotificationStore(private val directory: Path) {
    companion object {
        private val monitor = Any()
    }
    private val file = directory.resolve("notifications.json")

    fun load(): NotificationCache = transaction { read() }

    fun save(response: NotificationResponse, language: String): NotificationCache = transaction {
        val next = NotificationCache(response.merge(read().items, language))
        write(next)
        next
    }

    fun markRead(notificationId: String): NotificationCache = transaction {
        val disk = read()
        val item = disk.items[notificationId] ?: return@transaction disk
        if (item.read) return@transaction disk
        val next = disk.copy(items = disk.items + (notificationId to item.copy(read = true)))
        write(next)
        next
    }

    private fun read(): NotificationCache = try {
        readDocument()
    } catch (_: RuntimeException) {
        NotificationCache()
    }

    private fun readDocument(): NotificationCache {
        if (!Files.exists(file)) return NotificationCache()
        val root = JsonParser.parseString(Files.readString(file)).asJsonObject
        val items = root.entrySet().associate { (notificationId, value) ->
            require(notificationId.isNotBlank())
            val obj = value.asJsonObject
            val read = requireNotNull(obj.get("read"))
            require(read.isJsonPrimitive && read.asJsonPrimitive.isBoolean)
            val translations = requireNotNull(obj.getAsJsonObject("translations")).entrySet()
                .associate { (language, value) ->
                    val translation = value.asJsonObject
                    language to NotificationTranslation(translation.string("title"), translation.string("content"))
                }
            require(translations.isNotEmpty())
            notificationId to CachedNotification(obj.publishTime(), read.asBoolean, translations)
        }
        val limited = NotificationCache(limitNotifications(items))
        if (items.size > 100) write(limited)
        return limited
    }

    private fun write(state: NotificationCache) {
        val temporary = Files.createTempFile(directory, "notifications-", ".tmp")
        try {
            Files.writeString(temporary, notificationGson.toJson(state.items))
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
