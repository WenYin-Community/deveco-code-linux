package org.deveco.code.session.ui.markdown

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.intellij.lang.Language
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
import com.intellij.openapi.project.Project
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.deveco.code.session.ui.LocalSessionFindItemId
import org.deveco.code.session.ui.LocalSessionFindState
import org.deveco.code.session.ui.drawFindHighlights
import org.deveco.code.session.ui.findHitReveal
import org.deveco.code.session.ui.findHitTap
import org.deveco.code.session.ui.messages.CODE_BLOCK_TEXT_HORIZONTAL_PADDING_DP
import org.deveco.code.session.ui.messages.CODE_BLOCK_TEXT_VERTICAL_PADDING_DP
import org.deveco.code.session.ui.messages.fenceFileExtension
import org.deveco.code.session.ui.messages.fenceLanguageId
import org.deveco.code.session.ui.messages.normalizeFenceLanguage
import org.deveco.code.session.ui.rememberFindHitLayout
import org.deveco.code.session.ui.selection.selectionTextBlock
import org.jetbrains.jewel.ui.component.Text
import java.awt.Font

@Composable
internal fun MarkdownCodeText(
    code: String,
    language: String?,
    wrapped: Boolean,
    modifier: Modifier = Modifier,
    project: Project? = null,
    findKey: String? = null,
    blockKey: String? = null,
    layoutState: MutableState<TextLayoutResult?> = rememberFindHitLayout(),
    horizontalScrollState: ScrollState = rememberScrollState(),
    viewportKey: String? = null,
) {
    val style = LocalMarkdownTheme.current.codeTextStyle
    val highlighted by produceState(AnnotatedString(code), code, language, project, style) {
        value = withContext(Dispatchers.Default) {
            highlightMarkdownCode(code, language, project)
        }
    }
    val findModifier = if (findKey != null) {
        Modifier
            .drawFindHighlights(layoutState, LocalSessionFindState.current, LocalSessionFindItemId.current, findKey)
            .findHitTap(findKey, layoutState)
            .findHitReveal(findKey, layoutState)
    } else {
        Modifier
    }
    val selectionModifier = Modifier.selectionTextBlock(blockKey, layoutState, viewportKey = viewportKey)
    val horizontalPadding = CODE_BLOCK_TEXT_HORIZONTAL_PADDING_DP.dp
    val verticalPadding = CODE_BLOCK_TEXT_VERTICAL_PADDING_DP.dp

    if (wrapped) {
        Box(modifier.padding(horizontal = horizontalPadding, vertical = verticalPadding)) {
            Text(
                text = highlighted,
                modifier = Modifier.fillMaxWidth().then(selectionModifier).then(findModifier),
                style = style,
                softWrap = true,
                onTextLayout = { layoutState.value = it },
            )
        }
        return
    }

    Box(modifier.horizontalScroll(horizontalScrollState)) {
        Box(Modifier.padding(horizontal = horizontalPadding, vertical = verticalPadding)) {
            Text(
                text = highlighted,
                modifier = Modifier.then(selectionModifier).then(findModifier),
                style = style,
                softWrap = false,
                onTextLayout = { layoutState.value = it },
            )
        }
    }
}

internal fun highlightMarkdownCode(code: String, language: String?, project: Project?): AnnotatedString {
    if (code.isEmpty()) return AnnotatedString("")
    return ApplicationManager.getApplication().runReadAction<AnnotatedString> {
        val highlighter = resolveSyntaxHighlighter(language, project) ?: return@runReadAction AnnotatedString(code)
        val scheme = EditorColorsManager.getInstance().globalScheme
        buildAnnotatedString {
            val lexer = highlighter.highlightingLexer
            var position = 0
            lexer.start(code)
            while (true) {
                val tokenType = lexer.tokenType ?: break
                val start = lexer.tokenStart.coerceIn(0, code.length)
                val end = lexer.tokenEnd.coerceIn(start, code.length)
                if (start > position) append(code, position, start)
                val attributes = highlighter.getTokenHighlights(tokenType)
                    .asSequence()
                    .mapNotNull { key -> scheme.getAttributes(key) }
                    .firstOrNull()
                if (attributes == null) {
                    append(code, start, end)
                } else {
                    pushStyle(
                        SpanStyle(
                            color = attributes.foregroundColor?.toComposeColor() ?: Color.Unspecified,
                            background = attributes.backgroundColor?.toComposeColor() ?: Color.Unspecified,
                            fontWeight = if (attributes.fontType and Font.BOLD != 0) FontWeight.Bold else null,
                            fontStyle = if (attributes.fontType and Font.ITALIC != 0) FontStyle.Italic else null,
                        ),
                    )
                    append(code, start, end)
                    pop()
                }
                position = end
                lexer.advance()
            }
            if (position < code.length) append(code, position, code.length)
        }
    }
}

private fun resolveSyntaxHighlighter(
    language: String?,
    project: Project?,
): com.intellij.openapi.fileTypes.SyntaxHighlighter? =
    runCatching {
        val candidates = listOfNotNull(
            language?.trim()?.lowercase()?.takeIf { it.isNotBlank() },
            fenceLanguageId(language),
            normalizeFenceLanguage(language).takeIf { it.isNotBlank() },
        ).distinct()
        candidates.firstNotNullOfOrNull { candidate ->
            val byLanguage = Language.findLanguageByID(candidate)?.let { resolved ->
                SyntaxHighlighterFactory.getSyntaxHighlighter(resolved, project, null)
            }
            byLanguage ?: run {
                val fileType = FileTypeManager.getInstance()
                    .getFileTypeByExtension(fenceFileExtension(candidate))
                SyntaxHighlighterFactory.getSyntaxHighlighter(fileType, project, null)
            }
        }
    }.getOrNull()

private fun java.awt.Color.toComposeColor() = Color(red, green, blue, alpha)
