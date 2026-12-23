package com.frenetic.litechunk.io;

import com.frenetic.litechunk.R;

import com.frenetic.litechunk.ui.LevelActivity;
import com.frenetic.litechunk.util.Formats;
import com.frenetic.litechunk.util.Localization;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.GZIPInputStream;

import be.stef.arcana.extractor.RarExtractor;
import be.stef.arcana.extractor.SevenZExtractor;
import be.stef.arcana.extractor.TarExtractor;
import be.stef.arcana.formats.rar.rar4.Rar4Extractor;
import be.stef.arcana.formats.rar.rar5.Rar5Extractor;
import be.stef.arcana.util.ArcanaConcurrency;

/**
 * Unpacks the archive formats {@code java.util.zip} cannot read (RAR 4/5, 7z, TAR, TAR+GZIP),
 * through a trimmed vendored copy of <a href="https://github.com/RealBurst/arcana">Arcana</a>
 * (Apache-2.0, pure Java, no native code) under {@code be.stef.arcana}.
 */
public final class Archives {

    static {
        // The conversion service already spreads itself over the few cores a phone has; Arcana
        // otherwise spawns one writer per core.
        ArcanaConcurrency.threads = 2;
        // RAR decoders print a per-file progress bar to stdout by default: logcat spam on a phone.
        Rar4Extractor.showProgress = false;
        Rar5Extractor.showProgress = false;
    }

    private Archives() {
    }

    /**
     * Whether the importer can open this container itself.
     *
     * @param container what {@link WorldFiles#sniff(InputStream)} reported.
     * @return true when {@link #extract(File, File, WorldFiles.Container)} handles it.
     */
    public static boolean isSupported(WorldFiles.Container container) {
        switch (container) {
            case ZIP:
            case RAR:
            case SEVEN_Z:
            case TAR:
            case GZIP:
                return true;
            default:
                return false;
        }
    }

    /**
     * Whether the format reads at random offsets (RAR/7z index from the end) and therefore
     * needs to be staged as a real file instead of a stream.
     */
    static boolean needsFile(WorldFiles.Container container) {
        return container == WorldFiles.Container.RAR || container == WorldFiles.Container.SEVEN_Z;
    }

    /**
     * Extract a sequential container straight from a stream.
     *
     * @param in          the archive stream, positioned at its start.
     * @param destination directory to unpack into.
     * @param container   TAR or GZIP (a bare .gz is treated as tar.gz, which is the only shape a world arrives in).
     * @throws Exception when the archive is damaged or is not a tar.
     */
    /**
     * Uncompressed size of the archive, read from its index without unpacking (a 300 MB 7z can
     * legitimately hold 2 GB of world, or be a decompression bomb). GZIP has no index; its trailer
     * holds ISIZE as a little-endian int — good enough for a warning, wraps above 4 GB.
     *
     * @param archive   the archive on disk.
     * @param container what the sniffer said it is.
     * @return the uncompressed size in bytes, or -1 when it cannot be known without unpacking.
     */
    public static long estimatedSize(File archive, WorldFiles.Container container) {
        try {
            switch (container) {
                case RAR:
                    return total(new RarExtractor().list(archive));
                case SEVEN_Z:
                    return total(new SevenZExtractor().list(archive));
                case TAR:
                    return total(new TarExtractor().list(archive));
                case GZIP:
                    return gzipSize(archive);
                default:
                    return -1L;
            }
        } catch (Throwable failure) {
            return -1L;
        }
    }

    private static long total(java.util.List<be.stef.arcana.ArcanaEntry> entries) {
        long sum = 0L;
        for (be.stef.arcana.ArcanaEntry entry : entries) {
            long size = entry.getUncompressedSize();
            if (size > 0L) {
                sum += size;
            }
        }
        return sum > 0L ? sum : -1L;
    }

    /** The ISIZE field at the end of a gzip stream: uncompressed size modulo 2^32. */
    private static long gzipSize(File archive) throws IOException {
        try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(archive, "r")) {
            if (file.length() < 4L) {
                return -1L;
            }
            file.seek(file.length() - 4L);
            byte[] tail = new byte[4];
            file.readFully(tail);
            return (tail[0] & 0xFFL) | (tail[1] & 0xFFL) << 8 | (tail[2] & 0xFFL) << 16 | (tail[3] & 0xFFL) << 24;
        }
    }

    public static void extract(InputStream in, File destination, WorldFiles.Container container) throws Exception {
        switch (container) {
            case TAR:
                new TarExtractor().extract(in, destination);
                break;
            case GZIP: {
                try (InputStream gzip = new GZIPInputStream(in)) {
                    new TarExtractor().extract(gzip, destination);
                }
                break;
            }
            default:
                throw new IOException(Localization.get(R.string.Archives_01));
        }
    }

    /**
     * Extract a non-zip archive. Zip is handled by {@link WorldFiles#unzip} instead, which is
     * faster and needs no third-party code. RAR/7z need a real file ({@link #needsFile}).
     *
     * @param archive     the archive on disk.
     * @param destination directory to unpack into, created if needed.
     * @param container   the container reported by the sniffer.
     * @throws Exception when the archive is damaged, encrypted without a password, or not what it claimed.
     */
    public static void extract(File archive, File destination, WorldFiles.Container container) throws Exception {
        switch (container) {
            case RAR:
                new RarExtractor().extract(archive, destination);
                break;
            case SEVEN_Z:
                new SevenZExtractor().extract(archive, destination);
                break;
            case TAR:
            case GZIP: {
                try (InputStream in = new BufferedInputStream(new FileInputStream(archive), 64 * 1024)) {
                    extract(in, destination, container);
                }
                break;
            }
            default:
                throw new IOException(Localization.get(R.string.Archives_02));
        }
    }
}
