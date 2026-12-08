package org.deveco.code.notification

import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path

internal enum class NotificationAgreement {
    ACCEPTED,
    NOT_SIGNED,
}

internal class StudioNotificationAgreement(private val file: Path) {
    // The Studio-launched CLI checks local consent and leaves remote signing to the host.
    fun status(): NotificationAgreement {
        val version = runCatching {
            JsonParser.parseString(Files.readString(file)).asJsonObject.get("version")
        }.getOrNull()
        if (version != JsonPrimitive(PRODUCT_AGREEMENT_VERSION)) return NotificationAgreement.NOT_SIGNED
        return NotificationAgreement.ACCEPTED
    }
}
