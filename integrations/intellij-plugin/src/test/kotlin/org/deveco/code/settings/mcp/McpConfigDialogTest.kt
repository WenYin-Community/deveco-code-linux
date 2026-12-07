package org.deveco.code.settings.mcp

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.deveco.code.MyMessageBundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Plain unit tests for the add/edit dialog's pure validation halves:
 * [McpConfigDialog.collidingNameError] routes the project-shadow hint BEFORE
 * the generic duplicate error (every project name is also in existingNames,
 * so a duplicate-first order would leave the shadow branch unreachable), and
 * [McpConfigDialog.validateConfig] mirrors the FR-3 field rules.
 */
class McpConfigDialogTest {

    @Test
    fun projectShadowHintWinsOverGenericDuplicate() {
        val error = McpConfigDialog.collidingNameError(
            "shared",
            editingName = null,
            existingNames = setOf("shared", "plain"),
            projectNames = setOf("shared"),
        )
        assertEquals(MyMessageBundle.message("settings.mcp.err.projectShadow"), error)
    }

    @Test
    fun shadowHintAlsoAppliesToRenames() {
        val error = McpConfigDialog.collidingNameError(
            "projected",
            editingName = "alpha",
            existingNames = setOf("projected"),
            projectNames = setOf("projected"),
        )
        assertEquals(MyMessageBundle.message("settings.mcp.err.projectShadow"), error)
    }

    @Test
    fun duplicateFiresForNonProjectCollisions() {
        assertEquals(
            MyMessageBundle.message("settings.mcp.err.duplicate"),
            McpConfigDialog.collidingNameError("taken", "alpha", setOf("taken"), emptySet()),
        )
    }

    @Test
    fun collidingNameErrorPassesFreeAndUnchangedNames() {
        val existing = setOf("taken")
        assertNull(McpConfigDialog.collidingNameError("fresh", null, existing, emptySet()))
        assertNull(McpConfigDialog.collidingNameError("taken", "taken", existing, emptySet()))
    }

    @Test
    fun validateConfigAcceptsWellFormedEntries() {
        assertNull(
            McpConfigDialog.validateConfig(
                buildJsonObject {
                    put("type", "local")
                    put(
                        "command",
                        buildJsonArray {
                            add("npx")
                            add("-y")
                        },
                    )
                    put("timeout", 5000)
                },
            ),
        )
        assertNull(
            McpConfigDialog.validateConfig(
                buildJsonObject {
                    put("type", "remote")
                    put("url", "https://example.com/mcp")
                },
            ),
        )
    }

    @Test
    fun validateConfigRejectsBadTypes() {
        assertEquals(
            MyMessageBundle.message("settings.mcp.err.type"),
            McpConfigDialog.validateConfig(buildJsonObject { put("type", "weird") }),
        )
        assertEquals(
            MyMessageBundle.message("settings.mcp.err.type"),
            McpConfigDialog.validateConfig(buildJsonObject {}),
        )
    }

    @Test
    fun validateConfigRejectsBrokenLocalCommands() {
        val expected = MyMessageBundle.message("settings.mcp.err.command")
        assertEquals(expected, McpConfigDialog.validateConfig(buildJsonObject { put("type", "local") }))
        assertEquals(
            expected,
            McpConfigDialog.validateConfig(
                buildJsonObject {
                    put("type", "local")
                    put("command", buildJsonArray {})
                },
            ),
        )
        assertEquals(
            expected,
            McpConfigDialog.validateConfig(
                buildJsonObject {
                    put("type", "local")
                    put(
                        "command",
                        buildJsonArray {
                            add(" ")
                            add(JsonPrimitive(1))
                        },
                    )
                },
            ),
        )
    }

    @Test
    fun validateConfigRejectsBrokenRemoteUrlsAndTimeouts() {
        val urlError = MyMessageBundle.message("settings.mcp.err.url")
        assertEquals(urlError, McpConfigDialog.validateConfig(buildJsonObject { put("type", "remote") }))
        assertEquals(
            urlError,
            McpConfigDialog.validateConfig(
                buildJsonObject {
                    put("type", "remote")
                    put("url", "not a url")
                },
            ),
        )
        val timeoutError = MyMessageBundle.message("settings.mcp.err.timeout")
        assertEquals(
            timeoutError,
            McpConfigDialog.validateConfig(
                buildJsonObject {
                    put("type", "remote")
                    put("url", "https://x")
                    put("timeout", 0)
                },
            ),
        )
        assertEquals(
            timeoutError,
            McpConfigDialog.validateConfig(
                buildJsonObject {
                    put("type", "remote")
                    put("url", "https://x")
                    put("timeout", "abc")
                },
            ),
        )
    }

    @Test
    fun validateConfigRejectsRelativeUrlsLikeTheBackendSchema() {
        assertEquals(
            MyMessageBundle.message("settings.mcp.err.url"),
            McpConfigDialog.validateConfig(
                buildJsonObject {
                    put("type", "remote")
                    put("url", "/relative-path")
                },
            ),
        )
    }

    @Test
    fun validateConfigRejectsStringTimeoutsLikeTheBackendSchema() {
        assertEquals(
            MyMessageBundle.message("settings.mcp.err.timeout"),
            McpConfigDialog.validateConfig(
                buildJsonObject {
                    put("type", "remote")
                    put("url", "https://x")
                    put("timeout", "5000")
                },
            ),
        )
    }

    @Test
    fun validateConfigRejectsNonStringEnvironmentValues() {
        assertEquals(
            MyMessageBundle.message("settings.mcp.err.stringValues", "environment"),
            McpConfigDialog.validateConfig(
                buildJsonObject {
                    put("type", "remote")
                    put("url", "https://x")
                    put("environment", buildJsonObject { put("KEY", 1) })
                },
            ),
        )
    }
}
