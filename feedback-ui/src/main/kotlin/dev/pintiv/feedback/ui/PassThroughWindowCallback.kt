package dev.pintiv.feedback.ui

import android.view.MotionEvent
import android.view.Window
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * App Review's tap watcher: a [Window.Callback] ([callback], a dynamic proxy) that hands every call to
 * the app's own callback [app] unchanged, nulls included (a proxy has no parameter checks of pintiv's that could throw
 * into the app), default methods and all, and only shows the touches to [observer] first while [active]. It never
 * consumes, delays or changes an event; an exception of the app's own callback reaches the app as before.
 */
internal class PassThroughWindowCallback(
    val app: Window.Callback,
    private val observer: (MotionEvent) -> Unit,
) : InvocationHandler {
    @Volatile
    var active: Boolean = true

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
                else -> "PassThroughWindowCallback(${app.javaClass.name})"
            }
        }
        if (active && method.name == "dispatchTouchEvent") {
            val event = args?.getOrNull(0) as? MotionEvent
            // pintiv's own: an error here is reported (feedback turns off), and the touch goes on below whatever happened.
            if (event != null) safely("review tap watch") { observer(event) }
        }
        // The app's own callback, outside pintiv's guard: once, its result returned unchanged.
        return try {
            if (args == null) method.invoke(app) else method.invoke(app, *args)
        } catch (e: InvocationTargetException) {
            // The app's own callback threw: the app gets its own exception, as without pintiv.
            throw e.targetException ?: e
        }
    }
}
