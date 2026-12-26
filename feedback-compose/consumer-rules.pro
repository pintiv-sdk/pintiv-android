# feedback-core loads the Compose mask source by name.
-keep class dev.pintiv.feedback.compose.PintivComposeMaskSource { <init>(); }
# The mask source reads a Compose content type's autofill hints through Compose UI's own reader, by name, so a
# combined or hint-built content type (a password, one-time code or card field) is masked too.
# Compose UI up to 1.13 returns an array, 1.14 a set: both are kept.
-keepclassmembers class androidx.compose.ui.autofill.ContentType_androidKt {
    public static java.lang.String[] getContentHints(androidx.compose.ui.autofill.ContentType);
    public static java.util.Set getContentHints(androidx.compose.ui.autofill.ContentType);
}
# Where users may get stuck: feedback-core loads the Compose tap source by name.
-keep class dev.pintiv.feedback.compose.PintivComposeTapSource { <init>(); }
# Anchors: feedback-core loads the Compose anchor source by name.
-keep class dev.pintiv.feedback.compose.PintivComposeAnchorSource { <init>(); }
# The mask source reads a layout's children by name, to mask what a private element draws through layouts with no
# semantics of their own.
-keepclassmembers class androidx.compose.ui.node.LayoutNode {
    public java.util.List getChildrenInfo();
}
