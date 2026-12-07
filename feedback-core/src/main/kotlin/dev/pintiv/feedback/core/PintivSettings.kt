package dev.pintiv.feedback.core

/**
 * pintiv's settings. Setting them only stores a value: nothing runs until a capture is requested.
 */
public object PintivSettings {
    /**
     * The remote-off switch for screen capture (a plain setting for now; a remote config sets it later).
     * When false, [PintivCapture.capture] returns [CaptureResult.Unavailable] with [UnavailableReason.DISABLED]
     * without touching a window, and the feedback flow goes on text-only.
     */
    @JvmStatic
    @Volatile
    public var isCaptureEnabled: Boolean = true
}
