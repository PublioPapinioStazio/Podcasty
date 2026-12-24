package org.ppstazio.podcasty

/** Com'è andata con un podcast. */
enum class Result { ALREADY_OK, CHANGED, FAILED }

data class Outcome(val title: String, val result: Result, val detail: String? = null)

/** Il riepilogo di una sequenza. [stopReason] è null se è arrivata in fondo. */
data class Report(val outcomes: List<Outcome>, val stopReason: String?) {
    fun count(result: Result) = outcomes.count { it.result == result }
    val success = stopReason == null && outcomes.isNotEmpty() && count(Result.FAILED) == 0
}

/** Il punto d'incontro fra la schermata e il servizio, che vivono nello stesso processo. */
object RunState {
    /** Il servizio, finché Android lo tiene collegato. */
    var service: PodcastService? = null
        set(value) {
            field = value
            onChange?.invoke()
        }

    /** Il riepilogo dell'ultima sequenza. */
    var report: Report? = null
        set(value) {
            field = value
            onChange?.invoke()
        }

    /** Avvisa la schermata, quando è visibile, che c'è qualcosa di nuovo da mostrare. */
    var onChange: (() -> Unit)? = null
}
