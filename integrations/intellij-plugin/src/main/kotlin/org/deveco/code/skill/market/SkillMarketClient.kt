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

    /** §Install API: streams the zip to [target] (must be an empty temp file). */
    fun downloadZip(enName: String, target: Path) {
        requireSafeName(enName)
        val request = HttpRequest.newBuilder(uri("/api/registry/skill/${encode(enName)}/install?format=zip"))
            .timeout(Duration.ofSeconds(SkillMarketConfig.DOWNLOAD_TIMEOUT_S))
            .header("x-language", "zh_CN")
            .header("User-Agent", "DevEcoCode")
            .GET()
            .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofFile(target))
        if (response.statusCode() !in 200..299) {
            throw IOException("Skill download returned HTTP ${response.statusCode()}")
        }
        val contentType = response.headers().firstValue("content-type").orElse("")
        // OBS serves the zip as application/zip; treat octet-stream as valid
        // too, but reject HTML/text bodies — those are error pages that
        // otherwise install garbage bytes as a "skill".
        if (!contentType.contains("zip") && !contentType.contains("octet-stream")) {
            Files.deleteIfExists(target)
            throw IOException("Skill download returned an unexpected content type: $contentType")
        }
        if (!Files.isRegularFile(target) || Files.size(target) <= 0) {
            throw IOException("Skill download returned an empty package")
        }
    }

    private fun requireSafeName(enName: String) {
        require(SAFE_NAME.matches(enName) && enName != "." && enName != "..") {
            "Illegal marketplace skill name: $enName"
        }
    }

    private fun get(path: String, operation: String): HttpRequest.Builder = HttpRequest.newBuilder(uri(path))
        .timeout(Duration.ofSeconds(SkillMarketConfig.API_TIMEOUT_S))
        .header("x-language", "zh_CN")
        .header("User-Agent", "DevEcoCode")

    private fun uri(path: String): URI = URI.create(SkillMarketConfig.BASE_URL + path)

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
