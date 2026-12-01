package com.veritas.localresearch.pipeline

/** Parameterzahl im Dateinamen: "Qwen3-1.7B", "Mixtral-8x7B", "Qwen1.5-MoE-A2.7B" oder "SmolLM2-360M" */
private val SIZE_MOE = Regex("(?i)(?<![0-9.a-z])([1-9][0-9]?)x([0-9]+(?:[.,][0-9]+)?)B(?![a-z])")
private val SIZE_B = Regex("(?i)(?<![0-9.])(?:A)?([0-9]+(?:[.,][0-9]+)?)B(?![a-z])")
private val SIZE_M = Regex("(?i)(?<![0-9a-z])([1-9][0-9]{1,2})M(?![a-z])")

/** Modellgroesse in Milliarden Parametern aus dem Dateinamen, null wenn sie nicht darin steht */
fun modelSizeB(name: String): Float? {
    SIZE_MOE.find(name)?.let { m ->
        val experts = m.groupValues[1].toFloatOrNull()
        val each = m.groupValues[2].replace(',', '.').toFloatOrNull()
        if (experts != null && each != null) return experts * each
    }
    // Alle Treffer pruefen (nicht nur den ersten) und die groesste Gesamtgroesse nehmen:
    // "Qwen3-30B-A3B" -> 30 (nicht die aktiven 3), ein ungueltiger erster Treffer blockiert spaetere nicht
    var best: Float? = null
    for (m in SIZE_B.findAll(name)) {
        // Vorangestellter Buchstabe nur erlaubt, wenn es 'A' (Active MoE wie A2.7B) oder kein Buchstabe ist
        val start = m.range.first
        val prev = if (start > 0) name[start - 1] else null
        if (prev == null || !prev.isLetter()) {
            val v = m.groupValues[1].replace(',', '.').toFloatOrNull() ?: continue
            if (best == null || v > best) best = v
        }
    }
    if (best != null) return best
    return SIZE_M.find(name)?.groupValues?.get(1)?.toFloatOrNull()?.div(1000f)
}

/** Mindestanteil gemeinsamer Wortpaare mit dem zitierten Quellsatz: streng bis 2.5B, lockerer darueber, 0.5 ohne Angabe */
fun wordingThreshold(name: String): Float {
    val size = modelSizeB(name) ?: return 0.5f
    return if (size <= 2.5f) 0.6f else 0.4f
}
