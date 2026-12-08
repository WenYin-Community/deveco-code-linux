package org.deveco.code.session.ui.messages

import org.deveco.code.session.model.command.CommandChoice
import org.deveco.code.session.model.command.CommandKind
import org.deveco.code.session.model.conversation.ConversationInput
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.prompt.PromptPart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UserCommandChipTest {
    private val commands = listOf(
        CommandChoice("explore", "", CommandKind.COMMAND),
        CommandChoice("general", "", CommandKind.COMMAND),
        CommandChoice("review", "", CommandKind.COMMAND),
        CommandChoice("hmos-design-to-arkts", "", CommandKind.SKILL),
        CommandChoice("customize-deveco", "", CommandKind.SKILL),
    )

    @Test
    fun `splits a skill command into chip and task text`() {
        val chip = userCommandChip("/hmos-design-to-arkts 做一个首页", commands)

        assertEquals("hmos-design-to-arkts", chip?.name)
        assertEquals("skill", chip?.icon)
        assertEquals("做一个首页", chip?.body)
    }

    @Test
    fun `renders the customize skill exactly as the composer does`() {
        val chip = userCommandChip("/customize-deveco 你好", commands)

        assertEquals("customize-deveco", chip?.name)
        assertEquals("skill", chip?.icon)
        assertEquals("你好", chip?.body)
    }

    @Test
    fun `falls back to the authored prompt when the echo is expanded`() {
        val prompt = Prompt(
            parts = listOf(PromptPart.Text("/explore 分析工程")),
            expandedTextSnapshot = "分析工程",
        )
        val item = ConversationItem.user(
            ConversationInput.fromPrompt("u1", prompt, createdAt = 0),
        )

        val chip = userCommandChip(item, commands)

        assertEquals("explore", chip?.name)
        assertEquals("panel-subagent", chip?.icon)
        assertEquals("分析工程", chip?.body)
    }

    @Test
    fun `renders subagent commands with the subagent icon`() {
        val chip = userCommandChip("/general\n检查构建失败", commands)

        assertEquals("general", chip?.name)
        assertEquals("panel-subagent", chip?.icon)
        assertEquals("检查构建失败", chip?.body)
    }

    @Test
    fun `keeps server commands on the terminal icon`() {
        val chip = userCommandChip("/review fix this", commands)

        assertEquals("review", chip?.name)
        assertEquals("panel-terminal", chip?.icon)
        assertEquals("fix this", chip?.body)
    }

    @Test
    fun `chip without arguments has empty body`() {
        val chip = userCommandChip("/review   ", commands)

        assertEquals("review", chip?.name)
        assertEquals("", chip?.body)
    }

    @Test
    fun `matches the command name case-insensitively`() {
        assertEquals("review", userCommandChip("/Review now", commands)?.name)
        assertEquals("review", userCommandChip("/REVIEW", commands)?.name)
    }

    @Test
    fun `preserves line breaks inside the task text`() {
        assertEquals("第一行\n第二行", userCommandChip("/explore 第一行\n第二行", commands)?.body)
    }

    @Test
    fun `ignores unknown slash tokens and plain text`() {
        assertNull(userCommandChip("/usr/local/bin missing", commands))
        assertNull(userCommandChip("/review", emptyList()))
        assertNull(userCommandChip("review this", commands))
        assertNull(userCommandChip("", commands))
        assertNull(userCommandChip("   ", commands))
    }
}
