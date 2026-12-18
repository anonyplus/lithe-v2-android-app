package com.homeinfra.airplay2caster.ui

internal data class PairOutcome(val id: String, val name: String, val paired: Boolean, val message: String)

internal fun pairingLabel(busy: Boolean, selected: Int, results: List<PairOutcome>): String = when {
    busy -> "Pairing…"
    results.isEmpty() -> "Pair ($selected)"
    results.all { it.paired } -> "Done"
    else -> "Retry ($selected)"
}
