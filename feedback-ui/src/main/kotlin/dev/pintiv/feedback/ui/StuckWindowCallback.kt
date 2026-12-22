package dev.pintiv.feedback.ui

import android.app.Activity
import android.view.MotionEvent
import android.view.Window
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Where users may get stuck: the app's window's touches, seen before and after the app handles them.
 * [callback] is a dynamic proxy, as App Review's [PassThroughWindowCallback]: it hands every call to the app's own
 * callback [app] unchanged, nulls included (a proxy has no parameter checks of pintiv's that could throw into the app),
 * default methods and all. For a touch event, while [active], it asks [Hooks] around it: pintiv's part is guarded here,
 * the app's handling runs outside the guard, and an exception of the app's own callback reaches the app as before.
 * Put on a counting activity's window when it resumes; taken off when counting stops (or left as a plain pass-through
 * when another callback was put on top of it since). Main thread.
 */
internal class StuckWindowCallback(val app: Window.Callback, private val hooks: Hooks) : InvocationHandler {
    /** pintiv's part around a touch event. */
    interface Hooks {
        fun isCounting(): Boolean

        /** Before the app handles [event]: a pending tap to hand to [after], or null. */
        fun before(callback: StuckWindowCallback, event: MotionEvent): Any?

        fun after(pending: Any)
    }

    @Volatile
    var active: Boolean = true

    /** How many times the window's focus changed while this was on: a dialog or popup took it, or gave it back. */
    @Volatile
    var focusChanges: Int = 0
        private set

    /** The activity whose window this is (set when it's put on). */
    var activity: WeakReference<Activity>? = null

    /** What is installed as the window's callback. */
    val callback: Window.Callback = Proxy.newProxyInstance(
        Window.Callback::class.java.classLoader,
        arrayOf(Window.Callback::class.java),
        this,
    ) as Window.Callback

    override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
        if (method.declaringClass == Any::class.java) {
            return when (method.name) {
                "equals" -> proxy === args?.getOrNull(0)
                "hashCode" -> System.identityHashCode(proxy)
                else -> "StuckWindowCallback(${app.javaClass.name})"
            }
        }
        var pending: Any? = null
        when (method.name) {
            "dispatchTouchEvent" -> if (active) {
                val event = args?.getOrNull(0) as? MotionEvent
                if (event != null) {
                    // pintiv's own: an error here is reported (feedback turns off), and the touch goes on below.
                    pending = safelyOr<Any?>("stuck tap before", null) {
                        if (hooks.isCounting()) hooks.before(this, event) else null
                    }
                }
            }
            "onWindowFocusChanged" -> focusChanges++
        }
        // The app's own callback, outside pintiv's guard: once, its result returned unchanged.
        val result = try {
            if (args == null) method.invoke(app) else method.invoke(app, *args)
        } catch (e: InvocationTargetException) {
            // The app's own callback threw: the app gets its own exception, as without pintiv.
            throw e.targetException ?: e
        }
        // Never into the app: the app's own result is returned as it gave it.
        if (pending != null) safely("stuck tap after") { hooks.after(pending) }
        return result
    }
}
