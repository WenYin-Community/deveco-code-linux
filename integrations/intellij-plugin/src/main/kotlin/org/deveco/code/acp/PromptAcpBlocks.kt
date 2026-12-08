package org.deveco.code.acp

import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.EmbeddedResourceResource
import com.intellij.openapi.diagnostic.Logger
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.pathToPromptUri
import org.deveco.code.session.model.prompt.promptLineRange
import org.deveco.code.session.model.prompt.promptUriToPath
import org.deveco.code.util.fileNameFromPath
import java.util.concurrent.CancellationException

private val log = Logger.getInstance("org.deveco.code.acp.PromptAcpBlocks")

internal fun Prompt.toAcpBlocks(isCancelled: () -> Boolean = { false }): List<ContentBlock> {
    if (isCancelled()) throw CancellationException("Prompt materialization cancelled")
    return userVisibleParts.map { part ->
        when (part) {
            is PromptPart.Text -> ContentBlock.Text(part.text)

            is PromptPart.Image -> {
                val cached = part.cachedBase64Content
                if (cached == null) log.debug("ACP image cache miss, awaiting lazy preparation: ${part.name}")
                val data = cached ?: part.prepareBase64ContentFromSource(isCancelled)
                ContentBlock.Image(
                    data = data,
                    mimeType = part.mimeTypeForSend,
                    uri = part.path?.let(::pathToPromptUri),
                )
            }

            is PromptPart.ResourceLink -> ContentBlock.ResourceLink(
                name = part.name,
                uri = pathToPromptUri(part.uri, promptLineRange(part.uri)),
            )

            is PromptPart.Resource.Text -> ContentBlock.Resource(
                resource = EmbeddedResourceResource.TextResourceContents(
                    text = part.text,
                    uri = part.uri,
                    mimeType = part.mimeType,
                ),
            )

            // File attachments are references, not transport payloads. The backend
            // reads the path itself and applies its external-directory policy.
            is PromptPart.Resource.Blob -> ContentBlock.ResourceLink(
                name = part.name ?: fileNameFromPath(promptUriToPath(part.uri)).ifBlank { "file" },
                uri = part.uri,
            )
        }
    }
}
