package org.ppstazio.podcasty

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Ripete da solo quello che l'utente farebbe a mano in Spotify: apre la libreria, filtra per
 * podcast, scorre fino in fondo e poi, dall'ultimo al primo, apre ogni podcast e imposta
 * «Non terminati» e «Meno recenti».
 *
 * La sequenza non è guidata dagli eventi ma da un battito regolare: a ogni battito si guarda
 * cosa c'è davvero a schermo e si decide il passo successivo. Un podcast è a posto solo quando
 * lo dice la sua pagina, non perché si è premuto il tasto giusto.
 *
 * Convive con gli altri servizi di accessibilità del telefono: riceve eventi solo da Spotify,
 * agisce solo durante una propria sequenza e non può fare gesture.
 */
class PodcastService : AccessibilityService() {

    private enum class Step {
        IDLE, OPEN_LIBRARY, FILTER, TO_TOP, CHECK_SORT, SORT_SHEET, TO_BOTTOM,
        PICK, OPEN_SHOW, OPEN_SHEET, CHOOSE, CONFIRM, BACK_TO_LIST
    }

    private val handler = Handler(Looper.getMainLooper())
    private var step = Step.IDLE
    private var stepStart = 0L
    private var lastClick = 0L
    private var lastSeenSpotify = 0L
    private var spotifySeen = false

    /** I podcast incontrati scorrendo, nell'ordine dell'elenco: chiave e titolo. */
    private val known = LinkedHashMap<String, String>()
    private val outcomes = LinkedHashMap<String, Outcome>()
    private val attempts = HashMap<String, Int>()
    private var pass = 1
    private var failuresInARow = 0
    private var current: Row? = null
    private var currentStart = 0L
    private var changed = false

    /** Quale valore si sta impostando: vero il filtro, falso l'ordinamento. */
    private var choosingFilter = true
    private var backPresses = 0
    private var lastLayout: String? = null

    /** Finestra invisibile che tiene acceso lo schermo durante la sequenza; null se non c'è. */
    private var keepScreenOnView: View? = null

    private val tick = object : Runnable {
        override fun run() {
            if (step == Step.IDLE) return
            try {
                advance()
            } catch (e: RuntimeException) {
                Log.e(TAG, "errore nel passo $step", e)
                finish(getString(R.string.stop_error), comeBack = true)
            }
            if (step != Step.IDLE) handler.postDelayed(this, POLL_MS)
        }
    }

    // ===== Ciclo di vita del servizio =====

    override fun onServiceConnected() {
        super.onServiceConnected()
        RunState.service = this
        Log.i(TAG, "servizio collegato")
    }

    /** Qui non si fa niente: la sequenza guarda lo schermo a ogni battito. */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = interrupted()

    override fun onUnbind(intent: Intent?): Boolean {
        interrupted()
        RunState.service = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        interrupted()
        RunState.service = null
        super.onDestroy()
    }

    private fun interrupted() {
        if (isRunning) finish(getString(R.string.stop_service), comeBack = false)
    }

    // ===== Avvio e fine =====

    val isRunning get() = step != Step.IDLE

    /** Avvia la sequenza. Restituisce null se è partita, altrimenti il motivo per cui non può. */
    fun start(): String? {
        if (isRunning) return getString(R.string.error_running)
        val launch = packageManager.getLaunchIntentForPackage(Spotify.PACKAGE)
            ?: return getString(R.string.error_no_spotify)
        // Prima lo schermo: senza, una sequenza più lunga del tempo di standby si fermerebbe a metà.
        if (!keepScreenOn()) return getString(R.string.error_screen)

        known.clear()
        outcomes.clear()
        attempts.clear()
        pass = 1
        failuresInARow = 0
        current = null
        backPresses = 0
        spotifySeen = false
        RunState.report = null
        enter(Step.OPEN_LIBRARY)
        lastSeenSpotify = now()
        Log.i(TAG, "avvio")
        startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        handler.post(tick)
        return null
    }

    /**
     * Unico punto di fine, da cui passano tutti i casi: sequenza completata, fallita,
     * interrotta dall'utente, servizio spento. È qui che lo schermo torna libero di spegnersi.
     */
    private fun finish(stopReason: String?, comeBack: Boolean) {
        handler.removeCallbacks(tick)
        step = Step.IDLE
        releaseScreen()
        for ((key, title) in known) {
            if (stopReason == null && key !in outcomes) {
                outcomes[key] = Outcome(title, Result.FAILED, getString(R.string.fail_not_reached))
            }
        }
        val report = Report(outcomes.values.toList(), stopReason)
        RunState.report = report
        Log.i(TAG, "fine: ${report.count(Result.ALREADY_OK)} già a posto, " +
                "${report.count(Result.CHANGED)} impostati, ${report.count(Result.FAILED)} falliti" +
                (stopReason?.let { ", fermata: $it" } ?: ""))
        if (comeBack) {
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
    }

    // ===== Battito =====

    private fun advance() {
        // A schermo spento Android può dare ancora Spotify come finestra attiva: si guarda prima.
        if (!getSystemService(PowerManager::class.java).isInteractive) {
            finish(getString(R.string.stop_screen_off), comeBack = false)
            return
        }
        val root = readScreen()
        if (root == null || root.packageName != Spotify.PACKAGE) {
            whileAway()
            return
        }
        spotifySeen = true
        lastSeenSpotify = now()
        val screen = SpotifyScreen(root)
        if (current != null && step != Step.BACK_TO_LIST && now() - currentStart > SHOW_TIMEOUT_MS) {
            fail(screen, getString(R.string.fail_timeout))
            return
        }
        when (step) {
            Step.OPEN_LIBRARY -> openLibrary(screen)
            Step.FILTER -> filter(screen)
            Step.TO_TOP -> toTop(screen)
            Step.CHECK_SORT -> checkSort(screen)
            Step.SORT_SHEET -> sortSheet(screen)
            Step.TO_BOTTOM -> toBottom(screen)
            Step.PICK -> pick(screen)
            Step.OPEN_SHOW -> openShow(screen)
            Step.OPEN_SHEET -> openSheet(screen)
            Step.CHOOSE -> choose(screen)
            Step.CONFIRM -> confirm(screen)
            Step.BACK_TO_LIST -> backToList(screen)
            Step.IDLE -> Unit
        }
    }

    /**
     * La finestra attiva, riletta da capo: a decidere se un podcast è a posto dev'essere
     * quello che c'è a schermo adesso, non una copia conservata da Android.
     */
    private fun readScreen() = run {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) clearCache()
        rootInActiveWindow
    }

    /**
     * Spotify non è in primo piano. All'inizio le si lascia il tempo di aprirsi; dopo, un
     * attimo è normale, ma se dura l'utente è andato altrove, e ci si ferma senza riportarlo
     * indietro.
     */
    private fun whileAway() {
        val tolerance = if (spotifySeen) AWAY_TOLERANCE_MS else LAUNCH_TIMEOUT_MS
        if (now() - lastSeenSpotify < tolerance) return
        val reason = if (spotifySeen) R.string.stop_away else R.string.stop_no_launch
        finish(getString(reason), comeBack = false)
    }

    // ===== Preparazione della libreria =====

    private fun openLibrary(screen: SpotifyScreen) {
        // Un foglio lasciato aperto, o il player a schermo intero che nasconde la barra in basso.
        val covered = screen.outsideSheet != null || screen.sortSheet != null
                || screen.libraryTab == null
        if (!covered && screen.libraryTitle != null) {
            enter(Step.FILTER)
            return
        }
        if (prepareTimedOut(screen)) return
        if (!covered) {
            clickOnce(screen.libraryTab)
        } else if (canClick() && backPresses < MAX_BACK_PRESSES && now() - stepStart > SETTLE_MS) {
            backPresses++
            lastClick = now()
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
    }

    private fun filter(screen: SpotifyScreen) {
        if (screen.isPodcastFilterOn()) {
            enter(Step.TO_TOP)
            return
        }
        if (prepareTimedOut(screen)) return
        // Con un altro filtro attivo il chip «Podcast» non c'è: prima si annulla quello.
        clickOnce(screen.podcastChip ?: screen.clearFilter)
    }

    private fun toTop(screen: SpotifyScreen) {
        if (screen.viewOptions() != null) {
            enter(Step.CHECK_SORT)
            return
        }
        if (prepareTimedOut(screen)) return
        clickOnce(screen.libraryTitle)
    }

    private fun checkSort(screen: SpotifyScreen) {
        if (prepareTimedOut(screen)) return
        if (screen.sortSheet != null) return
        val options = screen.viewOptions() ?: return
        if (options.mode != Spotify.TEXT_LIST_MODE) {
            finish(getString(R.string.stop_grid), comeBack = true)
            return
        }
        if (options.sort == Spotify.TEXT_RECENTLY_UPDATED) {
            enter(Step.TO_BOTTOM)
            return
        }
        // Il foglio può comparire con un po' di ritardo rispetto al clic.
        if (canClick() && Nodes.click(screen.sortButton(options))) enter(Step.SORT_SHEET)
    }

    private fun sortSheet(screen: SpotifyScreen) {
        if (prepareTimedOut(screen)) return
        if (screen.sortSheet == null) {
            if (now() - stepStart > RECLICK_MS) enter(Step.CHECK_SORT)
            return
        }
        clickOnce(screen.recentlyUpdatedOption())
    }

    // ===== Elenco =====

    /** Scorre fino in fondo annotando i podcast: a fine sequenza si controlla che ci siano tutti. */
    private fun toBottom(screen: SpotifyScreen) {
        val rows = settledRows(screen)
        if (rows == null) {
            prepareTimedOut(screen)
            return
        }
        remember(rows)
        if (screen.isAtBottom()) {
            Log.i(TAG, "in fondo all'elenco: ${known.size} podcast")
            enter(Step.PICK)
        } else if (scroll(screen, forward = true)) {
            enter(Step.TO_BOTTOM)
        } else {
            prepareTimedOut(screen)
        }
    }

    /** Sceglie il podcast più in basso ancora da fare; se a schermo non ce n'è, risale. */
    private fun pick(screen: SpotifyScreen) {
        val rows = settledRows(screen)
        if (rows == null) {
            prepareTimedOut(screen)
            return
        }
        remember(rows)
        val next = rows.lastOrNull(::isPending)
        if (next != null) {
            open(next)
            return
        }
        if (screen.viewOptions() == null) {
            if (scroll(screen, forward = false)) enter(Step.PICK) else prepareTimedOut(screen)
            return
        }
        // In cima. Se manca qualcuno, o qualcuno è fallito, si fa un altro giro solo per loro.
        val pending = known.keys.count { key ->
            outcomes[key].let { it == null || it.result == Result.FAILED }
        }
        if (pending > 0 && pass < MAX_PASSES) {
            pass++
            Log.i(TAG, "giro $pass per $pending podcast")
            enter(Step.TO_BOTTOM)
        } else {
            finish(null, comeBack = true)
        }
    }

    private fun isPending(row: Row): Boolean {
        val outcome = outcomes[row.key] ?: return true
        return outcome.result == Result.FAILED && (attempts[row.key] ?: 0) < pass
    }

    private fun remember(rows: List<Row>) = rows.forEach { known.putIfAbsent(it.key, it.title) }

    private fun open(row: Row) {
        current = row
        currentStart = now()
        changed = false
        attempts[row.key] = pass
        enter(Step.OPEN_SHOW)
        if (Nodes.click(row.node)) lastClick = now()
    }

    /**
     * Le righe a schermo, ma solo se sono ferme: due battiti di fila devono vedere lo stesso
     * elenco nelle stesse posizioni. Durante uno scorrimento o un cambio pagina dà null.
     */
    private fun settledRows(screen: SpotifyScreen): List<Row>? {
        if (screen.libraryTitle == null) return null
        val rows = screen.rows()
        val layout = rows.joinToString { "${it.key}@${it.top}" }
        val settled = rows.isNotEmpty() && layout == lastLayout
        lastLayout = layout
        return rows.takeIf { settled }
    }

    private fun scroll(screen: SpotifyScreen, forward: Boolean): Boolean {
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        return screen.list()?.performAction(action) == true
    }

    // ===== Un podcast =====

    private fun openShow(screen: SpotifyScreen) {
        val row = current ?: return
        val title = screen.showTitle()
        val state = screen.sortFilter()
        if (screen.libraryTitle == null && title == row.title && state != null) {
            if (state.ok) succeed() else change(state)
            return
        }
        if (stepTimedOut()) {
            fail(screen, getString(when {
                screen.libraryTitle != null -> R.string.fail_not_opened
                title != row.title -> R.string.fail_wrong_page
                else -> R.string.fail_no_filters
            }))
        } else if (screen.libraryTitle != null && canClick()) {
            // Ancora sull'elenco: il clic non è stato raccolto. La riga si ricerca, perché
            // quella di prima può non esistere più.
            clickOnce(screen.rows().firstOrNull { it.key == row.key }?.node)
        }
    }

    private fun change(state: SortFilter) {
        choosingFilter = !state.filterOk
        enter(Step.OPEN_SHEET)
    }

    private fun openSheet(screen: SpotifyScreen) {
        if (screen.unplayedOption != null && screen.oldestOption != null) {
            enter(Step.CHOOSE)
            return
        }
        if (stepTimedOut()) fail(screen, getString(R.string.fail_no_sheet))
        else clickOnce(screen.sortFilterButton)
    }

    /** Ogni scelta chiude il foglio: se vanno cambiati tutti e due i valori, si torna qui due volte. */
    private fun choose(screen: SpotifyScreen) {
        val option = if (choosingFilter) screen.unplayedOption else screen.oldestOption
        if (Nodes.click(option)) {
            changed = true
            enter(Step.CONFIRM)
        } else if (stepTimedOut()) {
            fail(screen, getString(R.string.fail_no_sheet))
        }
    }

    /** Rilegge lo stato dalla pagina: fa fede quello, non il tasto premuto. */
    private fun confirm(screen: SpotifyScreen) {
        val state = if (screen.unplayedOption == null) screen.sortFilter() else null
        val applied = if (choosingFilter) state?.filterOk else state?.sortOk
        when {
            state != null && state.ok -> succeed()
            state != null && applied == true -> change(state)
            stepTimedOut() -> fail(screen, getString(R.string.fail_not_applied))
        }
    }

    private fun succeed() {
        val row = current ?: return
        record(Outcome(row.title, if (changed) Result.CHANGED else Result.ALREADY_OK))
        failuresInARow = 0
        enter(Step.BACK_TO_LIST)
    }

    private fun fail(screen: SpotifyScreen, reason: String) {
        val row = current ?: return
        Log.w(TAG, "a schermo nel passo $step: ${screen.describe()}")
        record(Outcome(row.title, Result.FAILED, reason))
        failuresInARow++
        if (failuresInARow >= MAX_FAILURES_IN_A_ROW) {
            finish(getString(R.string.stop_failures, MAX_FAILURES_IN_A_ROW), comeBack = true)
        } else {
            enter(Step.BACK_TO_LIST)
        }
    }

    private fun record(outcome: Outcome) {
        val key = current?.key ?: return
        outcomes[key] = outcome
        Log.i(TAG, "${outcomes.size}/${known.size} ${outcome.title}: ${outcome.result}" +
                (outcome.detail?.let { " ($it)" } ?: "") + " in ${now() - currentStart} ms")
    }

    private fun backToList(screen: SpotifyScreen) {
        if (screen.libraryTitle != null && screen.outsideSheet == null) {
            current = null
            enter(Step.PICK)
            return
        }
        if (prepareTimedOut(screen)) return
        clickOnce(screen.outsideSheet ?: screen.backButton ?: screen.libraryTab)
    }

    // ===== Tempi e clic =====

    private fun enter(next: Step) {
        if (next != step && next in PREPARATION) Log.i(TAG, "passo $next")
        step = next
        stepStart = now()
        lastClick = 0L
        lastLayout = null
    }

    private fun now() = SystemClock.elapsedRealtime()

    private fun stepTimedOut() = now() - stepStart > STEP_TIMEOUT_MS

    /** Senza la libreria pronta non si può proseguire con nessun podcast: ci si ferma. */
    private fun prepareTimedOut(screen: SpotifyScreen): Boolean {
        if (!stepTimedOut()) return false
        Log.w(TAG, "a schermo nel passo $step: ${screen.describe()}")
        finish(getString(R.string.stop_library), comeBack = true)
        return true
    }

    private fun canClick() = now() - lastClick > RECLICK_MS

    /** Preme, e non ripreme finché Spotify non ha avuto il tempo di reagire. */
    private fun clickOnce(node: AccessibilityNodeInfo?) {
        if (canClick() && Nodes.click(node)) lastClick = now()
    }

    // ===== Schermo acceso =====

    /**
     * Il telefono di solito va in standby dopo un minuto, molto meno di una sequenza. Una
     * finestra 1×1 trasparente, che non riceve tocchi né fuoco e non copre nulla, tiene acceso
     * lo schermo con FLAG_KEEP_SCREEN_ON.
     */
    private fun keepScreenOn(): Boolean {
        if (keepScreenOnView != null) return true
        val params = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSPARENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        val view = View(this)
        return try {
            getSystemService(WindowManager::class.java).addView(view, params)
            keepScreenOnView = view
            Log.i(TAG, "schermo tenuto acceso")
            true
        } catch (e: RuntimeException) {
            Log.w(TAG, "finestra per lo schermo acceso non creata", e)
            false
        }
    }

    private fun releaseScreen() {
        val view = keepScreenOnView ?: return
        keepScreenOnView = null
        try {
            getSystemService(WindowManager::class.java).removeView(view)
            Log.i(TAG, "schermo di nuovo libero di spegnersi")
        } catch (e: RuntimeException) {
            Log.w(TAG, "finestra per lo schermo acceso già rimossa", e)
        }
    }

    companion object {
        const val TAG = "Podcasty"

        /** Ogni quanto si guarda lo schermo. */
        private const val POLL_MS = 200L

        /** Quanto si aspetta un singolo passo prima di considerarlo fallito. */
        private const val STEP_TIMEOUT_MS = 8_000L

        /** Quanto si aspetta in tutto per un singolo podcast. */
        private const val SHOW_TIMEOUT_MS = 30_000L

        /** Quanto si lascia a Spotify per aprirsi, anche da chiusa. */
        private const val LAUNCH_TIMEOUT_MS = 15_000L

        /** Per quanto Spotify può sparire dal primo piano prima di dare l'utente per uscito. */
        private const val AWAY_TOLERANCE_MS = 4_000L

        /** Dopo quanto si può ripremere un elemento che non ha reagito. */
        private const val RECLICK_MS = 2_000L

        /** Quanto si lascia a una schermata appena aperta per completarsi. */
        private const val SETTLE_MS = 1_500L

        /** I passi che portano in fondo all'elenco: nel registro si vede dove ci si è fermati. */
        private val PREPARATION = setOf(
            Step.OPEN_LIBRARY, Step.FILTER, Step.TO_TOP, Step.CHECK_SORT, Step.SORT_SHEET, Step.TO_BOTTOM
        )

        private const val MAX_BACK_PRESSES = 3
        private const val MAX_PASSES = 2
        private const val MAX_FAILURES_IN_A_ROW = 3
    }
}
