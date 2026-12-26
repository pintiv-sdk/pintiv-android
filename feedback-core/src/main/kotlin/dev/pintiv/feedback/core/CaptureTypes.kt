@file:OptIn(PintivDebugApi::class, PintivCaptureInternalApi::class)

package dev.pintiv.feedback.core

/** Options for one capture. */
public class CaptureOptions private constructor(
    /** The output's long edge is at most this many pixels (capped at 1,600). Never upscaled. */
    public val maxLongEdge: Int,
    /** JPEG quality, 0–100. */
    public val jpegQuality: Int,
    /** The capture gives up and returns [UnavailableReason.TIMEOUT] after this long. */
    public val timeoutMillis: Long,
    /** Which capture path to use. Only the samples' measurements choose one; the SDK always uses [CapturePath.AUTO]. */
    @property:PintivDebugApi
    public val path: CapturePath,
    /** What capture hides: [ScreenshotHiding.STANDARD] unless pintiv's own feedback flow sets the project's level. */
    internal val hiding: ScreenshotHiding = ScreenshotHiding.STANDARD,
) {
    @OptIn(PintivDebugApi::class)
    @JvmOverloads
    public constructor(
        maxLongEdge: Int = MaskGeometry.MAX_LONG_EDGE,
        jpegQuality: Int = 80,
        timeoutMillis: Long = 3_000,
    ) : this(maxLongEdge, jpegQuality, timeoutMillis, CapturePath.AUTO)

    /**
     * Debug only: the same options with a forced capture path, so the paths of older Android versions can be measured
     * on a newer device. Not for apps.
     */
    @PintivDebugApi
    public constructor(
        path: CapturePath,
        maxLongEdge: Int = MaskGeometry.MAX_LONG_EDGE,
        jpegQuality: Int = 80,
        timeoutMillis: Long = 3_000,
    ) : this(maxLongEdge, jpegQuality, timeoutMillis, path)

    /**
     * pintiv's own feedback flow only: the same options at the project's Screenshot privacy level ([hiding]). Apps
     * don't use it: their captures always hide at [ScreenshotHiding.STANDARD].
     */
    @PintivCaptureInternalApi
    public fun withScreenshotHiding(hiding: ScreenshotHiding): CaptureOptions =
        CaptureOptions(maxLongEdge, jpegQuality, timeoutMillis, path, hiding)
}

/** Debug only: the capture paths, for the samples' measurements. Apps don't choose one. */
@PintivDebugApi
public enum class CapturePath {
    /** API 34+: [PIXEL_COPY_ALL]; API 26–33: [PIXEL_COPY_ACTIVITY]; API 24–25: [VIEW_DRAW]. */
    AUTO,

    /** API 34+ only: PixelCopy of every window, through the public `PixelCopy.Request.Builder.ofWindow(View)`. */
    PIXEL_COPY_ALL,

    /** API 26+: PixelCopy of the activity's own window; other windows (dialogs, pop-ups) drawn from their view trees. */
    PIXEL_COPY_ACTIVITY,

    /** Every window drawn from its view tree into a software canvas (no SurfaceView, TextureView or GL content). */
    VIEW_DRAW,
}

/** Debug only: how one window was captured. */
@PintivDebugApi
public enum class WindowMethod { PIXEL_COPY_VIEW, PIXEL_COPY_WINDOW, VIEW_DRAW }

/** Why a capture returned no screenshot. The feedback flow goes on text-only. */
public enum class UnavailableReason {
    /** [PintivSettings.isCaptureEnabled] is false, or pintiv caught an error of its own in this process ([PintivFailSafe.isTripped]). */
    DISABLED,

    /** Another capture is running. */
    BUSY,

    /** Not called on the main thread. */
    NOT_MAIN_THREAD,

    /** A visible window has FLAG_SECURE. pintiv never bypasses it. */
    SECURE_WINDOW,

    /** No visible window of the activity was found. */
    NO_WINDOW,

    /**
     * The masks couldn't be placed with certainty: the view walk's caps were reached, the screen kept moving (a list
     * still scrolling, a View animation still running, the keyboard still panning the window), or a window's pan
     * couldn't be read.
     */
    MASKING_FAILED,

    /** A window couldn't be copied or drawn. */
    COPY_FAILED,

    /** The capture took longer than [CaptureOptions.timeoutMillis]. */
    TIMEOUT,

    /** Encoding the JPEG failed. */
    ENCODE_FAILED,

    /** Anything else (out of memory, an unexpected error). */
    ERROR,
}

/** Debug only: the measurements of one capture, for the samples' measurements. */
@PintivDebugApi
public class CaptureStats internal constructor(
    /** The windows composited, back to front. */
    public val windowMethods: List<WindowMethod>,
    /** The masks painted, in output pixels. */
    public val masks: List<MaskRect>,
    /** Time spent on the main thread, in milliseconds (wall time: it counts time the thread waited for a CPU, too). */
    public val mainThreadMillis: Double,
    /** From the call to the result, in milliseconds. */
    public val totalMillis: Double,
    /** The most bitmap memory the capture held at once, in bytes. */
    public val peakBitmapBytes: Long,
    /**
     * The main thread's CPU time in the same steps as [mainThreadMillis], in milliseconds: the work itself, without the
     * time the thread waited (for a CPU, a lock or the garbage collector). -1 when the device doesn't give it.
     */
    public val mainThreadCpuMillis: Double = -1.0,
    /**
     * Windows that couldn't be drawn (a dialog showing an image a software canvas can't draw, on Android 8) and were
     * covered whole instead.
     */
    public val coveredWindows: Int = 0,
)

/** The result of [PintivCapture.capture]. */
public sealed class CaptureResult {
    /** A masked JPEG. Its pixels never existed unmasked outside the capture function's memory. */
    public class Success internal constructor(
        /** The JPEG's bytes. */
        public val jpeg: ByteArray,
        public val width: Int,
        public val height: Int,
        /** Debug only: the capture's measurements. */
        @property:PintivDebugApi
        public val stats: CaptureStats,
    ) : CaptureResult() {
        /** The JPEG's size in bytes. */
        public val bytes: Int get() = jpeg.size
    }

    /** No screenshot: the flow goes on text-only. */
    public class Unavailable internal constructor(public val reason: UnavailableReason) : CaptureResult() {
        override fun toString(): String = "Unavailable($reason)"
    }
}

/** Receives a capture's result on the main thread. */
public fun interface CaptureCallback {
    public fun onResult(result: CaptureResult)
}
