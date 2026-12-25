package dev.pintiv.feedback.core

import android.view.View

/**
 * A wrapper SDK's names for views that have no resource ID (React Native's `testID` and `nativeID`), set through the
 * feedback UI's `Pintiv.setAnchorIdentifierProvider`: wrapper-only API, never for apps. A pin's anchor
 * ([AnchorCapture]) takes a view's resource entry name first, then this name. Null in a native app.
 */
@PintivCaptureInternalApi
public object WrapperAnchors {
    /**
     * Called on the main thread during the anchor walk, once per view without a resource name: it must be cheap (a tag
     * read) and may throw (caught: the view is then unnamed). A name that reads as content isn't used (AnchorPaths).
     */
    @Volatile
    public var identifier: ((View) -> String?)? = null
}
