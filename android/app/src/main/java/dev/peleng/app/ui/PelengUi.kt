// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp

/** Visual tokens from docs/design/VISUAL-STYLE.md (VOID theme). */
object Tokens {
    val void = Color(0xFF000000)
    val raise = Color(0xFF141414)
    val line = Color(0xFF3A3A3A)
    val lineDim = Color(0xFF1F1F1F)
    val paper = Color(0xFFF5F5F5)
    val idle = Color(0xFF8A8A8A)
    val signal = Color(0xFFC6FF00)
    val path = Color(0xFF00ABF0)
    val glitch = Color(0xFFE23CD6)
    val warn = Color(0xFFF76802)
    val alarm = Color(0xFFF82A00)
    val deep = Color(0xFF8230A4)
}

enum class TrustStateUi(val code: Int, val label: String, val color: Color) {
    LOST(0, "НЕТ ПОЗИЦИИ", Tokens.alarm),
    HOLD(1, "ФИКС ОТКЛОНЁН", Tokens.glitch),
    DEAD_RECKONING(2, "ПО СКОРОСТИ", Tokens.warn),
    DEGRADED(3, "СИГНАЛ СЛАБЫЙ", Tokens.warn),
    TRUSTED(4, "ПЕЛЕНГ", Tokens.signal);

    companion object {
        fun of(code: Int): TrustStateUi = entries.firstOrNull { it.code == code } ?: LOST
    }
}

val Mono = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Tokens.paper)
val MonoSmall = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = Tokens.idle)
