package de.kickrvoice

import java.util.Locale

fun fmt(d: Double): String =
    if (d % 1.0 == 0.0) d.toInt().toString() else String.format(Locale.GERMAN, "%.1f", d)

fun targetText(s: TrainerState): String =
    if (s.mode == Mode.ERG) "${s.targetWatts} Watt" else "Steigung ${fmt(s.gradePercent)} Prozent"
