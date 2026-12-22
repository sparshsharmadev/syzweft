package dev.syzweft.signingtest;

import android.app.Application;
import android.app.UiModeManager;

public final class ChatTheme extends Application {
    @Override public void onCreate() {
        super.onCreate();
        SyzweftDesign.loadFonts(this);
        applyTheme();
        MediaCache.clear(this);
    }

    /** Dark-only AMOLED policy: keep package-private method as a dark-enforcing no-op. */
    void toggle() {
        applyTheme();
    }

    private void applyTheme() {
        UiModeManager ui = getSystemService(UiModeManager.class);
        if (ui != null) {
            ui.setApplicationNightMode(UiModeManager.MODE_NIGHT_YES);
        }
    }
}
