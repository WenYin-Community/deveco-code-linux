package org.deveco.code.session.ui

import androidx.compose.runtime.staticCompositionLocalOf
import com.intellij.openapi.project.Project

internal val LocalMarkdownProject = staticCompositionLocalOf<Project?> { null }
