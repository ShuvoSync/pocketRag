package com.pocketrag.ui

import java.util.Locale

private const val KB = 1024.0
private const val MB = KB * 1024.0
private const val GB = MB * 1024.0

fun formatBytes(bytes: Long): String {
    val value = bytes.toDouble()
    return when {
        value >= GB -> String.format(Locale.US, "%.1f GB", value / GB)
        value >= MB -> String.format(Locale.US, "%.0f MB", value / MB)
        else -> String.format(Locale.US, "%.0f KB", value / KB)
    }
}

fun formatGb(gb: Double): String = String.format(Locale.US, "%.1f", gb)

fun formatParams(paramsB: Double): String =
    if (paramsB % 1.0 == 0.0) "${paramsB.toInt()}B" else "${paramsB}B"

fun formatRamGb(gb: Double): String =
    if (gb % 1.0 == 0.0) gb.toInt().toString() else gb.toString()
