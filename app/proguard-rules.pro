# Keep Room generated database implementations (used by WorkManager's WorkDatabase)
-keep class * extends androidx.room.RoomDatabase
-keep class androidx.work.impl.WorkDatabase
-keep class androidx.work.impl.WorkDatabase_Impl { *; }
-keep class androidx.work.impl.model.** { *; }

# Keep WorkManager Workers & Initializers instantiated via reflection
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class * implements androidx.startup.Initializer {
    public <init>();
}

# Keep AppWidgetProviders, BroadcastReceivers, Fragments & ViewModels
-keep class com.frankov_dev.khmlight.widget.** extends android.appwidget.AppWidgetProvider { *; }
-keep class com.frankov_dev.khmlight.notifications.** extends android.content.BroadcastReceiver { *; }
-keep class com.frankov_dev.khmlight.ui.** extends androidx.fragment.app.Fragment {
    public <init>();
}
-keep class com.frankov_dev.khmlight.ui.MainViewModel {
    public <init>(android.app.Application);
}

# Keep enum constant names persisted in SharedPreferences (LocationIcon, BadgeShape, WidgetColorPreset, WidgetThemeMode)
-keepclassmembers enum com.frankov_dev.khmlight.** { *; }
