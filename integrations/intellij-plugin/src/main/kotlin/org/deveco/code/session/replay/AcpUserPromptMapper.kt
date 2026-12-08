package org.deveco.code.session.replay

import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.EmbeddedResourceResource
import com.agentclientprotocol.model.Role
import org.deveco.code.session.media.PromptImageViewCache
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.prompt.PromptAudience
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.devecoContextUriTitle
import org.deveco.code.session.model.prompt.promptUriToPath
import org.deveco.code.util.fileNameFromPath
import java.util.Base64

internal object AcpUserPromptMapper {
    fun toPromptPart(block: ContentBlock, recorded: Prompt?): PromptPart? = when (block) {
        is ContentBlock.Text -> PromptPart.Text(
            text = block.text,
            audience = if (isAssistantOnly(block)) PromptAudience.ASSISTANT else PromptAudience.USER,
        )

        is ContentBlock.Image -> imagePart(block, recorded)

        is ContentBlock.ResourceLink -> PromptPart.ResourceLink(block.uri, block.name)

        is ContentBlock.Resource -> resourcePart(block)

        is ContentBlock.Audio -> null
    }

    private fun isAssistantOnly(content: ContentBlock.Text): Boolean {
        val audience = content.annotations?.audience ?: return false
        return audience.isNotEmpty() && Role.USER !in audience
    }

    private fun imagePart(block: ContentBlock.Image, recorded: Prompt?): PromptPart.Image {
        val fallback = recorded?.parts
            ?.filterIsInstance<PromptPart.Image>()
            ?.firstOrNull()
        val uriPath = block.uri?.let(::promptUriToPath).orEmpty()
        val path = fallback?.path ?: uriPath.takeIf { it.isNotBlank() }
        val image = PromptPart.Image(
            path = path,
            name = fallback?.name ?: path?.let(::fileNameFromPath).orEmpty().ifBlank { "image" },
            mimeType = fallback?.mimeType ?: block.mimeType,
        )
        runCatching { Base64.getDecoder().decode(block.data) }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?.let { bytes -> image.path?.let { PromptImageViewCache.put(it, bytes) } }
        if (block.data.isNotEmpty()) image.seedBase64Content(block.data)
        return image
    }

    private fun resourcePart(block: ContentBlock.Resource): PromptPart {
        val content = block.resource
        return when (content) {
            is EmbeddedResourceResource.TextResourceContents -> {
                val uri = content.uri
                val name = devecoContextUriTitle(uri)
                    ?: fileNameFromPath(promptUriToPath(uri))
                val mimeType = content.mimeType?.takeIf { it.isNotBlank() } ?: "text/plain"
                if (content.text.isEmpty()) {
                    PromptPart.ResourceLink(uri, name.ifBlank { "file" })
                } else {
                    PromptPart.Resource.Text(uri = uri, text = content.text, name = name, mimeType = mimeType)
                }
            }

            is EmbeddedResourceResource.BlobResourceContents -> {
                val uri = content.uri
                val mimeType = content.mimeType?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
                val name = fileNameFromPath(promptUriToPath(uri))
                if (content.blob.isEmpty()) {
                    PromptPart.ResourceLink(uri, name.ifBlank { "file" })
                } else {
                    PromptPart.Resource.Blob(
                        uri = uri,
                        name = name,
                        mimeType = mimeType,
                        base64Content = content.blob,
                    )
                }
            }
        }
    }
}
