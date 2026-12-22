# App Review names the AndroidX fragment on show by reflection (pintiv has no AndroidX dependency):
# keep the few public methods it calls by name, so a minified tester build still tells its fragments apart. Nothing
# else in feedback-ui is loaded by name. Without AndroidX fragments in the app these rules match nothing.
-keepclassmembers class androidx.fragment.app.FragmentActivity {
    public androidx.fragment.app.FragmentManager getSupportFragmentManager();
}
-keepclassmembers class androidx.fragment.app.FragmentManager {
    public java.util.List getFragments();
}
-keepclassmembers class androidx.fragment.app.Fragment {
    public boolean isVisible();
    public boolean isResumed();
    public boolean getUserVisibleHint();
    public androidx.fragment.app.FragmentManager getChildFragmentManager();
}
