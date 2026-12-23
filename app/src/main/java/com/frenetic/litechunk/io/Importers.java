package com.frenetic.litechunk.io;

import com.frenetic.litechunk.R;

import com.frenetic.litechunk.transfer.Job;
import com.frenetic.litechunk.util.Localization;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import androidx.fragment.app.FragmentActivity;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.UUID;

/**
 * Hands a finished archive to the game.
 * <p>
 * Bedrock on Android accepts a {@code content://} URI and imports a {@code .mcworld} directly. Java edition has no
 * official Android client, so the best that can be done is to open the archive with an installed launcher (Pojav,
 * FCL, Boat) and fall back to the system share sheet when none is there.
 */
public final class Importers {

    static final String BEDROCK_PACKAGE = "com.mojang.minecraftpe";
    static final String CHINESE_PACKAGE = "com.netease.x19";

    /**
     * Android Java launchers that accept an archive through a VIEW intent. Kept in one place so the manifest
     * {@code <queries>} block and this list cannot drift apart.
     */
    static final String[] JAVA_LAUNCHERS = {
            "net.kdt.pojavlaunch",   // PojavLauncher
            "com.tungsten.fcl",      // Fold Craft Launcher
            "com.tungsten.fclauncher",
            "com.boat.launcher",     // Boat
            "com.mio.launcher",
            "com.angnesss.amethyst"  // Amethyst
    };

    private Importers() {
    }

    public enum Target {BEDROCK, JAVA_LAUNCHER, NONE}

    static Target findTarget(Context context, boolean bedrockArchive) {
        PackageManager manager = context.getPackageManager();
        if (bedrockArchive && isInstalled(manager, BEDROCK_PACKAGE)) {
            return Target.BEDROCK;
        }
        for (String launcher : JAVA_LAUNCHERS) {
            if (isInstalled(manager, launcher)) {
                return Target.JAVA_LAUNCHER;
            }
        }
        return Target.NONE;
    }

    static boolean isInstalled(Context context, String packageName) {
        return isInstalled(context.getPackageManager(), packageName);
    }

    private static boolean isInstalled(PackageManager manager, String packageName) {
        try {
            manager.getPackageInfo(packageName, 0);
            return true;
        } catch (PackageManager.NameNotFoundException absent) {
            return false;
        }
    }

    /**
     * Open the archive with the game, or explain why that is not possible on this device.
     *
     * @return true when an intent was actually launched.
     */
    public static boolean openInGame(FragmentActivity activity, File archive, boolean bedrockArchive) {
        Target target = findTarget(activity, bedrockArchive);
        if (target == Target.NONE) {
            Toast.makeText(activity, bedrockArchive
                    ? Localization.get(R.string.Importers_01)
                    : Localization.get(R.string.Importers_02), Toast.LENGTH_SHORT).show();
            share(activity, archive, bedrockArchive);
            return false;
        }

        if (target == Target.BEDROCK) {
            // A package-scoped Intent cannot be wrapped in ACTION_CHOOSER: Android 16 reports that no
            // activity can handle it. BEDROCK_PACKAGE is explicit, so launch that activity directly.
            return openWorldArchive(activity, archive, BEDROCK_PACKAGE);
        }
        return launchArchive(activity, archive, "application/zip", null, true);
    }

    /**
     * Hand a {@code .mcworld} owned by LiteChunk to the Chinese Edition. Its manifest advertises VIEW for
     * content URIs whose path ends in .mcworld, so no privileged directory access is needed.
     */
    static boolean openChineseInGame(FragmentActivity activity, File archive) {
        return openWorldArchive(activity, archive, CHINESE_PACKAGE);
    }

    /**
     * Both games' VIEW filters only accept a world whose path ends in {@code .mcworld}. Files on the Files
     * tab are allowed to keep their original {@code .zip} name, so hand the game a private cache copy with
     * the extension it requires instead of renaming the user's file. Copy off the UI thread; archives can be
     * hundreds of megabytes.
     */
    private static boolean openWorldArchive(FragmentActivity activity, File archive, String packageName) {
        if (archive.getName().toLowerCase(Locale.ROOT).endsWith(".mcworld")) {
            return launchArchive(activity, archive, "application/octet-stream", packageName, false);
        }
        activity.runOnUiThread(() -> Toast.makeText(activity, Localization.get(R.string.Importers_preparing),
                Toast.LENGTH_SHORT).show());
        new Thread(() -> {
            File staged = null;
            try {
                staged = stageWorldArchive(activity, archive);
                final File launch = staged;
                activity.runOnUiThread(() ->
                        launchArchive(activity, launch, "application/octet-stream", packageName, false));
            } catch (IOException | RuntimeException failure) {
                final File cleanup = staged;
                activity.runOnUiThread(() -> {
                    if (cleanup != null) deleteTree(cleanup.getParentFile());
                    Toast.makeText(activity, Localization.get(R.string.Importers_04) + Job.describe(failure),
                            Toast.LENGTH_LONG).show();
                });
            }
        }, "litechunk-import").start();
        return true;
    }

    private static File stageWorldArchive(Context context, File archive) throws IOException {
        File cache = new File(context.getCacheDir(), "import");
        deleteTree(cache);
        File directory = new File(cache, UUID.randomUUID().toString());
        if (!directory.mkdirs()) throw new IOException("cannot create " + directory);
        String name = archive.getName();
        String worldName = name + ".mcworld";
        File staged = new File(directory, worldName);
        try (InputStream in = new FileInputStream(archive); OutputStream out = new FileOutputStream(staged)) {
            byte[] buffer = new byte[128 * 1024];
            int count;
            while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
        }
        return staged;
    }

    /** Only called for a directory this class created under cache/import. */
    private static void deleteTree(File file) {
        if (file == null) return;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    private static boolean launchArchive(FragmentActivity activity, File archive, String mime,
                                         String packageName, boolean chooser) {
        try {
            Uri uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".files", archive);
            Intent intent = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            // Some receivers only look at the ClipData for the read grant.
            intent.setClipData(ClipData.newRawUri(archive.getName(), uri));
            if (packageName != null) {
                intent.setPackage(packageName);
            }
            activity.startActivity(chooser
                    ? Intent.createChooser(intent, Localization.get(R.string.Importers_03))
                    : intent);
            return true;
        } catch (RuntimeException failure) {
            Toast.makeText(activity, Localization.get(R.string.Importers_04) + Job.describe(failure), Toast.LENGTH_LONG).show();
            return false;
        }
    }

    public static void share(FragmentActivity activity, File archive, boolean bedrockArchive) {
        Uri uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".files", archive);
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType(bedrockArchive ? "application/octet-stream" : "application/zip")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(ClipData.newRawUri(archive.getName(), uri));
        try {
            activity.startActivity(Intent.createChooser(send, Localization.get(R.string.Importers_05)));
        } catch (RuntimeException failure) {
            Toast.makeText(activity, Localization.get(R.string.Importers_06) + Job.describe(failure), Toast.LENGTH_LONG).show();
        }
    }
}
