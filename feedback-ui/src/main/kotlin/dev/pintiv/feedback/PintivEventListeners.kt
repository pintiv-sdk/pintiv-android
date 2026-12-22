package dev.pintiv.feedback

import dev.pintiv.feedback.ui.UiLog

/**
 * Who receives pintiv's events: the app's single [Pintiv.onEvent] and [Pintiv.onEventWithProperties] listeners (each
 * set replaces the previous one, as before), and the listeners pintiv's wrapper SDKs add beside them
 * ([Pintiv.addEventListener]), so a wrapper and the app both receive every event.
 *
 * Safe from any thread: the added listeners are an immutable list swapped under a lock, and [emit] reads one snapshot,
 * so a listener that adds or removes one (itself included) while an event is handed out changes only the next event.
 * Each listener runs on its own (see [emit]), and the others still run when one throws. At most [MAX_ADDED] added
 * listeners are kept; adding more is refused, never an old one dropped (a wrapper keeps its own).
 */
internal class PintivEventListeners {
    @Volatile
    private var listener: PintivEventListener? = null

    @Volatile
    private var propertiesListener: PintivEventPropertiesListener? = null

    @Volatile
    private var added: List<PintivEventPropertiesListener> = emptyList()

    private val lock = Any()

    /** [Pintiv.onEvent]'s listener: replaces the previous one; null stops it. */
    fun set(listener: PintivEventListener?) {
        this.listener = listener
    }

    /** [Pintiv.onEventWithProperties]'s listener: replaces the previous one; null stops it. */
    fun setWithProperties(listener: PintivEventPropertiesListener?) {
        propertiesListener = listener
    }

    /**
     * Adds [listener] beside the others. False when it was there already (by identity: it still runs once per event)
     * or when [MAX_ADDED] are there.
     */
    fun add(listener: PintivEventPropertiesListener): Boolean = synchronized(lock) {
        val now = added
        if (now.any { it === listener } || now.size >= MAX_ADDED) return false
        added = now + listener
        true
    }

    /** Removes [listener] (by identity). False when it wasn't there. */
    fun remove(listener: PintivEventPropertiesListener): Boolean = synchronized(lock) {
        val now = added
        val index = now.indexOfFirst { it === listener }
        if (index < 0) return false
        added = now.filterIndexed { i, _ -> i != index }
        true
    }

    /** How many listeners [add] holds. */
    val addedCount: Int get() = added.size

    /**
     * Hands [event] to every listener: the app's two first, then the added ones in the order they came.
     *
     * The app's listeners are the app's own code, so they run through [host] (the caller's: what they throw reaches the
     * app unchanged, never caught as pintiv's, never reported). A wrapper's added listener is caught on its own: one
     * that throws is dropped for that event (logged in debug builds), never reported as this SDK's error and never
     * turning feedback off, and the others still run.
     */
    fun emit(event: PintivEvent, properties: PintivEventProperties, host: (() -> Unit) -> Unit) {
        listener?.let { l -> host { l.onEvent(event) } }
        propertiesListener?.let { l -> host { l.onEvent(event, properties) } }
        for (l in added) {
            try {
                l.onEvent(event, properties)
            } catch (t: Throwable) {
                UiLog.w("a wrapper's event listener failed: ${t.javaClass.simpleName}")
            }
        }
    }

    companion object {
        /** The most listeners [add] keeps (pintiv's wrappers add one each). */
        const val MAX_ADDED: Int = 16
    }
}
