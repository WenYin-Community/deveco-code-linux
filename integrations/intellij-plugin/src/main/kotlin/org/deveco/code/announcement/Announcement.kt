package org.deveco.code.announcement

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

internal data class Announcement(
    val announcementId: String,
    val title: String,
    val content: String,
    val publishTime: Long,
    val read: Boolean = false,
) {
    // Announcements are created while loading the response or cache on a worker thread.
    val balloonHtml = announcementBalloonHtml(content)
}

private val announcementGson = GsonBuilder().disableHtmlEscaping().create()

internal data class AnnouncementTranslation(val title: String, val content: String)

internal data class CachedAnnouncement(
    val publishTime: Long,
    val read: Boolean,
    val translations: Map<String, AnnouncementTranslation>,
)

internal data class AnnouncementResponse(val items: List<Announcement>) {
    fun merge(previous: Map<String, CachedAnnouncement>, language: String): Map<String, CachedAnnouncement> {
        val merged = previous.toMutableMap()
        items.forEach { item ->
            val cached = merged[item.announcementId]
            merged[item.announcementId] = CachedAnnouncement(
                item.publishTime,
                cached?.read == true || item.read,
                cached?.translations.orEmpty() + (language to AnnouncementTranslation(item.title, item.content)),
            )
        }
        return limitAnnouncements(merged)
    }

    companion object {
        fun parse(json: String): AnnouncementResponse {
            val root = JsonParser.parseString(json).asJsonObject
            require(root.get("code") == JsonPrimitive(200)) { "Announcement request returned an unsuccessful status" }
            val body = requireNotNull(root.get("body")) { "Announcement response is missing its body" }
            require(body.isJsonArray) { "Invalid announcement response body" }
            return AnnouncementResponse(
                body.asJsonArray.map {
                    val obj = it.asJsonObject
                    val announcementId = obj.string("announcementId")
                    require(announcementId.isNotBlank()) { "announcementId must not be blank" }
                    Announcement(announcementId, obj.string("title"), obj.string("content"), obj.publishTime())
                },
            )
        }
    }
}

internal data class AnnouncementState(val items: List<Announcement> = emptyList(), val language: String? = null) {
    val unread = items.filterNot { it.read }.associateBy { it.announcementId }
}

internal data class AnnouncementCache(val items: Map<String, CachedAnnouncement> = emptyMap()) {
    fun forLanguage(language: String): AnnouncementState = AnnouncementState(
        items.mapNotNull { (announcementId, item) ->
            item.translations[language]?.let {
                Announcement(announcementId, it.title, it.content, item.publishTime, item.read)
            }
        }.sortedWith(compareByDescending<Announcement> { it.publishTime }.thenBy { it.title }),
        language,
    )
}

private fun limitAnnouncements(items: Map<String, CachedAnnouncement>): Map<String, CachedAnnouncement> = items
    .toList()
    .sortedWith(compareByDescending<Pair<String, CachedAnnouncement>> { it.second.publishTime }.thenBy { it.first })
    .take(100)
    .toMap()

private fun JsonObject.string(name: String): String {
    val value = requireNotNull(get(name)) { "Announcement is missing $name" }
    require(value.isJsonPrimitive && value.asJsonPrimitive.isString) { "Announcement field $name must be a string" }
    return value.asString
}

private fun JsonObject.publishTime(): Long {
    val time = requireNotNull(get("publishTime"))
    require(time.isJsonPrimitive && time.asJsonPrimitive.isNumber)
    return time.asBigDecimal.longValueExact().also { require(it in 0..9007199254740991L) }
}

/** The file lock keeps incremental queries and read updates atomic across IDE processes. */
internal class AnnouncementStore(private val directory: Path) {
    companion object {
        private val monitor = Any()
    }
    private val file = directory.resolve("announcements.json")

    fun load(): AnnouncementCache = transaction { read() }

    fun save(response: AnnouncementResponse, language: String): AnnouncementCache = transaction {
        val next = AnnouncementCache(response.merge(read().items, language))
        write(next)
        next
    }

    fun markRead(announcementId: String): AnnouncementCache = transaction {
        val disk = read()
        val item = disk.items[announcementId] ?: return@transaction disk
        if (item.read) return@transaction disk
        val next = disk.copy(items = disk.items + (announcementId to item.copy(read = true)))
        write(next)
        next
    }

    private fun read(): AnnouncementCache = try {
        readDocument()
    } catch (_: RuntimeException) {
        AnnouncementCache()
    }

    private fun readDocument(): AnnouncementCache {
        if (!Files.exists(file)) return AnnouncementCache()
        val root = JsonParser.parseString(Files.readString(file)).asJsonObject
        val items = root.entrySet().associate { (announcementId, value) ->
            require(announcementId.isNotBlank())
            val obj = value.asJsonObject
            val read = requireNotNull(obj.get("read"))
            require(read.isJsonPrimitive && read.asJsonPrimitive.isBoolean)
            val translations = requireNotNull(obj.getAsJsonObject("translations")).entrySet()
                .associate { (language, value) ->
                    val translation = value.asJsonObject
                    language to AnnouncementTranslation(translation.string("title"), translation.string("content"))
                }
            require(translations.isNotEmpty())
            announcementId to CachedAnnouncement(obj.publishTime(), read.asBoolean, translations)
        }
        val limited = AnnouncementCache(limitAnnouncements(items))
        if (items.size > 100) write(limited)
        return limited
    }

    private fun write(state: AnnouncementCache) {
        val temporary = Files.createTempFile(directory, "announcements-", ".tmp")
        try {
            Files.writeString(temporary, announcementGson.toJson(state.items))
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun <T> transaction(action: () -> T): T = synchronized(monitor) {
        Files.createDirectories(directory)
        FileChannel.open(
            directory.resolve("announcements.lock"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
        ).use { channel ->
            channel.lock().use { action() }
        }
    }
}
