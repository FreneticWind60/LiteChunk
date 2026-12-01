package com.frenetic.litechunk;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.documentfile.provider.DocumentFile;
import androidx.fragment.app.FragmentActivity;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.LinearProgressIndicator;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Delivers a finished Java save to an Android Java launcher.
 * <p>
 * There is no intent for this: none of FCL, Zalith Launcher 2 or PojavLauncher accepts a world through
 * {@code ACTION_VIEW}, and two of the three keep their game directory in {@code Android/data}, which third-party
 * apps cannot enter on Android 11+. So the save leaves by one of two roads, and which one applies is fixed by where
 * the launcher stores its worlds:
 * <ul>
 *     <li><b>FCL</b> can keep its data on shared storage ({@code /sdcard/FCL/.minecraft}). One
 *     {@code ACTION_OPEN_DOCUMENT_TREE} grant is enough to write {@code saves/<world>} straight in - no export, no
 *     manual import, and the launcher picks the world up on its next refresh.</li>
 *     <li><b>Zalith Launcher 2 / PojavLauncher</b> live in {@code Android/data}. The save is exported to
 *     {@code Download/LiteChunk} and the launcher is brought to the front with the three taps it takes to import it.</li>
 * </ul>
 * The tree grant is persistent, so the direct road only asks once; a later import skips the picker entirely.
 */
final class JavaImport {

    /** What the requester wants to happen after the sheet choice. */
    interface Chooser {
        /** Write straight into FCL's game directory (the caller owns the SAF launcher for the tree picker). */
        void direct(File archive);

        /** Export the archive and leave the importing to the game. */
        void exportOnly(File archive);
    }

    /** Outcome of a write or an export, delivered on the UI thread. */
    interface Result {
        void done(boolean ok, String message);
    }

    /** Marks an export that cannot be done silently on this API level and needs the SAF "save as" picker. */
    static final class NeedsPicker extends IOException {
        NeedsPicker() {
            super("save-as picker required");
        }
    }

    private static final int BUFFER = 64 * 1024;

    private JavaImport() {
    }

    // ---------------------------------------------------------------------------------------------
    // The sheet
    // ---------------------------------------------------------------------------------------------

    /**
     * Ask where the save should go.
     * <p>
     * Only installed launchers are listed: an entry that would open a Play Store page is one more decision for
     * nothing. The export row is always there, because a launcher may be installed but not be the one the user wants
     * and a plain zip is still useful on a device with none.
     */
    static void showSheet(FragmentActivity activity, File archive, Chooser chooser) {
        BottomSheetDialog sheet = new BottomSheetDialog(activity);
        View content = LayoutInflater.from(activity).inflate(R.layout.sheet_import_java, null);
        ViewGroup rows = content.findViewById(R.id.importRows);

        List<Launchers.Launcher> launchers = Launchers.detect(activity);
        boolean shizuku = ShizukuShell.ready();
        for (Launchers.Launcher launcher : launchers) {
            View row = LayoutInflater.from(activity).inflate(R.layout.row_import_target, rows, false);
            ((TextView) row.findViewById(R.id.targetName)).setText(launcher.label);
            boolean direct = launcher.mode == Launchers.Mode.DIRECT;
            // A launcher whose data directory is only reachable with the shell user gets the better option as soon as
            // Shizuku answers, and the zip route until then.
            boolean viaShell = !direct && shizuku;
            ((TextView) row.findViewById(R.id.targetDetail)).setText(Text.get(direct ? R.string.JavaImport_03
                    : viaShell ? R.string.JavaImport_24 : R.string.JavaImport_04));
            ((ImageView) row.findViewById(R.id.targetIcon)).setImageResource(iconFor(launcher));
            row.setOnClickListener(v -> {
                sheet.dismiss();
                if (direct) {
                    chooser.direct(archive);
                } else if (ShizukuShell.installed(activity)) {
                    ShizukuShell.request(activity, granted -> {
                        if (granted) {
                            writeViaShizuku(activity, launcher, archive);
                        } else {
                            if (!ShizukuShell.running()) {
                                toast(activity, Text.get(R.string.JavaImport_25));
                            } else {
                                toast(activity, Text.get(R.string.JavaImport_26));
                            }
                            exportThenGuide(activity, launcher, archive);
                        }
                    });
                } else {
                    exportThenGuide(activity, launcher, archive);
                }
            });
            rows.addView(row);
        }
        if (launchers.isEmpty()) {
            content.findViewById(R.id.importNone).setVisibility(View.VISIBLE);
        }

        content.findViewById(R.id.rowExportOnly).setOnClickListener(v -> {
            sheet.dismiss();
            chooser.exportOnly(archive);
        });
        sheet.setContentView(content);
        sheet.show();
    }

    /** The tree the picker should open on: FCL's data directory, so the user does not have to find it. */
    static Uri fclTreeHint() {
        return Uri.parse("content://com.android.externalstorage.documents/document/primary%3AFCL%2F.minecraft");
    }

    // ---------------------------------------------------------------------------------------------
    // Direct write into a granted tree
    // ---------------------------------------------------------------------------------------------

    /**
     * Unpack the archive and write it into {@code <tree>/saves/<world>}, or into
     * {@code <tree>/versions/<version>/saves/<world>} when the launcher keeps one save folder per version.
     * <p>
     * Runs off the UI thread: a world is thousands of small files and every one of them is a provider round trip.
     */
    static void writeIntoTree(FragmentActivity activity, Uri tree, File archive, Result result) {
        Context context = activity.getApplicationContext();
        DocumentFile root = DocumentFile.fromTreeUri(context, tree);
        if (root == null || !root.canWrite()) {
            result.done(false, Text.get(R.string.JavaImport_21));
            return;
        }
        String worldName = WorldFiles.stripArchiveExtension(archive.getName());
        showProgress(activity, Text.get(R.string.JavaImport_07));

        Store.get(context).runOnIo(() -> {
            File staging = new File(context.getCacheDir(), "import-java-" + System.nanoTime());
            try {
                WorldFiles.unzip(archive, staging);
                File world = WorldFiles.locateWorldRoot(staging);
                if (world == null) {
                    throw new IOException(Text.get(R.string.JavaImport_13));
                }
                // Which saves folder applies is a property of the installation, not of the world: a launcher with
                // version isolation keeps them inside versions/<version>, and writing to .minecraft/saves there
                // would produce a world the game never lists.
                List<String> versions = versions(context, root);
                activity.runOnUiThread(() -> {
                    if (versions.isEmpty()) {
                        copyInBackground(activity, context, root, null, world, worldName, staging, result);
                    } else {
                        chooseVersion(activity, versions, picked ->
                                copyInBackground(activity, context, root, picked, world, worldName, staging, result));
                    }
                });
            } catch (Exception failure) {
                WorldFiles.delete(staging);
                activity.runOnUiThread(() -> {
                    hideProgress();
                    result.done(false, Job.describe(failure));
                });
            }
        });
    }

    private static void copyInBackground(FragmentActivity activity, Context context, DocumentFile root,
                                         String version, File world, String worldName, File staging, Result result) {
        activity.runOnUiThread(() -> showProgress(activity, Text.get(R.string.JavaImport_07)));
        Store.get(context).runOnIo(() -> {
            try {
                DocumentFile saves = savesDirectory(root, version);
                if (saves == null) {
                    throw new IOException(Text.get(R.string.JavaImport_08));
                }
                String name = uniqueName(saves, worldName);
                DocumentFile target = saves.createDirectory(name);
                if (target == null) {
                    throw new IOException(Text.get(R.string.JavaImport_09) + name);
                }
                copy(context, world, target);
                activity.runOnUiThread(() -> {
                    hideProgress();
                    result.done(true, name);
                });
            } catch (Exception failure) {
                activity.runOnUiThread(() -> {
                    hideProgress();
                    result.done(false, Job.describe(failure));
                });
            } finally {
                WorldFiles.delete(staging);
            }
        });
    }

    /** The version folders a launcher keeps, newest name last; empty when it stores saves in one place. */
    private static List<String> versions(Context context, DocumentFile root) {
        List<String> names = new ArrayList<>();
        DocumentFile versions = root.findFile("versions");
        if (versions == null || !versions.isDirectory()) {
            return names;
        }
        for (DocumentFile child : versions.listFiles()) {
            if (child.isDirectory() && child.getName() != null) {
                names.add(child.getName());
            }
        }
        names.sort(String::compareTo);
        return names;
    }

    private static DocumentFile savesDirectory(DocumentFile root, String version) {
        if (version == null) {
            DocumentFile saves = root.findFile("saves");
            return saves != null && saves.isDirectory() ? saves : root.createDirectory("saves");
        }
        DocumentFile versions = root.findFile("versions");
        DocumentFile folder = versions == null ? null : versions.findFile(version);
        if (folder == null || !folder.isDirectory()) {
            return null;
        }
        DocumentFile saves = folder.findFile("saves");
        return saves != null && saves.isDirectory() ? saves : folder.createDirectory("saves");
    }

    /** {@code world}, then {@code world (2)}: the same world converted twice should not overwrite the first. */
    private static String uniqueName(DocumentFile parent, String name) {
        if (parent.findFile(name) == null) {
            return name;
        }
        for (int index = 2; index < 1000; index++) {
            String candidate = name + " (" + index + ")";
            if (parent.findFile(candidate) == null) {
                return candidate;
            }
        }
        return name + "-" + System.currentTimeMillis();
    }

    /**
     * Copy one real directory into a document tree.
     * <p>
     * The provider is the slow part: {@code findFile} costs a query and the first write to a new document costs
     * another, so every entry in a world is three round trips. It is still the only way in - the launcher's directory
     * is not reachable as a {@link File}.
     */
    private static void copy(Context context, File source, DocumentFile target) throws IOException {
        File[] children = source.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            String name = child.getName();
            if (child.isDirectory()) {
                DocumentFile directory = target.findFile(name);
                if (directory == null || !directory.isDirectory()) {
                    directory = target.createDirectory(name);
                }
                if (directory == null) {
                    throw new IOException(Text.get(R.string.JavaImport_09) + name);
                }
                copy(context, child, directory);
            } else {
                DocumentFile file = target.findFile(name);
                if (file == null) {
                    file = target.createFile("application/octet-stream", name);
                }
                if (file == null) {
                    throw new IOException(Text.get(R.string.JavaImport_09) + name);
                }
                try (InputStream in = new FileInputStream(child);
                     OutputStream out = context.getContentResolver().openOutputStream(file.getUri(), "wt")) {
                    if (out == null) {
                        throw new IOException(Text.get(R.string.JavaImport_09) + name);
                    }
                    byte[] buffer = new byte[BUFFER];
                    int read;
                    while ((read = in.read(buffer)) > 0) {
                        out.write(buffer, 0, read);
                    }
                }
            }
        }
    }

    /** Offer the version folders the installation keeps, plus the shared saves folder as the default. */
    private static void chooseVersion(FragmentActivity activity, List<String> versions,
                                      java.util.function.Consumer<String> picked) {
        String[] labels = new String[versions.size() + 1];
        labels[0] = Text.get(R.string.JavaImport_05);
        for (int index = 0; index < versions.size(); index++) {
            labels[index + 1] = versions.get(index);
        }
        new MaterialAlertDialogBuilder(activity)
                .setTitle(Text.get(R.string.JavaImport_06))
                .setItems(labels, (dialog, which) -> picked.accept(which == 0 ? null : versions.get(which - 1)))
                .setNegativeButton(Text.get(R.string.action_cancel), (dialog, which) -> hideProgress())
                .setCancelable(false)
                .show();
    }

    // ---------------------------------------------------------------------------------------------
    // Shizuku
    // ---------------------------------------------------------------------------------------------

    /**
     * Hand the job to the shell user: export a zip into {@code Download/LiteChunk} (so a copy survives a failed
     * write), then let {@code unzip} drop it straight into the launcher's {@code Android/data} game directory.
     * <p>
     * The launchers keep saves under a shared {@code .minecraft/saves} or under one saves folder per version, so the
     * versions are listed through the shell and offered the same way the FCL path does it.
     */
    static void writeViaShizuku(FragmentActivity activity, Launchers.Launcher launcher, File archive) {
        Context context = activity.getApplicationContext();
        String name = WorldFiles.stripArchiveExtension(archive.getName()) + ".zip";
        showProgress(activity, Text.get(R.string.JavaImport_10));
        Store.get(context).runOnIo(() -> {
            String where;
            try {
                where = exportToDownloads(context, archive, name);
            } catch (Exception failure) {
                activity.runOnUiThread(() -> {
                    hideProgress();
                    toast(activity, Text.get(R.string.JavaImport_11) + Job.describe(failure));
                });
                return;
            }
            String base = "/storage/emulated/0/Android/data/" + launcher.packageName + "/files/.minecraft";
            List<String> versions = new ArrayList<>();
            try {
                String listing = ShizukuShell.exec("ls -1 " + ShizukuShell.quote(base + "/versions") + " 2>/dev/null");
                for (String line : listing.split("\n")) {
                    String version = line.trim();
                    if (!version.isEmpty()) {
                        versions.add(version);
                    }
                }
            } catch (IOException ignored) {
                // No versions folder (or an empty one): the shared saves folder is then the only target.
            }
            String zip = "/storage/emulated/0/" + where;
            String world = WorldFiles.stripArchiveExtension(name);
            activity.runOnUiThread(() -> {
                hideProgress();
                chooseVersion(activity, versions, version -> unzipInto(activity, launcher, zip, world, base, version));
            });
        });
    }

    private static void unzipInto(FragmentActivity activity, Launchers.Launcher launcher, String zip, String world,
                                  String base, String version) {
        showProgress(activity, Text.get(R.string.JavaImport_07));
        Store.get(activity.getApplicationContext()).runOnIo(() -> {
            String saves = version == null ? base + "/saves" : base + "/versions/" + version + "/saves";
            String target = saves + "/" + world;
            try {
                ShizukuShell.exec("mkdir -p " + ShizukuShell.quote(target)
                        + " && unzip -o -q " + ShizukuShell.quote(zip) + " -d " + ShizukuShell.quote(target));
            } catch (IOException failure) {
                String reason = failure.getMessage() == null ? failure.toString() : failure.getMessage();
                activity.runOnUiThread(() -> {
                    hideProgress();
                    toast(activity, Text.get(R.string.JavaImport_27) + reason);
                });
                return;
            }
            String label = "Android/data/" + launcher.packageName + "/files/.minecraft/"
                    + (version == null ? "saves" : "versions/" + version + "/saves") + "/" + world;
            activity.runOnUiThread(() -> {
                hideProgress();
                toast(activity, Text.get(R.string.JavaImport_23).replace("$1", label));
            });
        });
    }

    /**
     * The launcher's own mark where we have one.
     * <p>
     * The rows are told apart by name, but a device with all three installed reads faster with the icons in front:
     * the two launchers whose marks are drawn in the project's icon style get theirs, and anything without a mark
     * (Fold Craft Launcher) keeps the generic game pad.
     */
    private static int iconFor(Launchers.Launcher launcher) {
        if (Launchers.ZL2.equals(launcher.packageName)) {
            return R.drawable.ic_launcher_zl2;
        }
        if (Launchers.POJAV.equals(launcher.packageName) || Launchers.POJAV_DEBUG.equals(launcher.packageName)) {
            return R.drawable.ic_launcher_pojav;
        }
        return R.drawable.ic_game;
    }

    private static void toast(Activity activity, String message) {
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
    }

    // ---------------------------------------------------------------------------------------------
    // Export
    // ---------------------------------------------------------------------------------------------

    /**
     * Put a copy of the archive where a file picker can see it, then hand over to the launcher's own import screen.
     * <p>
     * On API 29+ {@code MediaStore} writes into {@code Download/LiteChunk} with no permission and no dialog; below
     * that the caller has to show the "save as" picker, which is why {@link NeedsPicker} exists.
     */
    static void exportThenGuide(FragmentActivity activity, Launchers.Launcher launcher, File archive) {
        Context context = activity.getApplicationContext();
        String name = WorldFiles.stripArchiveExtension(archive.getName()) + ".zip";
        showProgress(activity, Text.get(R.string.JavaImport_10));
        Store.get(context).runOnIo(() -> {
            String where;
            try {
                where = exportToDownloads(context, archive, name);
            } catch (NeedsPicker picker) {
                activity.runOnUiThread(() -> {
                    hideProgress();
                    if (activity instanceof MainActivity main) {
                        main.startExport(archive, name);
                    }
                });
                return;
            } catch (Exception failure) {
                activity.runOnUiThread(() -> {
                    hideProgress();
                    Toast.makeText(activity, Text.get(R.string.JavaImport_11) + Job.describe(failure), Toast.LENGTH_LONG).show();
                });
                return;
            }
            activity.runOnUiThread(() -> {
                hideProgress();
                guide(activity, launcher, where, name);
            });
        });
    }

    private static String exportToDownloads(Context context, File archive, String name) throws IOException {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw new NeedsPicker();
        }
        String relative = Environment.DIRECTORY_DOWNLOADS + "/LiteChunk";
        // Exporting the same world twice should replace the previous copy: the instructions name one file, and a
        // stack of "world (1).zip / world (2).zip" makes them ambiguous.
        removePrevious(context, name, relative);
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, relative);
        Uri target = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (target == null) {
            throw new IOException(Text.get(R.string.JavaImport_12));
        }
        try (InputStream in = new FileInputStream(archive);
             OutputStream out = context.getContentResolver().openOutputStream(target)) {
            if (out == null) {
                throw new IOException(Text.get(R.string.JavaImport_12));
            }
            byte[] buffer = new byte[BUFFER];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        } catch (IOException failure) {
            context.getContentResolver().delete(target, null, null);
            throw failure;
        }
        // MediaStore renames a collision to "name (1).zip", and the instructions have to point at the name that
        // actually exists - otherwise the user hunts for a file the picker will never show.
        return Environment.DIRECTORY_DOWNLOADS + "/LiteChunk/" + displayName(context, target, name);
    }

    /** Drop an earlier export of the same world, so the name in the instructions stays the one on disk. */
    private static void removePrevious(Context context, String name, String relative) {
        Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        // RELATIVE_PATH is stored with a trailing slash, but not every provider agrees; try both so a stale copy
        // cannot survive and force MediaStore to rename the new one.
        for (String path : new String[]{relative + "/", relative}) {
            try {
                context.getContentResolver().delete(collection,
                        MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                        new String[]{name, path});
            } catch (RuntimeException ignored) {
                // A provider that refuses the delete simply leaves the old file; insert still renames.
            }
        }
    }

    private static String displayName(Context context, Uri document, String fallback) {
        try (android.database.Cursor cursor = context.getContentResolver()
                .query(document, new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME);
                if (index >= 0 && !cursor.isNull(index)) {
                    return cursor.getString(index);
                }
            }
        } catch (RuntimeException ignored) {
            // The name only matters for the instructions; the file itself is written already.
        }
        return fallback;
    }

    /** The three taps the launcher needs, plus a button that puts it in front of the user. */
    private static void guide(FragmentActivity activity, Launchers.Launcher launcher, String where, String name) {
        String steps = launcher.packageName.startsWith(Launchers.ZL2)
                ? Text.get(R.string.JavaImport_15)
                : Text.get(R.string.JavaImport_16);
        new MaterialAlertDialogBuilder(activity)
                .setTitle(Text.get(R.string.JavaImport_14).replace("$1", launcher.shortName()))
                .setMessage(Text.get(R.string.JavaImport_17).replace("$1", where) + "\n\n" + steps)
                .setNegativeButton(Text.get(R.string.action_cancel), null)
                .setPositiveButton(Text.get(R.string.JavaImport_18).replace("$1", launcher.shortName()),
                        (dialog, which) -> Launchers.open(activity, launcher))
                .show();
    }

    // ---------------------------------------------------------------------------------------------
    // Progress
    // ---------------------------------------------------------------------------------------------

    private static androidx.appcompat.app.AlertDialog progress;

    private static void showProgress(Activity activity, String message) {
        hideProgress();
        View content = LayoutInflater.from(activity).inflate(R.layout.dialog_progress, null, false);
        ((TextView) content.findViewById(R.id.progressText)).setText(message);
        ((LinearProgressIndicator) content.findViewById(R.id.progressBar)).setIndeterminate(true);
        progress = new MaterialAlertDialogBuilder(activity)
                .setView(content)
                .setCancelable(false)
                .show();
    }

    private static void hideProgress() {
        if (progress != null) {
            try {
                progress.dismiss();
            } catch (RuntimeException ignored) {
                // The activity may already be finishing.
            }
            progress = null;
        }
    }

    // ---------------------------------------------------------------------------------------------

    /** A tree the app already holds, so a repeat import can skip the picker. */
    static Uri rememberedTree(Context context) {
        for (android.content.UriPermission permission : context.getContentResolver().getPersistedUriPermissions()) {
            String path = permission.getUri().getPath();
            if (permission.isWritePermission() && path != null && path.endsWith("primary:FCL/.minecraft")) {
                return permission.getUri();
            }
        }
        return null;
    }
}
