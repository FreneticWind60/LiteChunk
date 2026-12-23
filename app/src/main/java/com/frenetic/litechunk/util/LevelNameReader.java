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

package com.frenetic.litechunk.util;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.GZIPInputStream;

/**
 * Reads {@code Data.LevelName} out of a (already plaintext) {@code level.dat}.
 *
 * <p>level.dat is gzip-compressed little-endian NBT. Only {@code Data.LevelName} is needed here, so this parser skips
 * every other payload instead of allocating a full NBT tree. It intentionally reads uncompressed input too.
 */
public final class LevelNameReader {

    private LevelNameReader() {
    }

    public static String readLevelName(File levelDat) throws IOException {
        try (InputStream raw = new BufferedInputStream(new FileInputStream(levelDat))) {
            raw.mark(2);
            int first = raw.read();
            int second = raw.read();
            raw.reset();
            InputStream decoded = (first == 0x1f && second == 0x8b) ? new GZIPInputStream(raw) : raw;
            try (DataInputStream in = new DataInputStream(decoded)) {
                int rootType = in.readUnsignedByte();
                if (rootType != 10) {
                    throw new IOException("level.dat is not an NBT compound");
                }
                in.readUTF();
                while (true) {
                    int type = in.readUnsignedByte();
                    if (type == 0) {
                        return null;
                    }
                    String name = in.readUTF();
                    if (type == 10 && "Data".equals(name)) {
                        return scanLevelName(in);
                    }
                    skipTag(in, type);
                }
            }
        }
    }

    private static String scanLevelName(DataInputStream in) throws IOException {
        while (true) {
            int type = in.readUnsignedByte();
            if (type == 0) {
                return null;
            }
            String name = in.readUTF();
            if (type == 8 && "LevelName".equals(name)) {
                return in.readUTF();
            }
            skipTag(in, type);
        }
    }

    private static void skipTag(DataInputStream in, int type) throws IOException {
        switch (type) {
            case 1:
                skipFully(in, 1);
                break;
            case 2:
                skipFully(in, 2);
                break;
            case 3:
            case 5:
                skipFully(in, 4);
                break;
            case 4:
            case 6:
                skipFully(in, 8);
                break;
            case 7:
                skipFully(in, checkedLength(in, 1));
                break;
            case 8:
                skipFully(in, in.readUnsignedShort());
                break;
            case 9: {
                int element = in.readUnsignedByte();
                int length = in.readInt();
                if (length < 0) {
                    throw new IOException("negative NBT list length");
                }
                for (int index = 0; index < length; index++) {
                    skipTag(in, element);
                }
                break;
            }
            case 10:
                while (true) {
                    int child = in.readUnsignedByte();
                    if (child == 0) {
                        break;
                    }
                    in.readUTF();
                    skipTag(in, child);
                }
                break;
            case 11:
                skipFully(in, checkedLength(in, 4));
                break;
            case 12:
                skipFully(in, checkedLength(in, 8));
                break;
            default:
                throw new IOException("unknown NBT tag " + type);
        }
    }

    private static long checkedLength(DataInputStream in, int width) throws IOException {
        int length = in.readInt();
        if (length < 0) {
            throw new IOException("negative NBT array length");
        }
        return (long) length * width;
    }

    private static void skipFully(InputStream in, long count) throws IOException {
        while (count > 0) {
            long skipped = in.skip(count);
            if (skipped <= 0) {
                if (in.read() < 0) {
                    throw new EOFException("unexpected end of NBT");
                }
                skipped = 1;
            }
            count -= skipped;
        }
    }
}
