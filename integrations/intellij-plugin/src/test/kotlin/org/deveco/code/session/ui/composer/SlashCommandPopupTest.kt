package org.deveco.code.session.ui.composer

import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.command.CommandChoice
import org.deveco.code.session.model.command.CommandKind
import org.deveco.code.session.model.configuration.ModelChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the slash-command popup filtering of SlashCommandPopup.kt:
 * [computeSlashItems] client-command prefix and infix filtering, server-command
 * dedupe/sorting/tagging, description localization fallback, and the
 * "/models" sub-list (including the trailing-space rule: a trailing space
 * keeps command completions for every command except "models", where it
 * opens the model list instead).
 */
class SlashCommandPopupTest {

    private val noModels = emptyList<ModelChoice>()
    private val noCommands = emptyList<CommandChoice>()

    private fun model(id: String, name: String) = ModelChoice(id = id, name = name)

    // --- basic gating ---

    @Test
    fun testNonSlashTextYieldsNoItems() {
        assertTrue(computeSlashItems("hello", noModels, noCommands).isEmpty())
    }

    @Test
    fun testEmptyTextYieldsNoItems() {
        assertTrue(computeSlashItems("", noModels, noCommands).isEmpty())
    }

    // --- client commands ---

    @Test
    fun testBareSlashOffersBothClientCommands() {
        val items = computeSlashItems("/", noModels, noCommands)

        assertEquals(listOf("/compact", "/new"), items.map { it.displayText })
        assertTrue(items.all { it.kind == SlashItemKind.COMMAND })
        assertEquals(listOf("compact", "new"), items.map { it.payload })
    }

    @Test
    fun testClientCommandFilterByPrefix() {
        assertEquals("/compact", computeSlashItems("/c", noModels, noCommands).single().displayText)
        assertEquals("/new", computeSlashItems("/n", noModels, noCommands).single().displayText)
        assertTrue(computeSlashItems("/x", noModels, noCommands).isEmpty())
    }

    @Test
    fun testLeadingWhitespaceIsIgnored() {
        assertEquals("/compact", computeSlashItems("  /c", noModels, noCommands).single().displayText)
    }

    // --- server commands ---

    @Test
    fun testServerCommandsAreSortedByKindAndTagged() {
        val commands = listOf(
            CommandChoice("zz-mcp", "mcp-desc", CommandKind.MCP),
            CommandChoice("zz-skill", "skill-desc", CommandKind.SKILL),
            CommandChoice("zz-cmd", "cmd-desc", CommandKind.COMMAND),
        )

        val items = computeSlashItems("/zz", noModels, commands)

        assertEquals(listOf("/zz-cmd", "/zz-skill", "/zz-mcp"), items.map { it.displayText })
        assertTrue(items.all { it.kind == SlashItemKind.SERVER_COMMAND })
        assertEquals(listOf(null, "Skill", "MCP"), items.map { it.tag })
    }

    @Test
    fun testServerCommandMatchingClientNameIsExcluded() {
        val commands = listOf(CommandChoice("compact", "server-compact", CommandKind.COMMAND))

        val items = computeSlashItems("/compact", noModels, commands)

        assertEquals(1, items.size)
        assertEquals(SlashItemKind.COMMAND, items.single().kind)
    }

    @Test
    fun testKnownServerCommandDescriptionIsLocalized() {
        val commands = listOf(CommandChoice("review", "fallback", CommandKind.COMMAND))

        val item = computeSlashItems("/review", noModels, commands).single()

        assertEquals(MyMessageBundle.message("slash.command.review.desc"), item.description)
    }

    @Test
    fun testSubagentCommandsUseLocalizedDescriptionsAndIcon() {
        val commands = listOf(
            CommandChoice("explore", "fallback-explore", CommandKind.COMMAND),
            CommandChoice("general", "fallback-general", CommandKind.COMMAND),
        )

        val items = computeSlashItems("/", noModels, commands)
        val explore = items.first { it.payload == "explore" }
        val general = items.first { it.payload == "general" }

        assertEquals(MyMessageBundle.message("slash.command.explore.desc"), explore.description)
        assertEquals(MyMessageBundle.message("slash.command.general.desc"), general.description)
        assertEquals("panel-subagent", explore.toComposerSlashCommand()?.icon)
        assertEquals("panel-subagent", general.toComposerSlashCommand()?.icon)
        assertTrue(explore.isAgentCommand())
        assertTrue(general.isAgentCommand())
    }

    @Test
    fun testSubagentCommandsHaveTheirOwnSection() {
        val commands = listOf(
            CommandChoice("explore", "fallback-explore", CommandKind.COMMAND),
            CommandChoice("general", "fallback-general", CommandKind.COMMAND),
            CommandChoice("review", "review-desc", CommandKind.COMMAND),
        )
        val items = computeSlashItems("/", noModels, commands)

        val sections = slashSections(items)
        val agents = sections.single { it.labelKey == "slash.section.agents" }
        val regular = sections.single { it.labelKey == "slash.section.commands" }

        assertEquals(
            listOf("explore", "general"),
            agents.indices.map { items[it].payload },
        )
        assertEquals(
            listOf("compact", "new", "review"),
            regular.indices.map { items[it].payload },
        )
    }

    @Test
    fun testUnknownServerCommandFallsBackToItsOwnDescription() {
        val commands = listOf(CommandChoice("zz-unknown", "fallback-desc", CommandKind.COMMAND))

        val item = computeSlashItems("/zz-unknown", noModels, commands).single()

        assertEquals("fallback-desc", item.description)
    }

    @Test
    fun testServerCommandFilterIsCaseInsensitive() {
        val commands = listOf(CommandChoice("Review", "fallback", CommandKind.COMMAND))

        val item = computeSlashItems("/rev", noModels, commands).single()

        assertEquals("/Review", item.displayText)
        assertEquals("Review", item.payload)
    }

    // --- trailing-space rule ---

    @Test
    fun testTrailingSpaceKeepsCompletionsForNonModelCommands() {
        val items = computeSlashItems("/compact ", noModels, noCommands)

        assertEquals(listOf("/compact"), items.map { it.displayText })
    }

    @Test
    fun testTrailingSpaceOnModelsOpensModelList() {
        val models = listOf(model("m1", "Claude Big"), model("m2", "GPT Wide"))

        val items = computeSlashItems("/models ", models, noCommands)

        assertEquals(listOf("Claude Big", "GPT Wide"), items.map { it.displayText })
        assertTrue(items.all { it.kind == SlashItemKind.MODEL })
        assertEquals(listOf("m1", "m2"), items.map { it.payload })
        assertEquals(
            MyMessageBundle.message("slash.command.model"),
            items.first().description,
        )
    }

    @Test
    fun testBareModelsCommandDoesNotOpenModelList() {
        val models = listOf(model("m1", "Claude"))

        assertTrue(computeSlashItems("/models", models, noCommands).isEmpty())
    }

    // --- model sub-list filtering ---

    @Test
    fun testModelFilterMatchesName() {
        val models = listOf(model("m1", "Claude Big"), model("m2", "GPT Wide"))

        val item = computeSlashItems("/models cla", models, noCommands).single()

        assertEquals("Claude Big", item.displayText)
    }

    @Test
    fun testModelFilterMatchesId() {
        val models = listOf(model("m1", "Claude Big"), model("anthropic/opus", "Opus"))

        val item = computeSlashItems("/models anthropic", models, noCommands).single()

        assertEquals("Opus", item.displayText)
    }

    @Test
    fun testModelFilterIsCaseInsensitive() {
        val models = listOf(model("m1", "Claude Big"))

        assertEquals(1, computeSlashItems("/models BIG", models, noCommands).size)
    }

    @Test
    fun testModelFilterNoMatchIsEmpty() {
        val models = listOf(model("m1", "Claude"))

        assertTrue(computeSlashItems("/models nomatch", models, noCommands).isEmpty())
    }

    @Test
    fun testUnknownCommandWithArgumentYieldsNoItems() {
        val models = listOf(model("m1", "Claude"))

        assertTrue(computeSlashItems("/compact extra", models, noCommands).isEmpty())
    }

    // --- TUI-parity infix and description matching ---

    private val skillCommands = listOf(
        CommandChoice("hmos-arkui-develop-skill", "ArkUI development guide", CommandKind.SKILL),
        CommandChoice("hmos-design-to-arkts", "Converts designs to ArkTS", CommandKind.SKILL),
        CommandChoice("hmos-dfx-analyzer", "HarmonyOS fault diagnosis", CommandKind.SKILL),
        CommandChoice("ui-verification-with-deeplink", "Deep link verification", CommandKind.SKILL),
        CommandChoice("gallery-tools", "Imports Pixmo galleries", CommandKind.SKILL),
        CommandChoice("goal", "Set a session goal", CommandKind.COMMAND),
    )

    @Test
    fun testInfixQueryMatchesCommandNames() {
        val items = computeSlashItems("/des", noModels, skillCommands)

        assertTrue("/hmos-design-to-arkts" in items.map { it.displayText })
    }

    @Test
    fun testPrefixHitsRankBeforeInfixHits() {
        val displays = computeSlashItems("/h", noModels, skillCommands).map { it.displayText }

        assertTrue(displays.indexOf("/hmos-dfx-analyzer") < displays.indexOf("/ui-verification-with-deeplink"))
    }

    @Test
    fun testDescriptionMatchesWhenNameDoesNot() {
        val items = computeSlashItems("/pixmo", noModels, skillCommands)

        assertEquals(listOf("/gallery-tools"), items.map { it.displayText })
    }

    @Test
    fun testGoalCommandMatchesInfixQuery() {
        assertEquals(listOf("/goal"), computeSlashItems("/goa", noModels, skillCommands).map { it.displayText })
    }

    @Test
    fun testBareSlashListsClientCommandsThenServerCommands() {
        val items = computeSlashItems("/", noModels, skillCommands)

        assertEquals(
            listOf(
                "/compact",
                "/new",
                "/goal",
                "/hmos-arkui-develop-skill",
                "/hmos-design-to-arkts",
                "/hmos-dfx-analyzer",
                "/ui-verification-with-deeplink",
                "/gallery-tools",
            ),
            items.map { it.displayText },
        )
    }

    @Test
    fun testInfixFilterIsCaseInsensitive() {
        val items = computeSlashItems("/DES", noModels, skillCommands)

        assertTrue("/hmos-design-to-arkts" in items.map { it.displayText })
    }

    @Test
    fun testFilteredListCapsAtTenItems() {
        val many = (1..12).map { CommandChoice("cmdx$it", "desc $it", CommandKind.COMMAND) }

        assertEquals(10, computeSlashItems("/x", noModels, many).size)
    }

    // --- composer chips ---

    @Test
    fun testSkillMapsToComposerChipWithoutSlash() {
        val commands = listOf(CommandChoice("qoder-desktop-pet-skill", "skill-desc", CommandKind.SKILL))

        val chip = computeSlashItems("/qoder", noModels, commands).single().toComposerSlashCommand()

        assertEquals("qoder-desktop-pet-skill", chip?.name)
        assertEquals("qoder-desktop-pet-skill", chip?.label)
        assertEquals("skill", chip?.icon)
    }

    @Test
    fun testServerCommandMapsToComposerChipWithSlash() {
        val commands = listOf(CommandChoice("review", "review-desc", CommandKind.COMMAND))

        val chip = computeSlashItems("/review", noModels, commands).single().toComposerSlashCommand()

        assertEquals("review", chip?.name)
        assertEquals("review", chip?.label)
        assertEquals("command", chip?.icon)
    }

    @Test
    fun testClientCommandDoesNotBecomeComposerChip() {
        val item = computeSlashItems("/compact", noModels, noCommands).single()

        assertEquals(null, item.toComposerSlashCommand())
    }

    @Test
    fun testComposerPromptKeepsCommandFirst() {
        val chip = ComposerSlashCommand("review", "review", "terminal")

        assertEquals("/review", buildComposerPrompt(chip, ""))
        assertEquals("/review fix this", buildComposerPrompt(chip, "  fix this  "))
        assertEquals("fix this", buildComposerPrompt(null, "  fix this  "))
    }

    @Test
    fun testBareAgentCommandRequiresTaskPrompt() {
        assertTrue(isBareAgentCommand("/explore"))
        assertTrue(isBareAgentCommand("  /explore   "))
        assertTrue(isBareAgentCommand("/general\n"))

        assertFalse(isBareAgentCommand("/explore 登录流程"))
        assertFalse(isBareAgentCommand("/general\n检查构建失败"))
        assertFalse(isBareAgentCommand("/review"))
        assertFalse(isBareAgentCommand("explore 登录流程"))
    }

    // --- recent section ---

    @Test
    fun testRecentSectionStaysVisibleWhenEmpty() {
        val sections = slashSections(computeSlashItems("/", noModels, noCommands))

        assertEquals("slash.section.recent", sections.first().labelKey)
        assertTrue(sections.first().indices.isEmpty())
    }

    @Test
    fun testRecentSectionMatchesStoredSkillKeyAndHistoryName() {
        val commands = listOf(CommandChoice("customize-deveco", "skill-desc", CommandKind.SKILL))
        val items = computeSlashItems("/", noModels, commands)

        val stored = slashSections(items, recentKeys = listOf("skill:customize-deveco"))
        val fromHistory = slashSections(items, recentKeys = listOf("command:customize-deveco"))

        assertEquals(listOf(2), stored.first().indices)
        assertEquals(listOf(2), fromHistory.first().indices)
    }
}
