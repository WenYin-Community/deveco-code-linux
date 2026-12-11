package org.deveco.code.acp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.promptUriToPath
import org.deveco.code.util.fileNameFromPath
import java.util.concurrent.CancellationException

internal fun Prompt.toHttpPromptParts(isCancelled: () -> Boolean = { false }): JsonArray {
    if (isCancelled()) throw CancellationException("Prompt materialization cancelled")
    return buildJsonArray {
        for (part in userVisibleParts) {
            if (isCancelled()) throw CancellationException("Prompt materialization cancelled")
            when (part) {
                is PromptPart.Text -> add(
                    buildJsonObject {
                        put("type", "text")
                        put("text", part.text)
                    },
                )

                is PromptPart.Image -> {
                    val data = part.cachedBase64Content ?: part.prepareBase64ContentFromSource(isCancelled)
                    val mime = part.mimeTypeForSend
                    add(
                        filePart(
                            url = "data:$mime;base64,$data",
                            filename = part.name,
                            mime = mime,
                        ),
                    )
                }

                is PromptPart.ResourceLink -> add(
                    filePart(
                        url = part.uri,
                        filename = part.name,
                        mime = "text/plain",
                    ),
                )

                is PromptPart.Resource.Text -> add(
                    buildJsonObject {
                        put("type", "text")
                        put("text", part.text)
                        putJsonObject("metadata") {
                            putJsonObject("deveco") {
                                put("uri", part.uri)
                            }
                        }
                    },
                )

                is PromptPart.Resource.Blob -> add(
                    filePart(
                        url = part.uri,
                        filename = part.name ?: fileNameFromPath(promptUriToPath(part.uri)).ifBlank { "file" },
                        mime = part.mimeType,
                    ),
                )
            }
        }
    }
}

private fun filePart(url: String, filename: String?, mime: String): JsonObject = buildJsonObject {
    put("type", "file")
    put("mime", mime)
    put("url", url)
    filename?.takeIf { it.isNotBlank() }?.let { put("filename", it) }
}
