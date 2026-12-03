package org.deveco.code.session.ui.messages

import com.intellij.ide.scratch.ScratchFileService
import com.intellij.ide.scratch.ScratchRootType
import com.intellij.lang.Language
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project

internal fun openCodeInScratch(project: Project, code: String, language: String?, fileNameHint: String? = null) {
    if (project.isDisposed) return

    val file = ScratchRootType.getInstance().createScratchFile(
        project,
        fenceScratchFileName(language, fileNameHint),
        fenceScratchLanguage(language, fileNameHint),
        code,
        ScratchFileService.Option.create_new_always,
    ) ?: return

    FileEditorManager.getInstance(project).openFile(file, true)
}

private fun fenceScratchLanguage(raw: String?, fileNameHint: String?): Language {
    val inferred = fenceLanguageFromFileName(fileNameHint)
    val candidates = listOfNotNull(
        fenceLanguageId(raw),
        normalizeFenceLanguage(raw).takeIf { it.isNotBlank() },
        fenceLanguageId(inferred),
        normalizeFenceLanguage(inferred).takeIf { it.isNotBlank() },
        "TEXT",
    ).distinct()

    return candidates.firstNotNullOfOrNull { Language.findLanguageByID(it) }
        ?: Language.ANY
}
