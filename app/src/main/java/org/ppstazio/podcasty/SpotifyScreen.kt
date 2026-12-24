package org.ppstazio.podcasty

import android.view.accessibility.AccessibilityNodeInfo

/**
 * Tutto quello che Podcasty sa di com'è fatta Spotify: identificativi e testi. Se un
 * aggiornamento di Spotify cambia qualcosa, si corregge solo questo file.
 *
 * Collaudato con Spotify 9.2.10.3040 in italiano. La pagina di un podcast ha identificativi
 * stabili; la libreria no, e lì ci si orienta con i testi.
 */
object Spotify {
    const val PACKAGE = "com.spotify.music"

    // Pagina di un podcast
    const val ID_TITLE_EXPANDED = "cwp_header_title"
    const val ID_TITLE_COLLAPSED = "toolbar_title"
    const val ID_BACK = "back_button"
    const val ID_SORT_FILTER = "sort_filter"

    // Foglio «Filtra e ordina»
    const val ID_UNPLAYED = "unplayed"
    const val ID_OLDEST = "oldest"
    const val ID_OUTSIDE_SHEET = "touch_outside"
    const val TEXT_UNPLAYED = "Non terminati"
    const val TEXT_OLDEST = "Meno recenti"

    // Libreria
    const val DESC_LIBRARY_TAB = "La tua libreria, Scheda"
    const val DESC_LIBRARY_TITLE = "Titolo di La tua libreria"
    const val DESC_PODCAST_CHIP = "Podcast, mostra solo podcast"
    const val DESC_CLEAR_FILTER = "Annulla la selezione filtri"
    const val DESC_VIEW_OPTIONS = "Opzioni di visualizzazione"
    const val ID_SORT_SHEET = "bottom_sheet_content"
    const val TEXT_RECENTLY_UPDATED = "Aggiornati di recente"
    const val TEXT_LIST_MODE = "elenco"
    const val TEXT_ADD_PODCAST = "Aggiungi podcast"
    const val SEPARATOR = "•"
    val VIEW_OPTIONS =
        Regex("ordinamento attuale: (.+), modalità di visualizzazione attuale: (.+)$")

    /** Raccolte di Spotify, non podcast: hanno logiche proprie e non vanno toccate. */
    val SPECIAL_ROWS = setOf("I tuoi episodi", "Nuovi episodi")
}

/** Un podcast nell'elenco della libreria. */
class Row(val title: String, publisher: String, val top: Int, val node: AccessibilityNodeInfo) {
    /** Due podcast possono avere lo stesso titolo: a distinguerli è anche l'autore. */
    val key = "$title | $publisher"
}

/** Come si vede l'elenco della libreria: ordinamento e modalità (elenco o griglia). */
class ViewOptions(val sort: String, val mode: String)

/** I due valori scritti sul tasto dei filtri di un podcast, per esempio «Non terminati • Meno recenti». */
class SortFilter(text: String) {
    private val parts = text.split(Spotify.SEPARATOR).map { Nodes.clean(it) }
    val filterOk = Spotify.TEXT_UNPLAYED in parts
    val sortOk = Spotify.TEXT_OLDEST in parts
    val ok = filterOk && sortOk
}

/** Lettura della schermata di Spotify in un dato istante. */
class SpotifyScreen(private val root: AccessibilityNodeInfo) {

    // ===== Libreria =====

    val libraryTab get() = Nodes.byDescription(root, Spotify.DESC_LIBRARY_TAB)
    val libraryTitle get() = Nodes.byDescription(root, Spotify.DESC_LIBRARY_TITLE)
    val podcastChip get() = Nodes.byDescription(root, Spotify.DESC_PODCAST_CHIP)
    val clearFilter get() = Nodes.byDescription(root, Spotify.DESC_CLEAR_FILTER)

    fun isPodcastFilterOn(): Boolean =
        podcastChip?.let(Nodes::clickable)?.isChecked == true

    /** Presente solo in cima all'elenco: è la sua prima riga. */
    fun viewOptions(): ViewOptions? {
        val node = Nodes.byDescription(root, Spotify.DESC_VIEW_OPTIONS) ?: return null
        val match = Spotify.VIEW_OPTIONS.find(Nodes.clean(node.contentDescription)) ?: return null
        return ViewOptions(match.groupValues[1], match.groupValues[2])
    }

    /** Il tasto con scritto l'ordinamento attuale, che apre il foglio «Ordina per». */
    fun sortButton(options: ViewOptions): AccessibilityNodeInfo? =
        Nodes.byText(root, options.sort)

    val sortSheet get() = Nodes.byId(root, Spotify.ID_SORT_SHEET)

    fun recentlyUpdatedOption(): AccessibilityNodeInfo? =
        sortSheet?.let { Nodes.byText(it, Spotify.TEXT_RECENTLY_UPDATED) }

    /** L'elenco: fra gli elementi che scorrono, quello più alto. */
    fun list(): AccessibilityNodeInfo? =
        Nodes.all(root).filter { it.isScrollable }.maxByOrNull { Nodes.bounds(it).height() }

    /** Le righe a schermo, podcast e non: per ognuna i suoi testi. */
    private fun entries(): List<Pair<AccessibilityNodeInfo, List<String>>> {
        val list = list() ?: return emptyList()
        return (0 until list.childCount).mapNotNull { list.getChild(it) }.map { child ->
            child to Nodes.all(child).map { Nodes.clean(it.text) }.filter { it.isNotEmpty() }.toList()
        }
    }

    /**
     * I podcast a schermo, dall'alto in basso. Una riga tagliata dal bordo può mostrare solo il
     * titolo o solo la riga sotto: senza entrambi si salta, e la si ritrova intera scorrendo.
     */
    fun rows(): List<Row> = entries().mapNotNull { (child, texts) ->
        if (texts.size < 2) return@mapNotNull null
        val title = texts.first()
        val details = texts.last()
        if (title in Spotify.SPECIAL_ROWS && Spotify.SEPARATOR !in details) return@mapNotNull null
        val node = Nodes.all(child).firstOrNull { it.isClickable } ?: return@mapNotNull null
        val publisher = Nodes.clean(details.substringAfter(Spotify.SEPARATOR, ""))
        Row(title, publisher, Nodes.bounds(child).top, node)
    }

    fun isAtBottom(): Boolean = entries().any { (_, texts) -> Spotify.TEXT_ADD_PODCAST in texts }

    // ===== Pagina di un podcast =====

    fun showTitle(): String? {
        val node = Nodes.byId(root, Spotify.ID_TITLE_EXPANDED)
            ?: Nodes.byId(root, Spotify.ID_TITLE_COLLAPSED)
        return node?.let { Nodes.clean(it.text) }?.takeIf { it.isNotEmpty() }
    }

    val backButton get() = Nodes.byId(root, Spotify.ID_BACK)
    val sortFilterButton get() = Nodes.byId(root, Spotify.ID_SORT_FILTER)

    fun sortFilter(): SortFilter? =
        sortFilterButton?.text?.toString()?.takeIf { it.isNotBlank() }?.let(::SortFilter)

    // ===== Foglio «Filtra e ordina» =====

    val unplayedOption get() = Nodes.byId(root, Spotify.ID_UNPLAYED)
    val oldestOption get() = Nodes.byId(root, Spotify.ID_OLDEST)
    val outsideSheet get() = Nodes.byId(root, Spotify.ID_OUTSIDE_SHEET)

    /** Tutti i testi a schermo, per il registro quando qualcosa non si trova. */
    fun describe(): String = Nodes.all(root)
        .map { Nodes.clean(it.text ?: it.contentDescription) }
        .filter { it.isNotEmpty() }.joinToString(" / ")
}
