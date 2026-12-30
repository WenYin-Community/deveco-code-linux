package org.deveco.code.skill.market

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/**
 * HTTP client for the OpenHarmony Matrix skill registry: tags, paged queries per tag id,
 * checksums, 302 zip download. Blocking by design — pooled threads only.
 */
internal object SkillMarketClient {
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(SkillMarketConfig.CONNECT_TIMEOUT_S))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    private val SAFE_NAME = Regex("[A-Za-z0-9._-]+")

    /** Test seam: overrides the marketplace base URL (local HttpServer tests). */
    internal var baseUrlForTest: String? = null

    /** An over-cap abort raised by [downloadZip] when the declared response is larger than [downloadZip]. */
    internal class PackageOverCapException(val declaredBytes: Long, val capBytes: Long) :
        RuntimeException("response declares $declaredBytes B, over the $capBytes B cap")

    /**
     * True when the declared response length is over the cap — the header-level
     * decision [downloadZip] aborts on. Absent Content-Length (chunked, -1) is
     * never over; a null cap disables the check. Pure for unit tests.
     */
    internal fun declaredOverCap(declaredBytes: Long, maxBytes: Long?): Boolean =
        maxBytes != null && declaredBytes > maxBytes

    /**
     * Counting file subscriber: the mid-stream cap for chunked responses (no
     * Content-Length to pre-check). Forwards bytes to the file subscriber until
     * the cap is exceeded, then cancels the subscription, fails the delegate with
     * the [PackageOverCapException] marker (the partial file is left for the
     * caller to delete — Windows may keep the channel open mid-subscriber).
     */
    private class CappedFileSubscriber(private val target: Path, private val maxBytes: Long) :
        HttpResponse.BodySubscriber<Path> {
        private val delegate = HttpResponse.BodySubscribers.ofFile(target)
        private var received = 0L
        private var subscription: java.util.concurrent.Flow.Subscription? = null
        private var failed = false

        override fun onSubscribe(s: java.util.concurrent.Flow.Subscription) {
            subscription = s
            delegate.onSubscribe(s)
        }

        override fun onNext(items: List<java.nio.ByteBuffer>) {
            if (failed) return
            received += items.sumOf { it.remaining().toLong() }
            if (received > maxBytes) {
                failed = true
                // Stop the transfer and surface the abort through the delegate's
                // body future (send() then throws, the caller unwraps the marker).
                runCatching { subscription?.cancel() }
                delegate.onError(PackageOverCapException(received, maxBytes))
                return
            }
            delegate.onNext(items)
        }

        override fun onError(throwable: Throwable) {
            if (!failed) delegate.onError(throwable)
        }

        override fun onComplete() {
            if (!failed) delegate.onComplete()
        }

        override fun getBody(): java.util.concurrent.CompletionStage<Path> = delegate.body
    }

    /** §Tags API: all skill tags; callers keep the HMOS/DevEco subset. */
    fun fetchSkillTags(): List<MarketTag> {
        val request = get("/api/model_base/model/tags?serviceType=skill", "Skill marketplace tags")
            .GET()
            .build()
        val data = businessData(send(request), "Skill marketplace tags")
        return data.array("skill").orEmpty()
            .mapNotNull { entry -> (entry as? JsonObject)?.let(::tag) }
            .filter { it.name in SkillMarketConfig.TARGET_TAG_NAMES }
    }

    /** One catalog page for exactly one tag id (tagIds is a body field, not a separate endpoint). */
    fun querySkills(tagId: String, keyword: String?, pageNum: Int): MarketPage {
        val body = buildJsonObject {
            put("pageNum", pageNum.coerceAtLeast(1))
            put("pageSize", SkillMarketConfig.PAGE_SIZE)
            put("keyword", keyword.orEmpty())
            put("tagIds", JsonArray(listOf(JsonPrimitive(tagId))))
        }
        val request = HttpRequest.newBuilder(uri("/api/registry/skill/skills"))
            .timeout(Duration.ofSeconds(SkillMarketConfig.API_TIMEOUT_S))
            .header("Content-Type", "application/json")
            .header("x-language", "zh_CN")
            .header("User-Agent", "DevEcoCode")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
            .build()
        val data = businessData(send(request), "Skill marketplace list")
        val skills = data.array("list").orEmpty()
            .mapNotNull { entry -> (entry as? JsonObject)?.let(::skill) }
        return MarketPage(skills, skills.size == SkillMarketConfig.PAGE_SIZE)
    }

    /** §Checksum API: zip sha256 + size for one skill (by enName). */
    fun fetchChecksum(enName: String): MarketChecksum {
        requireSafeName(enName)
        val request = get("/api/registry/skill/${encode(enName)}/checksum", "Skill marketplace checksum")
            .GET()
            .build()
        val data = businessData(send(request), "Skill marketplace checksum")
        return MarketChecksum(
            enName = data.str("enName") ?: enName,
            sha256 = data.str("sha256") ?: throw IOException("Skill marketplace checksum has no sha256"),
            size = data.long("size") ?: throw IOException("Skill marketplace checksum has no size"),
        )
    }

    /**
     * §Install API: streams the zip to [target] (must be an empty temp file).
     * [maxBytes] aborts the download when the response carries more bytes than
     * the cap: the Content-Length check runs when the headers arrive (before
     * [target] is even created, so a declared over-cap response never touches
     * the disk), and a counting subscriber covers chunked responses (no
     * Content-Length) mid-stream. Either way the abort surfaces as
     * [PackageOverCapException].
     */
    fun downloadZip(enName: String, target: Path, maxBytes: Long? = null) {
        requireSafeName(enName)
        val request = HttpRequest.newBuilder(uri("/api/registry/skill/${encode(enName)}/install?format=zip"))
            .timeout(Duration.ofSeconds(SkillMarketConfig.DOWNLOAD_TIMEOUT_S))
            .header("x-language", "zh_CN")
            .header("User-Agent", "DevEcoCode")
            .GET()
            .build()
        val handler = HttpResponse.BodyHandler<Path> { info ->
            val declared = info.headers().firstValueAsLong("Content-Length").orElse(-1L)
            if (declaredOverCap(declared, maxBytes)) {
                // declaredOverCap is true only for a non-null cap; !! mirrors that invariant.
                throw PackageOverCapException(declared, maxBytes!!)
            }
            if (maxBytes != null) {
                CappedFileSubscriber(target, maxBytes)
            } else {
                HttpResponse.BodySubscribers.ofFile(target)
            }
        }
        val response = try {
            client.send(request, handler)
        } catch (e: IOException) {
            // The client surfaces a handler-thrown over-cap abort as an IOException
            // wrapping our marker (verified empirically): rethrow the typed marker
            // so the caller can skip quietly instead of treating it as a network error.
            throw e.cause as? PackageOverCapException ?: e
        }
        if (response.statusCode() !in 200..299) {
            throw IOException("Skill download returned HTTP ${response.statusCode()}")
        }
        val contentType = response.headers().firstValue("content-type").orElse("")
        // zip/octet-stream are valid; an HTML/text body is an error page that
        // would install garbage bytes as a "skill".
        if (!contentType.contains("zip") && !contentType.contains("octet-stream")) {
            Files.deleteIfExists(target)
            throw IOException("Skill download returned an unexpected content type: $contentType")
        }
        if (!Files.isRegularFile(target) || Files.size(target) <= 0) {
            throw IOException("Skill download returned an empty package")
        }
    }

    private fun requireSafeName(enName: String) {
        require(isSafeName(enName)) {
            "Illegal marketplace skill name: $enName"
        }
    }

    /** enName doubles as a cache filename and an install directory name; anything else is rejected. */
    private fun isSafeName(enName: String): Boolean = SAFE_NAME.matches(enName) && enName != "." && enName != ".."

    private fun get(path: String, operation: String): HttpRequest.Builder = HttpRequest.newBuilder(uri(path))
        .timeout(Duration.ofSeconds(SkillMarketConfig.API_TIMEOUT_S))
        .header("x-language", "zh_CN")
        .header("User-Agent", "DevEcoCode")

    private fun uri(path: String): URI = URI.create((baseUrlForTest ?: SkillMarketConfig.BASE_URL) + path)

    private fun encode(name: String): String = URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20")

    private fun send(request: HttpRequest): JsonObject {
        val response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        if (response.statusCode() !in 200..299) {
            throw IOException("Skill marketplace request returned HTTP ${response.statusCode()}")
        }
        val parsed = try {
            Json.parseToJsonElement(response.body())
        } catch (e: Exception) {
            throw IOException("Skill marketplace request returned invalid JSON", e)
        }
        if (parsed !is JsonObject) throw IOException("Skill marketplace request returned an invalid response")
        return parsed
    }

    private fun businessData(root: JsonObject, operation: String): JsonObject {
        if (root.str("code") != SkillMarketConfig.SUCCESS_CODE) {
            throw IOException("$operation failed: ${root.str("message") ?: "unknown error"}")
        }
        return root.obj("data") ?: throw IOException("$operation returned no data")
    }

    private fun tag(value: JsonObject): MarketTag? {
        val id = value.str("id") ?: return null
        val name = value.str("name") ?: return null
        return MarketTag(id, name)
    }

    private fun skill(value: JsonObject): MarketSkill? {
        // id/enName are the dedupe and install keys — drop entries without them.
        val id = value.str("id") ?: return null
        val enName = value.str("enName") ?: return null
        // An illegal name would only fail later — after seizing the background
        // chain's op slot — so drop it at the door.
        if (!isSafeName(enName)) return null
        return MarketSkill(
            id = id,
            enName = enName,
            name = value.str("name")?.ifBlank { null } ?: enName,
            description = value.str("description") ?: "",
            latestVersion = value.str("latestVersion") ?: value.str("version"),
            download = value.long("download") ?: 0L,
            tags = value.array("tags").orEmpty()
                .mapNotNull { (it as? JsonObject)?.str("name") },
        )
    }

    private fun JsonObject.str(key: String): String? = this[key]
        ?.takeIf { it is JsonPrimitive }?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.long(key: String): Long? {
        val primitive = this[key]?.takeIf { it is JsonPrimitive }?.jsonPrimitive ?: return null
        return primitive.longOrNull ?: primitive.contentOrNull?.toLongOrNull()
    }

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.array(key: String): List<kotlinx.serialization.json.JsonElement>? =
        (this[key] as? JsonArray)?.toList()
}
