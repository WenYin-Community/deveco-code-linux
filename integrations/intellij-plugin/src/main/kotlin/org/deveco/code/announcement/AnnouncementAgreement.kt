package org.deveco.code.announcement

import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path

internal enum class AnnouncementAgreement {
    ACCEPTED,
    NOT_SIGNED,
}

internal class StudioAnnouncementAgreement(private val file: Path) {
    // The Studio-launched CLI checks local consent and leaves remote signing to the host.
    fun status(): AnnouncementAgreement {
        val version = runCatching {
            JsonParser.parseString(Files.readString(file)).asJsonObject.get("version")
        }.getOrNull()
        if (version != JsonPrimitive(PRODUCT_AGREEMENT_VERSION)) return AnnouncementAgreement.NOT_SIGNED
        return AnnouncementAgreement.ACCEPTED
    }
}
