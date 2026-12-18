package de.kickrvoice

import java.util.Locale
import kotlin.math.abs

sealed class Command {
    data class SetWatts(val watts: Int) : Command()
    data class SetGrade(val percent: Double) : Command()
    data class Adjust(val steps: Int) : Command()
    object Status : Command()
}

object CommandParser {
    /** true = Befehle zählen nur nach dem Weckwort, z. B. "Trainer 200 Watt". */
    const val REQUIRE_WAKE_WORD = false
    const val WAKE_WORD = "trainer"

    private val simple = mapOf(
        "null" to 0, "ein" to 1, "eins" to 1, "eine" to 1, "zwei" to 2, "drei" to 3, "vier" to 4,
        "fünf" to 5, "sechs" to 6, "sieben" to 7, "acht" to 8, "neun" to 9, "zehn" to 10,
        "elf" to 11, "zwölf" to 12, "dreizehn" to 13, "vierzehn" to 14, "fünfzehn" to 15,
        "sechzehn" to 16, "siebzehn" to 17, "achtzehn" to 18, "neunzehn" to 19, "zwanzig" to 20,
        "dreißig" to 30, "dreissig" to 30, "vierzig" to 40, "fünfzig" to 50, "sechzig" to 60,
        "siebzig" to 70, "achtzig" to 80, "neunzig" to 90, "hundert" to 100,
    )

    private val up = listOf("mehr", "stärker", "härter", "schwerer", "höher", "rauf", "hoch")
    private val down = listOf("weniger", "leichter", "weicher", "schwächer", "niedriger", "runter", "tiefer")

    fun parse(raw: String): Command? {
        var text = raw.lowercase(Locale.GERMAN).trim()
        if (REQUIRE_WAKE_WORD) {
            val i = text.indexOf(WAKE_WORD)
            if (i < 0) return null
            text = text.substring(i + WAKE_WORD.length).trim()
        }

        val number = findNumber(text)
        val watt = text.contains("watt")
        val grade = text.contains("prozent") || text.contains("steigung") || text.contains("gefälle")

        if (number != null && watt) return Command.SetWatts(number.toInt())
        if (number != null && grade) {
            val negative = text.contains("minus") || text.contains("gefälle") || number < 0
            return Command.SetGrade(if (negative) -abs(number) else number)
        }

        if (text.contains("status") || text.contains("wie viel")) return Command.Status

        val steps = if (text.contains("viel") || text.contains("deutlich")) 3 else 1
        return when {
            up.any { text.contains(it) } -> Command.Adjust(steps)
            down.any { text.contains(it) } -> Command.Adjust(-steps)
            else -> null
        }
    }

    private fun findNumber(text: String): Double? {
        Regex("""-?\d+(?:[.,]\d+)?""").find(text)?.value
            ?.replace(',', '.')?.toDoubleOrNull()?.let { return it }
        val tokens = text.split(Regex("[^a-zäöüß0-9]+")).filter { it.isNotEmpty() }
        for (t in tokens) germanNumber(t)?.let { return it.toDouble() }
        return null
    }

    /** Einfache Zahlwörter: "fünf", "zweihundertzwanzig", "dreiundzwanzig" … */
    private fun germanNumber(w: String): Int? {
        simple[w]?.let { return it }
        val h = w.indexOf("hundert")
        if (h >= 0) {
            val before = if (h == 0) 1 else (simple[w.substring(0, h)] ?: return null)
            val rest = w.substring(h + 7)
            val restValue = if (rest.isEmpty()) 0 else (germanNumber(rest) ?: return null)
            return before * 100 + restValue
        }
        val u = w.indexOf("und")
        if (u > 0) {
            val a = simple[w.substring(0, u)]
            val b = simple[w.substring(u + 3)]
            if (a != null && b != null && a < 10 && b >= 20) return a + b
        }
        return null
    }
}
