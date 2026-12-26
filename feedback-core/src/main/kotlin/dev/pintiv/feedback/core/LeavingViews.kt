package dev.pintiv.feedback.core

import android.view.View
import android.view.ViewGroup

/**
 * The children a ViewGroup still draws after they were removed, while their exit animation runs (its disappearing
 * children: a View animation on a removed child, a fragment's exit). They aren't among its children, so the view
 * walk reads them from the ViewGroup's own list (not public API). Where it can't be read (a version without it), the
 * walk goes on without them, as before, never refusing every screenshot there, and a debug build logs it once. A view a
 * Transition fades out after its removal is drawn from its parent's overlay, which Android doesn't let an app read:
 * the walk doesn't see it.
 */
internal object LeavingViews {
    @Volatile
    private var field: java.lang.reflect.Field? = null

    @Volatile
    private var looked = false

    /** At most this many are read per group. */
    private const val MAX = 64

    /**
     * [group]'s leaving children; empty when there are none or they can't be read (as before), null when there are
     * more than [MAX] (they can't all be visited: no screenshot).
     */
    fun of(group: ViewGroup): List<View>? {
        val out = ArrayList<View>()
        if (!addAll(out, disappearing(group))) return null
        return out
    }

    private fun addAll(out: ArrayList<View>, list: List<*>?): Boolean {
        if (list.isNullOrEmpty()) return true
        if (out.size + list.size > MAX) return false
        for (v in list) if (v is View) out.add(v)
        return true
    }

    private fun disappearing(group: ViewGroup): List<*>? = try {
        val f = reader()
        if (f == null) {
            unreadable("not found")
            null
        } else {
            f.get(group) as? List<*>
        }
    } catch (t: Throwable) {
        unreadable(t.javaClass.simpleName)
        null
    }

    @Volatile
    private var logged = false

    /** Debug builds only, once per process: the leaving children can't be read here, so the walk goes on without them. */
    private fun unreadable(why: String) {
        if (logged) return
        logged = true
        PintivLog.d("leaving children unreadable on API ${android.os.Build.VERSION.SDK_INT} ($why); screenshots go on without them")
    }

    /** Whether this device's leaving children can be read (device tests). */
    fun readable(): Boolean = reader() != null

    @Suppress("DiscouragedPrivateApi")
    private fun reader(): java.lang.reflect.Field? {
        if (!looked) {
            field = try {
                ViewGroup::class.java.getDeclaredField("mDisappearingChildren").apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            }
            looked = true
        }
        return field
    }
}
