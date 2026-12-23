package com.frenetic.litechunk;

import com.frenetic.litechunk.io.Paths;
import com.frenetic.litechunk.transfer.Store;
import com.frenetic.litechunk.util.Localization;

import android.app.Application;

import androidx.appcompat.app.AppCompatDelegate;

import com.frenetic.litechunk.sdk.ChunkBridge;

/**
 * Applies the saved theme before any activity is created.
 * <p>
 * Doing it here rather than in {@code onCreate} avoids the visible flash of the wrong palette that happens when the
 * mode is applied after the activity has already inflated its views.
 */
public class LiteChunkApp extends Application {

    private static final String PREFS = "litechunk";
    private static final String KEY_NIGHT_MODE = "nightMode";
    private static final String KEY_BACKGROUND_HINT = "backgroundHintShown";

    @Override
    public void onCreate() {
        // LevelDB's mmap path uses MappedByteBuffer methods whose covariant return types only exist from Android 13
        // (API 33); before that the first database open throws NoSuchMethodError before a single chunk is read. The
        // engine sets this too, but only once its own class initialises - doing it here covers the :chunkbridge process
        // whatever order things load in.
        System.setProperty("leveldb.mmap", "false");
        super.onCreate();
        // The conversion engine now lives in the ChunkBridge SDK; every entry point (launcher, share sheet, import
        // alias) needs it bound before a screen asks for the format catalog.
        ChunkBridge.initialize(this);
        AppCompatDelegate.setDefaultNightMode(readNightMode(this));
        // Language before anything can read a string: installs the per-process lookup used by the file plumbing and
        // the error mapper, and hands the saved choice to AppCompat so activities come up in the right locale.
        Localization.apply(this);
        Store.get(this).start();
        Paths.output(this);
        Paths.clearFlash(this);
    }

    public static int readNightMode(android.content.Context context) {
        int saved = context.getSharedPreferences(PREFS, MODE_PRIVATE)
                .getInt(KEY_NIGHT_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM);
        return normalise(saved);
    }

    public static void writeNightMode(android.content.Context context, int mode) {
        context.getSharedPreferences(PREFS, MODE_PRIVATE)
                .edit()
                .putInt(KEY_NIGHT_MODE, normalise(mode))
                .apply();
    }

    /** Whether the "system may freeze the conversion" hint has already been shown. Asked once per install. */
    public static boolean hasSeenBackgroundHint(android.content.Context context) {
        return context.getSharedPreferences(PREFS, MODE_PRIVATE)
                .getBoolean(KEY_BACKGROUND_HINT, false);
    }

    public static void markBackgroundHintSeen(android.content.Context context) {
        context.getSharedPreferences(PREFS, MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_BACKGROUND_HINT, true)
                .apply();
    }

    /** Next value in the follow system -> light -> dark -> follow system cycle. */
    public static int nextNightMode(int current) {
        switch (normalise(current)) {
            case AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM:
                return AppCompatDelegate.MODE_NIGHT_NO;
            case AppCompatDelegate.MODE_NIGHT_NO:
                return AppCompatDelegate.MODE_NIGHT_YES;
            default:
                return AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
        }
    }

    public static String describeNightMode(int mode) {
        switch (normalise(mode)) {
            case AppCompatDelegate.MODE_NIGHT_NO:
                return Localization.get(R.string.LiteChunkApp_01);
            case AppCompatDelegate.MODE_NIGHT_YES:
                return Localization.get(R.string.LiteChunkApp_02);
            default:
                return Localization.get(R.string.LiteChunkApp_03);
        }
    }

    private static int normalise(int mode) {
        if (mode == AppCompatDelegate.MODE_NIGHT_NO || mode == AppCompatDelegate.MODE_NIGHT_YES) {
            return mode;
        }
        return AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
    }
}
