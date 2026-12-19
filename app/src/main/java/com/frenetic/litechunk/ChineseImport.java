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

package com.frenetic.litechunk;

import android.app.Activity;
import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.FragmentActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Installs a decrypted or already-readable Chinese world without asking the user to leave LiteChunk.
 * Android/data/com.netease.x19 is hidden from both SAF and ordinary external-storage reads, so this uses the
 * same Shizuku shell path as the Java launcher import. The archive is first extracted to a private staging
 * folder under Download/LiteChunk; only a complete, path-safe archive is moved into minecraftWorlds.
 */
final class ChineseImport {

    private static final String CHINESE_PACKAGE = "com.netease.x19";
    private static final String WORLDS = "/storage/emulated/0/Android/data/" + CHINESE_PACKAGE
            + "/files/minecraftWorlds";
    private static final String DOWNLOAD = "/storage/emulated/0/Download/LiteChunk";
    private static final AtomicBoolean BUSY = new AtomicBoolean(false);

    private static AlertDialog progress;
    private static int progressLabel;

    private ChineseImport() {
    }

    static boolean isBusy() {
        return BUSY.get();
    }

    /** Entry point from the Files page; the caller has already chosen a Chinese world archive. */
    static void open(FragmentActivity activity, File archive) {
        if (archive == null || !archive.isFile()) {
            return;
        }
        if (BUSY.get() || ChineseActions.isBusy() || Controller.get(activity).isRunning()) {
            Toast.makeText(activity, Text.get(R.string.ChineseActions_busy), Toast.LENGTH_SHORT).show();
            return;
        }
        if (!ShizukuShell.installed(activity)) {
            Toast.makeText(activity, Text.get(R.string.ChineseImport_no_shizuku), Toast.LENGTH_LONG).show();
            return;
        }
        if (!ShizukuShell.running()) {
            Toast.makeText(activity, Text.get(R.string.ChineseImport_not_running), Toast.LENGTH_LONG).show();
            return;
        }
        Runnable proceed = () -> new AlertDialog.Builder(activity)
                .setTitle(Text.get(R.string.ChineseImport_title))
                .setMessage(Text.get(R.string.ChineseImport_confirm))
                .setNegativeButton(Text.get(R.string.action_cancel), null)
                .setPositiveButton(Text.get(R.string.ChineseImport_action), (dialog, which) -> importWorld(activity, archive))
                .show();
        if (ShizukuShell.ready()) {
            proceed.run();
        } else {
            ShizukuShell.request(activity, granted -> {
                if (granted) {
                    proceed.run();
                } else {
                    Toast.makeText(activity, Text.get(R.string.ChineseImport_denied), Toast.LENGTH_LONG).show();
                }
            });
        }
    }

    /** A single level.dat, its optional enclosing top directory, and no relative/absolute escape. */
    private static Layout inspect(File zip) throws IOException {
        try (ZipFile archive = new ZipFile(zip)) {
            Enumeration<? extends ZipEntry> entries = archive.entries();
            String root = null;
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (name == null || name.isEmpty() || name.startsWith("/") || name.indexOf('\\') >= 0) {
                    throw new IOException("unsafe zip entry: " + name);
                }
                for (String part : name.split("/")) {
                    if ("..".equals(part)) {
                        throw new IOException("unsafe zip entry: " + name);
                    }
                }
                if (entry.isDirectory()) {
                    continue;
                }
                String candidate = null;
                if ("level.dat".equals(name)) {
                    candidate = "";
                } else if (name.endsWith("/level.dat")) {
                    String prefix = name.substring(0, name.length() - "level.dat".length());
                    if (prefix.indexOf('/', 1) < 0 && !prefix.equals("/")) {
                        candidate = prefix;
                    }
                }
                if (candidate != null) {
                    if (root != null && !root.equals(candidate)) {
                        throw new IOException("multiple level.dat files");
                    }
                    root = candidate;
                }
            }
            if (root == null) {
                throw new IOException("missing level.dat");
            }
            entries = archive.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!root.isEmpty() && !name.equals(root) && !name.startsWith(root)) {
                    throw new IOException("entry outside world folder: " + name);
                }
            }
            String folder = root.isEmpty()
                    ? WorldFiles.stripArchiveExtension(zip.getName())
                    : root.substring(0, root.length() - 1);
            return new Layout(root.isEmpty() ? "" : root, safeName(folder));
        }
    }

    private static String safeName(String raw) {
        String name = raw == null ? "" : raw.trim();
        while (name.startsWith(".")) {
            name = name.substring(1);
        }
        name = name.replace('/', '_').replace('\\', '_').replace('\0', '_');
        if (name.isEmpty()) {
            name = "ChineseWorld";
        }
        return name;
    }

    private static final class Layout {
        final String rootPrefix;
        final String worldName;

        Layout(String rootPrefix, String worldName) {
            this.rootPrefix = rootPrefix;
            this.worldName = worldName;
        }
    }

    private static void importWorld(FragmentActivity activity, File archive) {
        if (!BUSY.compareAndSet(false, true)) {
            return;
        }
        showProgress(activity, R.string.ChineseImport_exporting);
        Context context = activity.getApplicationContext();
        Store.get(context).runOnIo(() -> {
            Layout layout;
            try {
                layout = inspect(archive);
            } catch (IOException invalid) {
                finish(activity, Text.get(R.string.ChineseImport_invalid) + " " + Job.describe(invalid), false);
                return;
            }
            String exportedName = WorldFiles.stripArchiveExtension(archive.getName()) + ".zip";
            String exported;
            try {
                exported = JavaImport.exportToDownloads(context, archive, exportedName);
            } catch (Exception failure) {
                finish(activity, Text.get(R.string.ChineseImport_failed) + Job.describe(failure), false);
                return;
            }
            setProgressText(activity, R.string.ChineseImport_importing);
            String stage = DOWNLOAD + "/.import-" + UUID.randomUUID().toString();
            String zip = "/storage/emulated/0/" + exported;
            String target = WORLDS + "/" + layout.worldName;
            String root = stage + (layout.rootPrefix.isEmpty() ? "" : "/" + layout.rootPrefix);
            String command = "stage=" + ShizukuShell.quote(stage)
                    + "; target=" + ShizukuShell.quote(target)
                    + "; zip=" + ShizukuShell.quote(zip)
                    + "; root=" + ShizukuShell.quote(root)
                    + "; rm -rf \"$stage\"; mkdir -p \"$stage\" || { echo STAGE_FAILED; exit 0; }"
                    + "; if ! unzip -o -q \"$zip\" -d \"$stage\"; then rm -rf \"$stage\"; echo UNZIP_FAILED; exit 0; fi"
                    + "; if [ ! -f \"$root/level.dat\" ]; then rm -rf \"$stage\"; echo INVALID; exit 0; fi"
                    + "; if [ -e \"$target\" ]; then rm -rf \"$stage\"; echo EXISTS; exit 0; fi"
                    + "; mkdir -p " + ShizukuShell.quote(WORLDS) + " || { rm -rf \"$stage\"; echo MKDIR_FAILED; exit 0; }"
                    + "; if ! mv \"$root\" \"$target\"; then rm -rf \"$stage\"; echo MOVE_FAILED; exit 0; fi"
                    + "; rm -rf \"$stage\"; echo OK";
            String result;
            try {
                result = ShizukuShell.exec(command).trim();
            } catch (IOException failure) {
                cleanupQuietly(stage);
                finish(activity, Text.get(R.string.ChineseImport_failed) + Job.describe(failure), false);
                return;
            }
            if ("OK".equals(result)) {
                finish(activity, Text.get(R.string.ChineseImport_done).replace("$1", layout.worldName), true);
            } else if ("EXISTS".equals(result)) {
                finish(activity, Text.get(R.string.ChineseImport_exists).replace("$1", layout.worldName), false);
            } else if ("INVALID".equals(result)) {
                finish(activity, Text.get(R.string.ChineseImport_invalid), false);
            } else {
                finish(activity, Text.get(R.string.ChineseImport_failed) + result, false);
            }
        });
    }

    private static void cleanupQuietly(String stage) {
        try {
            ShizukuShell.exec("rm -rf " + ShizukuShell.quote(stage));
        } catch (IOException ignored) {
            // The next import uses a fresh staging name; there is nothing else useful to do here.
        }
    }

    private static void finish(FragmentActivity activity, String message, boolean success) {
        activity.runOnUiThread(() -> {
            hideProgress();
            BUSY.set(false);
            Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
        });
    }

    private static void showProgress(Activity activity, int label) {
        progressLabel = label;
        View content = LayoutInflater.from(activity).inflate(R.layout.dialog_progress, null, false);
        ((android.widget.TextView) content.findViewById(R.id.progressText)).setText(Text.get(label));
        progress = new MaterialAlertDialogBuilder(activity).setView(content).setCancelable(false).show();
    }

    private static void setProgressText(Activity activity, int label) {
        progressLabel = label;
        activity.runOnUiThread(() -> {
            if (progress != null) {
                ((android.widget.TextView) progress.findViewById(R.id.progressText)).setText(Text.get(label));
            }
        });
    }

    private static void hideProgress() {
        if (progress != null) {
            progress.dismiss();
            progress = null;
        }
    }
}
