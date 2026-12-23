package com.frenetic.litechunk.util;

import com.frenetic.litechunk.R;

import com.frenetic.litechunk.io.Archives;
import com.frenetic.litechunk.io.Inbox;
import com.frenetic.litechunk.io.LevelDatZip;
import com.frenetic.litechunk.io.WorldFiles;
import com.frenetic.litechunk.transfer.Job;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;

import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.os.LocaleListCompat;

import java.util.Locale;

/**
 * The app language: a saved override, or "follow the system" when nothing is saved - plus the resource lookup for
 * code that has no {@link Context} to ask (file plumbing, archive sniffing and the error mapper, which otherwise
 * could not be translated).
 * <p>
 * The {@link Resources} used here are built from the saved language preference rather than from
 * {@code context.getResources()}: {@link ConversionService} runs in its own process, where AppCompat's per-app locale
 * is not applied to anything, so the service would otherwise report errors in the system language.
 * <p>
 * The choice is applied in two places because the app runs in two processes:
 * {@link AppCompatDelegate#setApplicationLocales} recreates activities (UI process); {@link #install(Context)}
 * covers the conversion process, which has no activity.
 */
public final class Localization {

    private static final String PREFS = "litechunk";
    private static final String KEY = "language";

    /** Empty means "follow the system". */
    static final String FOLLOW = "";

    /** Selectable values, in the order the dialog shows them. */
    public static final String[] TAGS = {FOLLOW, "zh-CN", "en", "ja"};

    /** Names of the options as they appear in the dialog, each written in its own language. */
    private static final int[] LABEL_IDS = {
            R.string.language_follow, R.string.language_zh, R.string.language_en, R.string.language_ja};

    private static volatile Resources resources;

    private Localization() {
    }

    static String tag(Context context) {
        String saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, FOLLOW);
        return saved == null ? FOLLOW : saved;
    }

    public static int index(Context context) {
        String saved = tag(context);
        for (int i = 0; i < TAGS.length; i++) {
            if (TAGS[i].equals(saved)) {
                return i;
            }
        }
        return 0;
    }

    /** Resolved on call, not at class load: the resources are only available after {@link #install}. */
    public static String label(int index) {
        return get(LABEL_IDS[Math.max(0, Math.min(LABEL_IDS.length - 1, index))]);
    }

    /** Persist a choice from {@link #TAGS} and apply it to both processes' lookups. */
    public static void save(Context context, int index) {
        String value = TAGS[Math.max(0, Math.min(TAGS.length - 1, index))];
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY, value)
                .apply();
        apply(context);
    }

    /**
     * Push the saved choice into AppCompat (recreates the UI) and into {@link #install} (this process's string lookup).
     * Called at startup as well, so an upgrade that changed the tag list cannot leave a stale value behind.
     */
    public static void apply(Context context) {
        String tag = tag(context);
        AppCompatDelegate.setApplicationLocales(tag.isEmpty()
                ? LocaleListCompat.getEmptyLocaleList()
                : LocaleListCompat.forLanguageTags(tag));
        install(context);
    }

    /**
     * Build the lookup table for this process. Safe to call more than once; the last call wins.
     *
     * @param context any context of the process.
     */
    static void install(Context context) {
        Context application = context.getApplicationContext();
        Configuration configuration = new Configuration(application.getResources().getConfiguration());
        String tag = tag(application);
        // The application's own configuration can still carry the per-app locale that AppCompat applied, so "follow
        // the system" has to be resolved from the system resources - otherwise the strings looked up here stay in the
        // language that was just switched away from until the process restarts.
        configuration.setLocale(tag.isEmpty() ? systemLocale() : Locale.forLanguageTag(tag));
        resources = application.createConfigurationContext(configuration).getResources();
    }

    /**
     * @return the primary system locale, unaffected by the app's own override.
     */
    private static Locale systemLocale() {
        Configuration system = Resources.getSystem().getConfiguration();
        return system.getLocales().get(0);
    }

    /** @return the string, or an empty string before {@link #install(Context)} has run. */
    public static String get(int id) {
        Resources current = resources;
        return current == null ? "" : current.getString(id);
    }

    /** @return the formatted string, see {@link Resources#getString(int, Object...)}. */
    public static String get(int id, Object... args) {
        Resources current = resources;
        return current == null ? "" : current.getString(id, args);
    }
}
