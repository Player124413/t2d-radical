# T2D Radical Android — release rules.
# Everything the app reaches is manifest-declared (activities) or referenced from
# resources, so no extra keep rules are needed for our own code. EGL/GL entry
# points are called through android.opengl.* wrappers, which the platform keeps.

# Preference fragments are restored by class name (FragmentManager reflection) on activity
# recreation, so the nested fragment class must survive shrinking.
-keep class io.xob0t.t2d.ui.SettingsActivity$PrefsFragment { *; }
-keep class androidx.preference.** { *; }
