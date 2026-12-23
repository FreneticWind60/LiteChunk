/*
 * Copyright 2026 FreneticWind
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.frenetic.litechunk.io;

import com.frenetic.litechunk.R;

import com.frenetic.litechunk.transfer.BusyState;
import com.frenetic.litechunk.transfer.Controller;
import com.frenetic.litechunk.transfer.Job;
import com.frenetic.litechunk.transfer.Store;
import com.frenetic.litechunk.ui.ChineseMigrationUi;
import com.frenetic.litechunk.ui.ProgressSheets;
import com.frenetic.litechunk.util.LevelNameReader;
import com.frenetic.litechunk.util.Localization;

import android.app.Activity;
import android.content.Context;
import android.os.Environment;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.FragmentActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.zip.ZipFile;

/**
 * Replaces a Chinese Edition world on this phone through Shizuku (the game keeps its saves in its
 * own Android/data directory, unreachable by SAF). The user picks an existing Chinese "host"
 * world; only that folder is rewritten to hold the converted archive's {@code db}, {@code level.dat}
 * and {@code levelname.txt}. Game-created directories must be rebuilt as shell-owned first, with
 * modes forced to 2770/0770 shell:ext_data_rw — the only combination the game accepts and keeps
 * writing. The replaced folder stays as a {@code .bak-<timestamp>} sibling, offered as a zip backup
 * (the shell may not delete entries inside a game-owned listing).
 *
 * <p>Presentation lives in {@link ChineseMigrationUi}; this class is the orchestration.
 */
public final class ChineseImport {

    public static final String TAG = "ChineseImport";
    private static final String CHINESE_PACKAGE = "com.netease.x19";
    private static final String LEVEL_NAME = "levelname.txt";
    private static final int SHELL_UID = 2000;
    private static final int EXT_DATA_RW_GID = 1078;

    private static AlertDialog progress;

    private ChineseImport() {
    }

    static boolean isBusy() {
        return BusyState.importBusy();
    }

    /** Hands the busy flag back after the user dismissed a dialog without starting the migration. */
    public static void releaseBusy() {
        BusyState.importEnd();
    }

    /** Entry point from the Files / output page; the caller has already chosen a converted Chinese archive. */
    public static void open(FragmentActivity activity, File archive) {
        if (archive == null || !archive.isFile()) {
            return;
        }
        if (BusyState.any() || Controller.get(activity).isRunning()) {
            Toast.makeText(activity, Localization.get(R.string.ChineseActions_busy), Toast.LENGTH_SHORT).show();
            return;
        }
        if (!Importers.isInstalled(activity, Importers.CHINESE_PACKAGE)) {
            Toast.makeText(activity, Localization.get(R.string.ChineseImport_no_game), Toast.LENGTH_LONG).show();
            return;
        }
        if (!ShizukuShell.installed(activity)) {
            Toast.makeText(activity, Localization.get(R.string.ChineseImport_no_shizuku), Toast.LENGTH_LONG).show();
            return;
        }
        if (!ShizukuShell.running()) {
            Toast.makeText(activity, Localization.get(R.string.ChineseImport_not_running), Toast.LENGTH_LONG).show();
            return;
        }
        if (!BusyState.importBegin()) {
            return;
        }
        ShizukuShell.request(activity, granted -> {
            if (!granted) {
                BusyState.importEnd();
                Toast.makeText(activity, Localization.get(R.string.ChineseImport_denied), Toast.LENGTH_LONG).show();
                return;
            }
            if (activity.isFinishing()) {
                BusyState.importEnd();
                return;
            }
            ProgressSheets.show(activity, R.string.ChineseImport_reading);
            Context app = activity.getApplicationContext();
            Store.get(app).runOnIo(() -> {
                List<World> worlds = null;
                Throwable failure = null;
                try {
                    worlds = listWorlds();
                } catch (Throwable problem) {
                    failure = problem;
                }
                final List<World> found = worlds;
                final Throwable error = failure;
                activity.runOnUiThread(() -> {
                    ProgressSheets.hide();
                    if (activity.isFinishing()) {
                        BusyState.importEnd();
                        return;
                    }
                    if (error != null) {
                        BusyState.importEnd();
                        Toast.makeText(app, Localization.get(R.string.ChineseImport_failed)
                                        .replace("$1", Job.describe(error)),
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    ChineseMigrationUi.showWorldPicker(activity, archive, found);
                });
            });
        });
    }

    // ---------------------------------------------------------------------------------------------
    // Reading the Chinese Edition's worlds
    // ---------------------------------------------------------------------------------------------

    public static final class World {
        public final String folder;
        public final String name;
        public final long modified;

        World(String folder, String name, long modified) {
            this.folder = folder;
            this.name = name;
            this.modified = modified;
        }
    }

    private static File chineseFilesDirectory() {
        return new File(Environment.getExternalStorageDirectory(),
                "Android/data/" + CHINESE_PACKAGE + "/files");
    }

    private static File chineseWorldsDirectory() {
        return new File(chineseFilesDirectory(), "minecraftWorlds");
    }

    private static List<World> listWorlds() throws IOException {
        File directory = chineseWorldsDirectory();
        String script = "d=" + ShizukuShell.quote(directory.getAbsolutePath())
                + "; [ -d \"$d\" ] || exit 0"
                + "; for w in \"$d\"/*; do"
                + " [ -d \"$w\" ] || continue"
                + "; n=${w##*/}"
                + "; case \"$n\" in .*|*.bak|*.bak-*) continue;; esac"
                + "; [ -f \"$w/level.dat\" ] || continue"
                + "; m=$(stat -c %Y \"$w/level.dat\" 2>/dev/null || echo 0)"
                + "; printf '%s\\t%s\\n' \"$n\" \"$m\""
                + "; done";
        String listing = ShizukuShell.exec(script);
        List<World> worlds = new ArrayList<>();
        for (String line : listing.split("\\r?\\n")) {
            if (line.isEmpty()) {
                continue;
            }
            int tab = line.lastIndexOf('\t');
            if (tab <= 0) {
                continue;
            }
            String folder = line.substring(0, tab);
            if (!validFolder(folder)) {
                continue;
            }
            long modified;
            try {
                modified = Long.parseLong(line.substring(tab + 1).trim());
            } catch (NumberFormatException ignored) {
                modified = 0L;
            }
            String name = readLevelNameText(directory, folder);
            worlds.add(new World(folder, name.isEmpty() ? folder : name, modified));
        }
        worlds.sort((left, right) -> {
            int byTime = Long.compare(right.modified, left.modified);
            return byTime != 0 ? byTime : left.name.compareToIgnoreCase(right.name);
        });
        return worlds;
    }

    private static boolean validFolder(String folder) {
        return !folder.isEmpty()
                && !folder.startsWith(".")
                && !folder.contains(".bak")
                && !folder.contains("/")
                && !folder.contains("\\")
                && !folder.contains("\0");
    }

    /**
     * A world's saved display name. The game accepts tabs etc. in level names; the list protocol is line based, so
     * collapse those to spaces before returning it.
     */
    private static String readLevelNameText(File worlds, String folder) throws IOException {
        String file = new File(new File(worlds, folder), LEVEL_NAME).getAbsolutePath();
        String raw = ShizukuShell.exec("f=" + ShizukuShell.quote(file) + "; [ -s \"$f\" ] && head -c 2048 \"$f\" || true");
        return cleanDisplayName(raw);
    }

    private static String cleanDisplayName(String raw) {
        if (raw == null) {
            return "";
        }
        String clean = raw.replace("\uFEFF", "").replaceAll("\\s+", " ").trim();
        return clean.length() > 80 ? clean.substring(0, 80) : clean;
    }

    // ---------------------------------------------------------------------------------------------
    // Payload preparation and the migration steps
    // ---------------------------------------------------------------------------------------------

    /** The converted archive, unpacked in LiteChunk's cache and validated before anything on the game side changes. */
    public static final class Payload {
        final File staging;
        final File root;
        public final String displayName;

        Payload(File staging, File root, String displayName) {
            this.staging = staging;
            this.root = root;
            this.displayName = displayName;
        }
    }

    /** Everything the finished dialog needs to describe what happened and what remains on the device. */
    public static final class Migration {
        public final String displayName;
        /** Set when the target world was game-owned and was rebuilt; null when it stayed in place. */
        public final String worldBackup;
        /** Set when the minecraftWorlds directory itself had to be rebuilt (activation). */
        public final String worldsBackup;

        public Migration(String displayName, String worldBackup, String worldsBackup) {
            this.displayName = displayName;
            this.worldBackup = worldBackup;
            this.worldsBackup = worldsBackup;
        }
    }

    public static void migrate(FragmentActivity activity, File archive, World world) {
        ProgressSheets.show(activity, R.string.ChineseImport_importing);
        Context app = activity.getApplicationContext();
        Store.get(app).runOnIo(() -> {
            Payload payload = null;
            boolean activate = false;
            Throwable failure = null;
            try {
                File externalCache = activity.getExternalCacheDir();
                if (externalCache == null) {
                    throw new IOException("external cache is unavailable");
                }
                File staging = new File(externalCache,
                        "chinese-import-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
                if (!staging.mkdirs()) {
                    throw new IOException("cannot create import staging directory");
                }
                WorldFiles.unzip(archive, staging);
                File root = WorldFiles.locateWorldRoot(staging);
                if (root == null) {
                    throw new IOException(Localization.get(R.string.ChineseImport_invalid));
                }
                if (!new File(root, "level.dat").isFile() || !new File(root, "db").isDirectory()) {
                    throw new IOException(Localization.get(R.string.ChineseImport_invalid));
                }
                String displayName = cleanDisplayName(LevelNameReader.readLevelName(new File(root, "level.dat")));
                if (displayName.isEmpty()) {
                    displayName = WorldFiles.stripArchiveExtension(archive.getName())
                            .replaceFirst("(?i)_CN_Enc$", "").trim();
                }
                if (displayName.isEmpty()) {
                    displayName = world.name;
                }
                try (OutputStream out = new FileOutputStream(new File(root, LEVEL_NAME))) {
                    out.write(displayName.getBytes(StandardCharsets.UTF_8));
                }
                payload = new Payload(staging, root, displayName);

                ShizukuShell.exec("am force-stop " + CHINESE_PACKAGE);
                String target = new File(chineseWorldsDirectory(), world.folder).getAbsolutePath();
                ShizukuShell.exec("test -d " + ShizukuShell.quote(target)
                        + " && test -f " + ShizukuShell.quote(target + "/level.dat"));
                // Step 1: decide whether minecraftWorlds itself needs rebuilding (the activation path).
                long[] identity = statIdentity(chineseWorldsDirectory().getAbsolutePath());
                activate = identity[0] != SHELL_UID && identity[1] != EXT_DATA_RW_GID;
            } catch (Throwable problem) {
                failure = problem;
                if (payload != null) {
                    WorldFiles.delete(payload.staging);
                }
                Log.e(TAG, "Chinese import failed", problem);
            }
            final Payload prepared = payload;
            final boolean needsActivation = activate;
            final Throwable error = failure;
            activity.runOnUiThread(() -> {
                ProgressSheets.hide();
                if (error != null || prepared == null) {
                    BusyState.importEnd();
                    Toast.makeText(app, Localization.get(R.string.ChineseImport_failed)
                                    .replace("$1", error == null ? "?" : Job.describe(error)),
                            Toast.LENGTH_LONG).show();
                    return;
                }
                if (activity.isFinishing()) {
                    BusyState.importEnd();
                    WorldFiles.delete(prepared.staging);
                    return;
                }
                if (needsActivation) {
                    // Step 2 asks first: rebuilding minecraftWorlds is a structural change to the game's data.
                    new MaterialAlertDialogBuilder(activity)
                            .setTitle(Localization.get(R.string.ChineseImport_activate_title))
                            .setMessage(Localization.get(R.string.ChineseImport_activate_message))
                            .setCancelable(false)
                            .setNegativeButton(Localization.get(R.string.ChineseActions_cancel),
                                    (dialog, which) -> {
                                        BusyState.importEnd();
                                        WorldFiles.delete(prepared.staging);
                                    })
                            .setPositiveButton(Localization.get(R.string.ChineseImport_activate_ok),
                                    (dialog, which) -> performMigration(activity, prepared, world, true))
                            .show();
                } else {
                    performMigration(activity, prepared, world, false);
                }
            });
        });
    }

    /** Steps 2-8. Everything after the activation prompt runs here; all shell work happens on the IO thread. */
    private static void performMigration(FragmentActivity activity, Payload payload, World world,
                                         boolean activate) {
        ProgressSheets.show(activity, R.string.ChineseImport_importing);
        Context app = activity.getApplicationContext();
        Store.get(app).runOnIo(() -> {
            String ts = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
            File worldsDir = chineseWorldsDirectory();
            String worlds = worldsDir.getAbsolutePath();
            String target = new File(worldsDir, world.folder).getAbsolutePath();
            String worldsBak = null;
            String worldBak = null;
            Throwable failure = null;
            try {
                // Step 2: rebuild minecraftWorlds as shell:ext_data_rw 2770, restoring every previous entry.
                if (activate) {
                    worldsBak = chineseFilesDirectory().getAbsolutePath() + "/minecraftWorlds.bak-" + ts;
                    try {
                        ShizukuShell.exec("mv " + q(worlds) + " " + q(worldsBak)
                                + " && mkdir " + q(worlds)
                                + " && chown " + SHELL_UID + ":" + EXT_DATA_RW_GID + " " + q(worlds)
                                + " && chmod 2770 " + q(worlds));
                        ShizukuShell.exec("cd " + q(worldsBak) + " && cp -a . " + q(worlds) + "/");
                        normalizeModes(worlds);
                        String before = ShizukuShell.exec("cd " + q(worldsBak) + " && ls -A | sort");
                        String after = ShizukuShell.exec("cd " + q(worlds) + " && ls -A | sort");
                        if (!before.equals(after)) {
                            throw new IOException("activation copy is incomplete");
                        }
                    } catch (Throwable activationFailure) {
                        // Nothing user-visible changed yet: undo the swap before reporting the failure.
                        try {
                            ShizukuShell.exec("rm -rf " + q(worlds) + " && mv " + q(worldsBak) + " " + q(worlds));
                        } catch (Throwable undoFailure) {
                            activationFailure.addSuppressed(undoFailure);
                        }
                        throw activationFailure;
                    }
                }

                // Step 3/4: a game-owned world folder cannot be filled by the shell; rebuild it as a shell-owned
                // sibling and keep the original as .bak-<ts> for the step-8 backup.
                long[] identity = statIdentity(target);
                if (identity[0] != SHELL_UID) {
                    worldBak = target + ".bak-" + ts;
                    try {
                        ShizukuShell.exec("mv " + q(target) + " " + q(worldBak)
                                + " && mkdir " + q(target)
                                + " && chown " + SHELL_UID + ":" + EXT_DATA_RW_GID + " " + q(target)
                                + " && chmod 2770 " + q(target));
                    } catch (Throwable rebindFailure) {
                        try {
                            ShizukuShell.exec("rm -rf " + q(target)
                                    + " && mv " + q(worldBak) + " " + q(target));
                        } catch (Throwable undoFailure) {
                            rebindFailure.addSuppressed(undoFailure);
                        }
                        worldBak = null;
                        throw rebindFailure;
                    }
                }

                // Step 5: the host folder must be empty before the payload lands.
                ShizukuShell.exec("find " + q(target) + " -mindepth 1 -maxdepth 1 -exec rm -rf {} +");

                // Step 6: write exactly db, level.dat and levelname.txt; nothing else may remain (step 7).
                ShizukuShell.exec("cp -a " + q(new File(payload.root, "db").getAbsolutePath()) + " " + q(target + "/db")
                        + " && cp -f " + q(new File(payload.root, "level.dat").getAbsolutePath()) + " "
                        + q(target + "/level.dat")
                        + " && cp -f " + q(new File(payload.root, LEVEL_NAME).getAbsolutePath()) + " "
                        + q(target + "/" + LEVEL_NAME));
                normalizeModes(target);
                String[] entries = ShizukuShell.exec("cd " + q(target) + " && ls -A").trim().split("\\r?\\n");
                List<String> found = new ArrayList<>(Arrays.asList(entries));
                found.sort(String::compareTo);
                List<String> expected = new ArrayList<>(Arrays.asList("db", "level.dat", LEVEL_NAME));
                expected.sort(String::compareTo);
                if (!found.equals(expected)) {
                    throw new IOException("target content check failed: " + found);
                }

            } catch (Throwable problem) {
                failure = problem;
                Log.e(TAG, "Chinese import failed", problem);
            } finally {
                WorldFiles.delete(payload.staging);
            }
            final Migration result = failure == null
                    ? new Migration(payload.displayName, worldBak, worldsBak) : null;
            final Throwable error = failure;
            activity.runOnUiThread(() -> {
                ProgressSheets.hide();
                if (error != null || result == null) {
                    BusyState.importEnd();
                    Toast.makeText(app, Localization.get(R.string.ChineseImport_failed)
                                    .replace("$1", error == null ? "?" : Job.describe(error)),
                            Toast.LENGTH_LONG).show();
                    return;
                }
                ChineseMigrationUi.showFinished(activity, result);
            });
        });
    }

    /** Copy the .bak into LiteChunk's output (which turns it shell-owned) and pack it as a zip. */
    public static File zipWorldBackup(Context context, String worldBak, String displayName) throws IOException {
        File output = Paths.output(context);
        File staging = new File(output, ".backup-" + UUID.randomUUID().toString().replace("-", ""));
        try {
            if (!staging.mkdirs()) {
                throw new IOException("cannot create backup staging directory");
            }
            ShizukuShell.exec("cp -a " + q(worldBak) + " " + q(staging.getAbsolutePath()) + "/world");
            File source = new File(staging, "world");
            File zip = WorldFiles.unique(output, WorldFiles.baseName(displayName + ".zip") + "-backup.zip");
            WorldFiles.zip(source, zip);
            verifyBackup(zip);
            return zip;
        } finally {
            WorldFiles.delete(staging);
        }
    }

    /** The shell-created tree must read 2770 on directories and 0770 on files, owned by shell:ext_data_rw. */
    private static void normalizeModes(String path) throws IOException {
        ShizukuShell.exec("find " + q(path) + " -type d -exec chmod 2770 {} +"
                + " && find " + q(path) + " -type f -exec chmod 0770 {} +"
                + " && chown -R " + SHELL_UID + ":" + EXT_DATA_RW_GID + " " + q(path));
    }

    /** {@code stat -c '%u %g'} of one path. */
    private static long[] statIdentity(String path) throws IOException {
        String out = ShizukuShell.exec("stat -c '%u %g' " + q(path)).trim();
        String[] parts = out.split("\\s+");
        if (parts.length < 2) {
            throw new IOException("stat failed for " + path);
        }
        return new long[]{Long.parseLong(parts[0]), Long.parseLong(parts[1])};
    }

    private static String q(String value) {
        return ShizukuShell.quote(value);
    }

    public static void launchChineseGame(Context context) {
        try {
            ShizukuShell.exec("monkey -p " + CHINESE_PACKAGE
                    + " -c android.intent.category.LAUNCHER 1");
        } catch (Throwable failure) {
            Log.w(TAG, "could not launch the Chinese game", failure);
            Toast.makeText(context, Localization.get(R.string.ChineseImport_launch_failed), Toast.LENGTH_SHORT).show();
        }
    }

    private static void verifyBackup(File zip) throws IOException {
        boolean level = false;
        boolean db = false;
        try (ZipFile file = new ZipFile(zip)) {
            Enumeration<? extends java.util.zip.ZipEntry> entries = file.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (name.equals("level.dat")) {
                    level = true;
                } else if (name.startsWith("db/")) {
                    db = true;
                }
            }
        }
        if (!level || !db) {
            throw new IOException("backup zip is incomplete");
        }
    }

}
