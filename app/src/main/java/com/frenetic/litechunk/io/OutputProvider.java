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

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsProvider;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.Arrays;
import java.util.Comparator;

/**
 * Exposes the conversion output as a system document provider.
 * <p>
 * The converted zips live under {@code Android/data/com.frenetic.litechunk/files/output}, which the document pickers
 * of the Java launchers cannot show either: {@code Android/data} is hidden from SAF by the platform. Launchers import
 * worlds through that very picker, so without this provider the only route is exporting a copy to {@code Download}
 * first. With it, "import world" in Zalith Launcher / PojavLauncher lists a "LiteChunk output" entry directly.
 * <p>
 * Read-only on purpose: nothing in the provider writes, and the app itself keeps owning the directory.
 */
public final class OutputProvider extends DocumentsProvider {

    private static final String ROOT_ID = "output";
    private static final String ROOT_DOCUMENT = "root";
    private static final String FILE_PREFIX = "f:";

    private static final String[] DEFAULT_ROOT_PROJECTION = {
            DocumentsContract.Root.COLUMN_ROOT_ID,
            DocumentsContract.Root.COLUMN_DOCUMENT_ID,
            DocumentsContract.Root.COLUMN_TITLE,
            DocumentsContract.Root.COLUMN_SUMMARY,
            DocumentsContract.Root.COLUMN_ICON,
            DocumentsContract.Root.COLUMN_FLAGS,
            DocumentsContract.Root.COLUMN_MIME_TYPES,
    };

    private static final String[] DEFAULT_DOCUMENT_PROJECTION = {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_FLAGS,
    };

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor queryRoots(String[] projection) {
        MatrixCursor cursor = new MatrixCursor(projection == null ? DEFAULT_ROOT_PROJECTION : projection);
        MatrixCursor.RowBuilder row = cursor.newRow();
        put(cursor, row, DocumentsContract.Root.COLUMN_ROOT_ID, ROOT_ID);
        put(cursor, row, DocumentsContract.Root.COLUMN_DOCUMENT_ID, ROOT_DOCUMENT);
        put(cursor, row, DocumentsContract.Root.COLUMN_TITLE, getContext() == null
                ? "LiteChunk" : getContext().getString(R.string.provider_output_title));
        put(cursor, row, DocumentsContract.Root.COLUMN_SUMMARY, getContext() == null
                ? null : getContext().getString(R.string.provider_output_summary));
        put(cursor, row, DocumentsContract.Root.COLUMN_ICON, R.drawable.ic_folder);
        put(cursor, row, DocumentsContract.Root.COLUMN_FLAGS,
                DocumentsContract.Root.FLAG_LOCAL_ONLY | DocumentsContract.Root.FLAG_SUPPORTS_IS_CHILD);
        put(cursor, row, DocumentsContract.Root.COLUMN_MIME_TYPES, "*/*");
        return cursor;
    }

    @Override
    public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        MatrixCursor cursor = new MatrixCursor(projection == null ? DEFAULT_DOCUMENT_PROJECTION : projection);
        include(cursor, documentId);
        return cursor;
    }

    @Override
    public Cursor queryChildDocuments(String parentDocumentId, String[] projection, String sortOrder)
            throws FileNotFoundException {
        File directory = resolve(parentDocumentId);
        if (!directory.isDirectory()) {
            throw new FileNotFoundException(parentDocumentId);
        }
        MatrixCursor cursor = new MatrixCursor(projection == null ? DEFAULT_DOCUMENT_PROJECTION : projection);
        File[] children = directory.listFiles();
        if (children == null) {
            return cursor;
        }
        Arrays.sort(children, Comparator
                .comparing(File::isDirectory).reversed()
                .thenComparing(File::getName, String.CASE_INSENSITIVE_ORDER));
        for (File child : children) {
            include(cursor, idOf(child));
        }
        return cursor;
    }

    @Override
    public boolean isChildDocument(String parentDocumentId, String documentId) {
        if (ROOT_DOCUMENT.equals(parentDocumentId)) {
            return true;
        }
        String parent = pathOf(parentDocumentId);
        String child = pathOf(documentId);
        return parent != null && child != null && child.startsWith(parent + "/");
    }

    @Override
    public ParcelFileDescriptor openDocument(String documentId, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        if (mode != null && mode.contains("w")) {
            // The provider is a view on files the app owns; letting a picker write here would fight the app's own
            // bookkeeping of what it produced.
            throw new FileNotFoundException("read-only provider");
        }
        File file = resolve(documentId);
        if (!file.isFile()) {
            throw new FileNotFoundException(documentId);
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    // ---------------------------------------------------------------------------------------------

    private void include(MatrixCursor cursor, String documentId) throws FileNotFoundException {
        File file = resolve(documentId);
        MatrixCursor.RowBuilder row = cursor.newRow();
        put(cursor, row, DocumentsContract.Document.COLUMN_DOCUMENT_ID, documentId);
        put(cursor, row, DocumentsContract.Document.COLUMN_DISPLAY_NAME, file.getName());
        put(cursor, row, DocumentsContract.Document.COLUMN_MIME_TYPE, mimeOf(file));
        put(cursor, row, DocumentsContract.Document.COLUMN_SIZE, file.isFile() ? file.length() : null);
        put(cursor, row, DocumentsContract.Document.COLUMN_LAST_MODIFIED, file.lastModified());
        put(cursor, row, DocumentsContract.Document.COLUMN_FLAGS, 0);
    }

    /**
     * Add a column only when the caller asked for it.
     * <p>
     * {@link MatrixCursor.RowBuilder#add(String, Object)} throws {@link IllegalArgumentException} for a column the
     * cursor was not built with, and every picker asks for its own projection. Throwing here would make the whole
     * provider disappear from the drawer (the failure is swallowed upstream), so unknown columns are simply skipped.
     */
    private static void put(MatrixCursor cursor, MatrixCursor.RowBuilder row, String column, Object value) {
        if (value == null || cursor.getColumnIndex(column) < 0) {
            return;
        }
        row.add(column, value);
    }

    private static String mimeOf(File file) {
        if (file.isDirectory()) {
            return DocumentsContract.Document.MIME_TYPE_DIR;
        }
        String extension = MimeTypeMap.getFileExtensionFromUrl(file.getName());
        String mime = extension == null ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
        return mime == null ? "application/octet-stream" : mime;
    }

    private String idOf(File file) {
        String path = relative(file);
        return FILE_PREFIX + path;
    }

    private String relative(File file) {
        String root = output().getAbsolutePath();
        String path = file.getAbsolutePath();
        return path.startsWith(root + "/") ? path.substring(root.length() + 1) : path;
    }

    private String pathOf(String documentId) {
        if (ROOT_DOCUMENT.equals(documentId)) {
            return "";
        }
        return documentId.startsWith(FILE_PREFIX) ? documentId.substring(FILE_PREFIX.length()) : null;
    }

    private File resolve(String documentId) throws FileNotFoundException {
        File root = output();
        String path = pathOf(documentId);
        if (path == null) {
            throw new FileNotFoundException(documentId);
        }
        if (path.isEmpty()) {
            return root;
        }
        File file = new File(root, path);
        // A document id is a claim about a path, so an id containing ".." must not walk out of the output folder.
        if (!file.getAbsolutePath().startsWith(root.getAbsolutePath() + "/")) {
            throw new FileNotFoundException(documentId);
        }
        if (!file.exists()) {
            throw new FileNotFoundException(documentId);
        }
        return file;
    }

    private File output() {
        return Paths.output(getContext());
    }
}
