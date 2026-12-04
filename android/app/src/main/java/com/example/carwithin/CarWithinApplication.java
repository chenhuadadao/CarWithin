package com.example.carwithin;

import android.app.Application;

/**
 * Installs persistent uncaught-crash capture at earliest process initialization so any fatal crash
 * on Android 14-17 is surfaced in the NWG150 diagnostic log box on the next launch.
 */
public final class CarWithinApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        CrashStore.install(this);
    }
}
