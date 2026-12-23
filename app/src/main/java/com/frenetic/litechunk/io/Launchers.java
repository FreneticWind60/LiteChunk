package com.frenetic.litechunk.io;

import com.frenetic.litechunk.R;

import com.frenetic.litechunk.transfer.Job;
import com.frenetic.litechunk.util.Localization;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * The Android Java launchers worth knowing about.
 * <p>
 * None of them publishes an intent that imports a world. Two of the three keep their game directory inside
 * {@code Android/data/<package>} - unreachable for us since Android 11, no matter which permission we hold - so the
 * only places a save can actually be delivered are:
 * <ul>
 *     <li>{@code com.tungsten.fcl}, whose data directory can be moved to {@code /sdcard/FCL} where we can write with
 *     nothing but a one-time SAF grant;</li>
 *     <li>the launchers' own import screens, which take a zip through {@code ACTION_OPEN_DOCUMENT}.</li>
 * </ul>
 * This class is only the catalogue: which one is installed, what to call it, and how a world can reach it.
 */
public final class Launchers {

    static final String FCL = "com.tungsten.fcl";
    static final String ZL2 = "com.movtery.zalithlauncher.v2";
    static final String POJAV = "net.kdt.pojavlaunch";
    static final String POJAV_DEBUG = "net.kdt.pojavlaunch.debug";

    /** How a world can be handed to this launcher. */
    public enum Mode {
        /** The game directory is on shared storage: we can write the save straight into it after one SAF grant. */
        DIRECT,
        /** The game directory is private: the save has to be exported as a zip and imported from inside the game. */
        ZIP
    }

    public static final class Launcher {
        final String packageName;
        final String label;
        final Mode mode;

        Launcher(String packageName, String label, Mode mode) {
            this.packageName = packageName;
            this.label = label;
            this.mode = mode;
        }

        /**
         * The label without the marketing tail some launchers append ("PojavLauncher (for Android's Minecraft: Java
         * Edition)"). Buttons are one line wide and the tail is the part the user already knows.
         */
        String shortName() {
            int cut = label.length();
            for (String separator : new String[]{" (", "（"}) {
                int index = label.indexOf(separator);
                if (index > 0 && index < cut) {
                    cut = index;
                }
            }
            return label.substring(0, cut).trim();
        }
    }

    private Launchers() {
    }

    /** Every launcher installed right now, FCL first: it is the only one that can be written to directly. */
    static List<Launcher> detect(Context context) {
        List<Launcher> found = new ArrayList<>();
        add(context, found, FCL, "Fold Craft Launcher", Mode.DIRECT);
        add(context, found, ZL2, "Zalith Launcher 2", Mode.ZIP);
        add(context, found, POJAV, "PojavLauncher", Mode.ZIP);
        add(context, found, POJAV_DEBUG, "PojavLauncher", Mode.ZIP);
        return found;
    }

    private static void add(Context context, List<Launcher> found, String packageName, String fallback, Mode mode) {
        PackageManager manager = context.getPackageManager();
        ApplicationInfo info;
        try {
            info = manager.getApplicationInfo(packageName, 0);
        } catch (PackageManager.NameNotFoundException absent) {
            return;
        }
        CharSequence label = info.loadLabel(manager);
        String name = label == null || label.length() == 0 ? fallback : label.toString();
        // Pojav's debug build is installed alongside the release one on a few devices; showing "PojavLauncher"
        // twice would leave the user guessing, and both behave identically anyway.
        for (Launcher existing : found) {
            if (existing.label.equals(name)) {
                return;
            }
        }
        found.add(new Launcher(packageName, name, mode));
    }

    /** Bring the launcher to the front, so the next step of the instructions is already on screen. */
    static boolean open(Context context, Launcher launcher) {
        Intent intent = context.getPackageManager().getLaunchIntentForPackage(launcher.packageName);
        if (intent == null) {
            return false;
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(intent);
            return true;
        } catch (RuntimeException failure) {
            Toast.makeText(context, Localization.get(R.string.JavaImport_22) + Job.describe(failure), Toast.LENGTH_LONG).show();
            return false;
        }
    }
}
