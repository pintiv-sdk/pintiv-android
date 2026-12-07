# The optional Compose mask source is loaded by name at capture time (see ComposeMasks.kt).
-keep class dev.pintiv.feedback.compose.PintivComposeMaskSource { <init>(); }
# Compose host views are recognised by class name when feedback-compose is absent (then masked whole), so the
# name must survive the host app's minification.
-keepnames class androidx.compose.ui.platform.AndroidComposeView
