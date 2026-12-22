# The optional Compose sources are loaded by name (see ComposeMasks.kt, AnchorCapture.kt and TapSources.kt).
-keep class dev.pintiv.feedback.compose.PintivComposeMaskSource { <init>(); }
-keep class dev.pintiv.feedback.compose.PintivComposeAnchorSource { <init>(); }
-keep class dev.pintiv.feedback.compose.PintivComposeTapSource { <init>(); }

# Classes of other libraries pintiv recognizes by class name (MatchedClassNames.kt; pintiv depends on none of them), so
# their names must survive the app's own minification, whatever its rules. Names only: R8 still shrinks and optimizes
# them, and a rule for a class the app doesn't have matches nothing. MatchedClassNamesTest checks this list.
# Compose's host view: masked whole when feedback-compose is absent; anchors and Where users may get stuck.
-keepnames class androidx.compose.ui.platform.AndroidComposeView
# Flutter's views and render surfaces: masked whole (pintiv can't see into them).
-keepnames class io.flutter.embedding.android.FlutterView
-keepnames class io.flutter.embedding.android.FlutterSurfaceView
-keepnames class io.flutter.embedding.android.FlutterTextureView
-keepnames class io.flutter.view.FlutterView
# AndroidX's lists: their rows (anchors, Where users may get stuck). A row's position is read by name, so that method
# stays too, in apps that have RecyclerView.
-keepnames class androidx.recyclerview.widget.RecyclerView
-keepnames class androidx.core.widget.NestedScrollView
-keepclassmembers class androidx.recyclerview.widget.RecyclerView {
    public int getChildAdapterPosition(android.view.View);
}
