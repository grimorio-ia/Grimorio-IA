package dev.nooir.desktop.net

import java.io.File

internal data class Uri(val file: File, val filename: String = file.name)
