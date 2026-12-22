# feedback-core loads the Compose mask source by name.
-keep class dev.pintiv.feedback.compose.PintivComposeMaskSource { <init>(); }
# The mask source reads a Compose content type's autofill hints through Compose UI's own reader, by name, so a
# combined or hint-built content type (a password, one-time code or card field) is masked too.
-keepclassmembers class androidx.compose.ui.autofill.ContentType_androidKt {
    public static java.lang.String[] getContentHints(androidx.compose.ui.autofill.ContentType);
}
# Where users may get stuck: feedback-core loads the Compose tap source by name.
-keep class dev.pintiv.feedback.compose.PintivComposeTapSource { <init>(); }
# Anchors: feedback-core loads the Compose anchor source by name.
-keep class dev.pintiv.feedback.compose.PintivComposeAnchorSource { <init>(); }
