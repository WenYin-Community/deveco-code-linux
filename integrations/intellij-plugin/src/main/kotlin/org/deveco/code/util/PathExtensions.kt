package org.deveco.code.util

import com.intellij.util.PathUtilRt

internal fun fileNameFromPath(path: String): String =
    PathUtilRt.getFileName(path).ifBlank { path }
