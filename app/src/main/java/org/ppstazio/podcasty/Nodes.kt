package org.ppstazio.podcasty

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/** Ricerca, clic e scorrimento sui nodi che un'app espone all'accessibilità. */
object Nodes {

    /** Quanti livelli si risale, al massimo, per trovare l'elemento che riceve davvero il clic. */
    private const val MAX_CLIMB = 4

    /** Il nodo e tutti i suoi discendenti, nell'ordine in cui compaiono. */
    fun all(root: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence {
        yield(root)
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            yieldAll(all(child))
        }
    }

    fun byId(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? =
        root.findAccessibilityNodeInfosByViewId("${Spotify.PACKAGE}:id/$id").firstOrNull()

    fun byDescription(root: AccessibilityNodeInfo, prefix: String): AccessibilityNodeInfo? =
        all(root).firstOrNull { it.contentDescription?.startsWith(prefix) == true }

    fun byText(root: AccessibilityNodeInfo, text: String): AccessibilityNodeInfo? =
        all(root).firstOrNull { clean(it.text) == text }

    /** L'elemento cliccabile che contiene il nodo, o il nodo stesso se lo è già. */
    fun clickable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        repeat(MAX_CLIMB) {
            val candidate = current ?: return null
            if (candidate.isClickable) return candidate
            current = candidate.parent
        }
        return null
    }

    /**
     * Preme un elemento con l'azione di clic del nodo, mai con un tocco a coordinate: così non
     * si può premere per sbaglio quello che ci sta sopra, come la barra del player.
     */
    fun click(node: AccessibilityNodeInfo?): Boolean {
        val target = node?.let(::clickable) ?: return false
        return target.isEnabled && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    fun bounds(node: AccessibilityNodeInfo): Rect = Rect().also(node::getBoundsInScreen)

    /** Testo senza spazi in più: in Spotify qualche titolo finisce con uno spazio. */
    fun clean(text: CharSequence?): String =
        text?.toString()?.trim()?.replace(Regex("\\s+"), " ").orEmpty()
}
