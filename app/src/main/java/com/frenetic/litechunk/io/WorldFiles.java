package com.frenetic.litechunk.io;

import com.frenetic.litechunk.R;

import com.frenetic.litechunk.util.Formats;
import com.frenetic.litechunk.util.Localization;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import androidx.documentfile.provider.DocumentFile;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * File plumbing for worlds: SAF staging, zip round tripping and size helpers.
 * <p>
 * Chunker needs real files (LevelDB memory maps its files), so everything is staged into app private storage and only
 * packaged back into a zip at the very end.
 */
public final class WorldFiles {

    private static final int BUFFER = 64 * 1024;
    private static final int MAX_DEPTH = 3;
    /** Bytes of a header needed to tell the containers apart. */
    private static final int SNIFF_BYTES = 8;

    private WorldFiles() {
    }

    /**
     * Archive containers, recognised from the file header rather than the name. Only {@link #ZIP}
     * is readable here ({@code java.util.zip} reports other containers as an empty archive instead
     * of failing, which used to surface as "no level.dat found").
     */
    public enum Container {ZIP, RAR, SEVEN_Z, GZIP, TAR, OTHER, UNKNOWN}

    /** Recognise a container from an already open stream, leaving it at position 0. */
    public static Container sniff(InputStream input) throws IOException {
        if (!input.markSupported()) {
            return Container.UNKNOWN;
        }
        input.mark(SNIFF_BYTES);
        byte[] header = new byte[SNIFF_BYTES];
        int read = 0;
        while (read < header.length) {
            int step = input.read(header, read, header.length - read);
            if (step <= 0) {
                break;
            }
            read += step;
        }
        input.reset();
        return containerOf(header, read);
    }

    /** Recognise a container from a file on disk. */
    public static Container sniff(File file) {
        String name = file.getName().toLowerCase(Locale.ROOT);
        // tar has no magic at offset 0 ("ustar" sits at 257), so the name is the only cheap way to spot it
        if (name.endsWith(".tar")) {
            return Container.TAR;
        }
        try (InputStream input = new BufferedInputStream(new FileInputStream(file), SNIFF_BYTES)) {
            return sniff(input);
        } catch (IOException unreadable) {
            return Container.OTHER;
        }
    }

    private static Container containerOf(byte[] header, int length) {
        if (length >= 4 && header[0] == 'P' && header[1] == 'K'
                && (header[2] == 3 || header[2] == 5 || header[2] == 7)
                && (header[3] == 4 || header[3] == 6 || header[3] == 8)) {
            return Container.ZIP; // local file, empty archive, or spanned archive header
        }
        if (length >= 6 && header[0] == 'R' && header[1] == 'a' && header[2] == 'r' && header[3] == '!'
                && header[4] == 0x1A && header[5] == 0x07) {
            return Container.RAR;
        }
        if (length >= 6 && header[0] == 0x37 && header[1] == 0x7A && header[2] == (byte) 0xBC
                && header[3] == (byte) 0xAF && header[4] == 0x27 && header[5] == 0x1C) {
            return Container.SEVEN_Z;
        }
        if (length >= 2 && header[0] == 0x1F && header[1] == (byte) 0x8B) {
            return Container.GZIP;
        }
        return Container.OTHER;
    }

    /** Whether unpacking produced nothing at all, which is how a container we cannot read usually looks. */
    static boolean isEmptyTree(File directory) {
        File[] children = directory.listFiles();
        if (children == null) {
            return true;
        }
        for (File child : children) {
            if (child.isFile() || !isEmptyTree(child)) {
                return false;
            }
        }
        return true;
    }

    static void unzip(InputStream input, File destination) throws IOException {
        if (!destination.isDirectory() && !destination.mkdirs()) {
            throw new IOException(Localization.get(R.string.WorldFiles_03));
        }
        String rootPath = destination.getCanonicalPath();

        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(input))) {
            byte[] buffer = new byte[BUFFER];
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if (name == null || name.isEmpty() || name.startsWith("__MACOSX")) {
                    continue;
                }
                File target = new File(destination, name);
                String path = target.getCanonicalPath();
                if (!path.equals(rootPath) && !path.startsWith(rootPath + File.separator)) {
                    throw new IOException(Localization.get(R.string.WorldFiles_04) + name);
                }
                if (entry.isDirectory()) {
                    //noinspection ResultOfMethodCallIgnored
                    target.mkdirs();
                    continue;
                }
                File parent = target.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                    throw new IOException(Localization.get(R.string.WorldFiles_05) + parent.getName());
                }
                try (OutputStream out = new FileOutputStream(target)) {
                    int read;
                    while ((read = zip.read(buffer)) > 0) {
                        out.write(buffer, 0, read);
                    }
                }
            }
        }
    }

    /**
     * Finds the folder that actually holds {@code level.dat}, unwrapping archives that contain a single wrapper
     * directory (which is what most world exporters produce).
     */
    public static File locateWorldRoot(File directory) {
        return locateWorldRoot(directory, MAX_DEPTH);
    }

    private static File locateWorldRoot(File directory, int depth) {
        if (directory == null || !directory.isDirectory()) {
            return null;
        }
        if (isWorld(directory)) {
            return directory;
        }
        if (depth <= 0) {
            return null;
        }
        File[] children = directory.listFiles(File::isDirectory);
        if (children == null) {
            return null;
        }
        for (File child : children) {
            if (child.getName().startsWith("__MACOSX")) {
                continue;
            }
            if (isWorld(child)) {
                return child;
            }
        }
        for (File child : children) {
            if (child.getName().startsWith("__MACOSX")) {
                continue;
            }
            File nested = locateWorldRoot(child, depth - 1);
            if (nested != null) {
                return nested;
            }
        }
        return null;
    }

    /**
     * Total size of a picked folder, walked through the content provider; used only to warn before
     * importing something huge, so an unreadable provider reports -1 instead of failing.
     *
     * @param context  a context.
     * @param treeUri  the tree the user picked.
     * @return the summed size in bytes, or -1 when it cannot be read.
     */
    public static long treeSize(Context context, Uri treeUri) {
        try {
            DocumentFile root = DocumentFile.fromTreeUri(context, treeUri);
            return root == null ? -1L : sizeOf(root);
        } catch (RuntimeException failure) {
            return -1L;
        }
    }

    private static long sizeOf(DocumentFile document) {
        if (document.isDirectory()) {
            long sum = 0L;
            for (DocumentFile child : document.listFiles()) {
                sum += sizeOf(child);
            }
            return sum;
        }
        return Math.max(0L, document.length());
    }

    public static boolean isWorld(File directory) {
        return new File(directory, "level.dat").isFile();
    }

    public static void copyTree(Context context, Uri treeUri, File destination) throws IOException {
        DocumentFile root = DocumentFile.fromTreeUri(context, treeUri);
        if (root == null || !root.exists()) {
            throw new IOException(Localization.get(R.string.WorldFiles_06));
        }
        copyDocument(context, root, destination);
    }

    private static void copyDocument(Context context, DocumentFile source, File destination) throws IOException {
        if (source.isDirectory()) {
            if (!destination.isDirectory() && !destination.mkdirs()) {
                throw new IOException(Localization.get(R.string.WorldFiles_07) + destination.getName());
            }
            for (DocumentFile child : source.listFiles()) {
                String name = child.getName();
                if (name == null) {
                    continue;
                }
                copyDocument(context, child, new File(destination, name));
            }
            return;
        }

        try (InputStream in = context.getContentResolver().openInputStream(source.getUri());
             OutputStream out = new FileOutputStream(destination)) {
            if (in == null) {
                throw new IOException(Localization.get(R.string.WorldFiles_08) + source.getName());
            }
            copy(in, out);
        }
    }

    /**
     * Pack a converted world into a {@code .zip} / {@code .mcworld}. The compression level is
     * deliberately never changed per entry: {@link ZipOutputStream#setLevel(int)} re-initialises
     * the stream's single {@link Deflater}, and on ART (Android 11) that corrupts the stream
     * ("invalid compressed data to inflate" on the next stored entry) while the conversion reports
     * success. Storing {@code .ldb} tables needs no deflater, so nothing ever switches; see
     * {@link #storeAsIs(String)}.
     */
    public static void zip(File directory, File zipFile) throws IOException {
        File parent = zipFile.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException(Localization.get(R.string.WorldFiles_09));
        }
        try (ZipOutputStream zip = new ZipOutputStream(
                new BufferedOutputStream(new FileOutputStream(zipFile), BUFFER))) {
            addToZip(zip, directory, "");
        }
    }

    /**
     * @param entryName the name this file will have inside the archive, empty for the root directory.
     */
    private static void addToZip(ZipOutputStream zip, File file, String entryName) throws IOException {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                String prefix = entryName.isEmpty() ? "" : entryName + "/";
                for (File child : children) {
                    addToZip(zip, child, prefix + child.getName());
                }
            }
            return;
        }
        if (entryName.isEmpty()) {
            return;
        }
        if (storeAsIs(entryName)) {
            // STORED needs size and CRC up front: one extra read pass, but keeping the deflater out
            // is worth far more than deflate would save (already-compressed data shrinks by 4% at most).
            long size = file.length();
            CRC32 crc = new CRC32();
            try (InputStream in = new BufferedInputStream(new FileInputStream(file), BUFFER)) {
                byte[] buffer = new byte[BUFFER];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    crc.update(buffer, 0, read);
                }
            }
            ZipEntry entry = new ZipEntry(entryName);
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(size);
            entry.setCompressedSize(size);
            entry.setCrc(crc.getValue());
            zip.putNextEntry(entry);
            try (InputStream in = new BufferedInputStream(new FileInputStream(file), BUFFER)) {
                byte[] buffer = new byte[BUFFER];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    zip.write(buffer, 0, read);
                }
            }
            zip.closeEntry();
            return;
        }
        zip.putNextEntry(new ZipEntry(entryName));
        try (InputStream in = new BufferedInputStream(new FileInputStream(file), BUFFER)) {
            byte[] buffer = new byte[BUFFER];
            int read;
            while ((read = in.read(buffer)) > 0) {
                zip.write(buffer, 0, read);
            }
        }
        zip.closeEntry();
    }

    /**
     * Whether an entry is copied into the archive without deflating, per file type:
     * <ul>
     *   <li>{@code db/*.ldb}: LevelDB tables already zlib-compressed block by block
     *       ({@code CompressionType.ZLIB_RAW}). Measured on a 257 MB world: 66.1 MB → 64.0 MB (4%)
     *       and 3.7 s to deflate vs 0.1 s stored — the only case where no compression wins.</li>
     *   <li>{@code db/*.log}: the LevelDB write-ahead log is <em>not</em> compressed (103.3 MB →
     *       11.0 MB); this is where the archive actually gets small, so it keeps the default level.</li>
     *   <li>Java region files: mostly 4 KB sector padding and repeated zlib headers; level 1 vs 6
     *       differs by 0.7% of size, so they keep the default level too (switching levels per entry
     *       corrupts the archive on ART, see {@link #zip(File, File)}).</li>
     * </ul>
     * @param entryName the path inside the archive.
     * @return true when the entry should be stored instead of deflated.
     */
    private static boolean storeAsIs(String entryName) {
        String lower = entryName.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        String extension = dot == -1 ? "" : lower.substring(dot + 1);
        return "ldb".equals(extension) || "sst".equals(extension);
    }

    /**
     * Whether a file name in {@code output/} is an archive the file page should list.
     * <p>
     * Wider than what the converter writes: the file page also accepts a save the user brought themselves, and
     * Arcana lets the details screen read the formats the engine cannot. {@code .tar.gz} needs no entry of its own,
     * it ends with {@code .gz}.
     *
     * @param name the file name.
     * @return true when the name looks like an archive.
     */
    public static boolean isOutputArchive(String name) {
        String lower = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        return lower.endsWith(".zip") || lower.endsWith(".mcworld") || lower.endsWith(".7z")
                || lower.endsWith(".rar") || lower.endsWith(".tar") || lower.endsWith(".gz")
                || lower.endsWith(".tgz");
    }

    public static long size(File file) {
        if (file == null) {
            return 0L;
        }
        if (file.isFile()) {
            return file.length();
        }
        File[] children = file.listFiles();
        long total = 0L;
        if (children != null) {
            for (File child : children) {
                total += size(child);
            }
        }
        return total;
    }

    public static String humanSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        double value = bytes;
        String[] units = {"KB", "MB", "GB"};
        for (String unit : units) {
            value /= 1024D;
            if (value < 1024D || "GB".equals(unit)) {
                return String.format(Locale.US, "%.1f %s", value, unit);
            }
        }
        return bytes + " B";
    }

    public static boolean delete(File file) {
        if (file == null || !file.exists()) {
            return true;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    delete(child);
                }
            }
        }
        return file.delete();
    }

    public static String displayName(Context context, Uri uri) {
        try (Cursor cursor = context.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    String name = cursor.getString(index);
                    if (name != null && !name.isEmpty()) {
                        return name;
                    }
                }
            }
        } catch (Exception ignored) {
            // Fall back to the last path segment.
        }
        String segment = uri.getLastPathSegment();
        return segment == null ? Localization.get(R.string.WorldFiles_10) : segment;
    }

    static String suggestName(String sourceName, boolean javaTarget) {
        return baseName(sourceName) + (javaTarget ? ".zip" : ".mcworld");
    }

    /** Strip the extension and any character a file system or a content provider would reject. */
    public static String baseName(String sourceName) {
        String base = sourceName == null ? "world" : sourceName;
        int dot = base.lastIndexOf('.');
        if (dot > 0) {
            base = base.substring(0, dot);
        }
        base = base.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return base.isEmpty() ? "world" : base;
    }

    /**
     * Drop only a known archive extension, keeping dots that belong to the world's own name
     * ({@link #baseName} cuts at the last dot, which mangles names like "世界 v1.2.mcworld").
     */
    public static String stripArchiveExtension(String name) {
        if (name == null) {
            return "world";
        }
        String lower = name.toLowerCase(Locale.ROOT);
        for (String extension : new String[]{".mcworld", ".zip"}) {
            if (lower.endsWith(extension)) {
                String trimmed = name.substring(0, name.length() - extension.length()).trim();
                return trimmed.isEmpty() ? "world" : trimmed;
            }
        }
        return baseName(name);
    }

    /**
     * Find a name that does not collide, so converting the same world twice keeps both results
     * instead of silently overwriting the first one.
     */
    public static File unique(File directory, String name) {
        File candidate = new File(directory, name);
        if (!candidate.exists()) {
            return candidate;
        }
        // Split at the last dot rather than reusing baseName(): a world may legitimately contain a dot ("我的世界
        // v1.2"), and baseName() would treat the tail as the extension and produce "我的世界 v1 (2).2".
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String extension = dot > 0 ? name.substring(dot) : "";
        for (int index = 2; index < 1000; index++) {
            candidate = new File(directory, base + " (" + index + ")" + extension);
            if (!candidate.exists()) {
                return candidate;
            }
        }
        return new File(directory, base + "-" + System.currentTimeMillis() + extension);
    }

    /** Size of a SAF document, or -1 when the provider does not report one. */
    public static long documentSize(Context context, Uri uri) {
        try (Cursor cursor = context.getContentResolver().query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (index >= 0 && !cursor.isNull(index)) {
                    return cursor.getLong(index);
                }
            }
        } catch (Exception ignored) {
            // Not every provider implements SIZE.
        }
        return -1L;
    }

    static void unzip(File archive, File destination) throws IOException {
        try (InputStream in = new BufferedInputStream(new FileInputStream(archive))) {
            unzip(in, destination);
        }
    }

    static void copyTree(File source, File destination) throws IOException {
        if (source == null || !source.exists()) {
            throw new IOException(Localization.get(R.string.WorldFiles_13));
        }
        if (source.isDirectory()) {
            if (!destination.isDirectory() && !destination.mkdirs()) {
                throw new IOException(Localization.get(R.string.WorldFiles_14) + destination.getName());
            }
            File[] children = source.listFiles();
            if (children != null) {
                for (File child : children) {
                    copyTree(child, new File(destination, child.getName()));
                }
            }
            return;
        }
        File parent = destination.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException(Localization.get(R.string.WorldFiles_15) + parent.getName());
        }
        try (InputStream in = new BufferedInputStream(new FileInputStream(source));
             OutputStream out = new BufferedOutputStream(new FileOutputStream(destination))) {
            copy(in, out);
        }
    }

    /**
     * Whether a zip archive holds a Bedrock world, decided by the {@code db/} folder every Bedrock save contains.
     * Used only for labelling the file list, so a cheap central-directory scan is enough.
     */
    public static boolean isBedrockArchive(File archive) {
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(archive)) {
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (name.startsWith("db/")) {
                    return true;
                }
            }
        } catch (Exception ignored) {
            // Unreadable archive: fall back to the extension, which is what the caller already knows.
        }
        return false;
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[BUFFER];
        int read;
        while ((read = in.read(buffer)) > 0) {
            out.write(buffer, 0, read);
        }
    }

    /**
     * Copy a content-resolver stream to a file (needed for RAR and 7z, which read at random
     * offsets and cannot be fed from a stream).
     *
     * @param in     the stream to drain.
     * @param target file to write, replaced if it exists.
     */
    public static void copyTo(InputStream in, File target) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException(Localization.get(R.string.WorldFiles_16));
        }
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(target), BUFFER)) {
            copy(in, out);
        }
    }
}
