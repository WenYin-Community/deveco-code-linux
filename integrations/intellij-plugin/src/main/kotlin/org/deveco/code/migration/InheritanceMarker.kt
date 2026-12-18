package org.deveco.code.migration

import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Marker for cross-IDE-version data inheritance, stored at
 * `<storageRoot>/state/ide-version-inheritance.json`.
 *
 * The storage root is per IDE version (`DevEcoStudio26.1` vs `DevEcoStudio26.0`),
 * so a marker present here means "this version already settled inheritance"
 * — absent means the version's first run has not settled it yet. Terminal
 * statuses (`migrated`, `noop`, `skipped`) stop every later startup at a one-file
 * read; retryable failures write NO marker on purpose (the next launch
 * re-attempts, e.g. after the user closed the old IDE holding the DB).
 *
 * Corruption self-heals like [MigrationStateStore]: any read failure is
 * "nothing marked" — the run is idempotent and rewrites the marker.
 */
class InheritanceMarker(private val markerFile: Path) {

    data class State(
        val status: String,
        val fromVersion: String? = null,
        val toVersion: String? = null,
        val sourceRoot: String? = null,
        val sessions: Long = 0,
        val loginOnly: Boolean = false,
        val at: Long = System.currentTimeMillis(),
    )

    private val mapper = ObjectMapper()

    fun read(): State? = try {
        val root = mapper.readTree(Files.readString(markerFile))
        State(
            status = root.path("status").asText(""),
            fromVersion = root.path("fromVersion").takeIf { it.isTextual }?.asText(),
            toVersion = root.path("toVersion").takeIf { it.isTextual }?.asText(),
            sourceRoot = root.path("sourceRoot").takeIf { it.isTextual }?.asText(),
            sessions = root.path("sessions").asLong(0),
            loginOnly = root.path("loginOnly").asBoolean(false),
            at = root.path("at").asLong(0),
        ).takeIf { it.status.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    fun write(state: State) {
        Files.createDirectories(markerFile.parent)
        val root = mapper.createObjectNode().apply {
            put("version", 1)
            put("status", state.status)
            state.fromVersion?.let { put("fromVersion", it) }
            state.toVersion?.let { put("toVersion", it) }
            state.sourceRoot?.let { put("sourceRoot", it) }
            put("sessions", state.sessions)
            put("loginOnly", state.loginOnly)
            put("at", state.at)
        }
        // Atomic write (temp + rename): a crash mid-write must never leave a
        // torn JSON that a later run would read as "no marker" while the
        // target is already populated — the rename lands whole or not at all.
        val tmp = Files.createTempFile(markerFile.parent, "ide-version-inheritance", ".tmp")
        try {
            Files.writeString(tmp, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root))
            try {
                Files.move(tmp, markerFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, markerFile, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}
