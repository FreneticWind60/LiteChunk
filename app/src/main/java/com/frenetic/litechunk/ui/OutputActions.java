package com.frenetic.litechunk.ui;

import com.frenetic.litechunk.R;

import com.frenetic.litechunk.io.Importers;
import com.frenetic.litechunk.io.WorldFiles;
import com.frenetic.litechunk.transfer.Store;
import com.frenetic.litechunk.util.Localization;

import android.view.LayoutInflater;
import android.view.View;

import androidx.fragment.app.FragmentActivity;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.File;
import java.util.List;

/**
 * The five things a finished archive can be used for, shared by the result list on the conversion page and the
 * output file manager, so both behave identically.
 */
public final class OutputActions {

    public interface OnDeleted {
        void onDeleted();
    }

    private OutputActions() {
    }

    /** Called from the Files page, the only place where archive-level Chinese transformations are offered. */
    static void showSheet(FragmentActivity activity, Store.OutputFile file) {
        showSheet(activity, file, null, true);
    }

    /**
     * @param onDeleted run after the file was deleted, so a caller whose list does not come from a directory scan
     *                  (the round output list) can drop the row instead of showing a file that is already gone.
     */
    static void showSheet(FragmentActivity activity, Store.OutputFile file, OnDeleted onDeleted) {
        showSheet(activity, file, onDeleted, false);
    }

    private static void showSheet(FragmentActivity activity, Store.OutputFile file, OnDeleted onDeleted,
                                  boolean filesPage) {
        BottomSheetDialog sheet = new BottomSheetDialog(activity);
        View content = LayoutInflater.from(activity).inflate(R.layout.sheet_output_actions, null);
        content.<android.widget.TextView>findViewById(R.id.tvTitle).setText(file.name);
        content.<android.widget.TextView>findViewById(R.id.tvSubtitle).setText(
                file.editionLabel() + " · " + WorldFiles.humanSize(file.size));

        content.findViewById(R.id.rowEnqueue).setOnClickListener(view -> {
            sheet.dismiss();
            enqueue(activity, file);
        });
        content.findViewById(R.id.rowDetails).setOnClickListener(view -> {
            sheet.dismiss();
            details(activity, file);
        });
        View encryptChinese = content.findViewById(R.id.rowEncryptChinese);
        View decryptChinese = content.findViewById(R.id.rowDecryptChinese);
        encryptChinese.setVisibility(filesPage && file.canEncryptChinese() ? View.VISIBLE : View.GONE);
        decryptChinese.setVisibility(filesPage && file.canAttemptDecryptChinese() ? View.VISIBLE : View.GONE);
        encryptChinese.setOnClickListener(view -> {
            sheet.dismiss();
            ChineseActions.encrypt(activity, file);
        });
        decryptChinese.setOnClickListener(view -> {
            sheet.dismiss();
            ChineseActions.decrypt(activity, file);
        });
        content.findViewById(R.id.rowExportZip).setOnClickListener(view -> {
            sheet.dismiss();
            export(activity, file, false);
        });
        View exportMcworld = content.findViewById(R.id.rowExportMcworld);
        exportMcworld.setVisibility(file.bedrock ? View.VISIBLE : View.GONE);
        exportMcworld.setOnClickListener(view -> {
            sheet.dismiss();
            export(activity, file, true);
        });
        content.findViewById(R.id.rowShare).setOnClickListener(view -> {
            sheet.dismiss();
            share(activity, file);
        });
        content.findViewById(R.id.rowImport).setOnClickListener(view -> {
            sheet.dismiss();
            importGame(activity, file);
        });
        content.findViewById(R.id.rowDelete).setOnClickListener(view -> {
            sheet.dismiss();
            confirmDelete(activity, java.util.Collections.singletonList(file), onDeleted);
        });

        sheet.setContentView(content);
        sheet.show();
    }

    /** Open the details screen, which reads {@code level.dat} out of the archive into cache. */
    static void details(FragmentActivity activity, Store.OutputFile file) {
        activity.startActivity(new android.content.Intent(activity, LevelActivity.class)
                .putExtra(LevelActivity.EXTRA_PATH, file.file.getAbsolutePath()));
    }

    static void enqueue(FragmentActivity activity, Store.OutputFile file) {
        boolean added = Store.get(activity).enqueue(file.file, file.bedrock);
        android.widget.Toast.makeText(activity,
                added ? Localization.get(R.string.OutputActions_01) : Localization.get(R.string.OutputActions_02), android.widget.Toast.LENGTH_SHORT).show();
        if (added) {
            ((MainActivity) activity).showConvertPage();
        }
    }

    /**
     * Export as a copy with the requested extension; the content is identical, only the name changes.
     * <p>
     * A 7z or rar that the user imported themselves is not a zip: renaming it would hand them a file whose name
     * lies about its content, so those keep the extension they came with.
     */
    static void export(FragmentActivity activity, Store.OutputFile file, boolean mcworld) {
        String lower = file.name.toLowerCase(java.util.Locale.ROOT);
        boolean zipLike = lower.endsWith(".zip") || lower.endsWith(".mcworld");
        String name = zipLike
                ? WorldFiles.baseName(file.name) + (mcworld ? ".mcworld" : ".zip")
                : file.name;
        ((MainActivity) activity).startExport(file.file, name);
    }

    static void share(FragmentActivity activity, Store.OutputFile file) {
        Importers.share(activity, file.file, file.bedrock);
    }

    static void importGame(FragmentActivity activity, Store.OutputFile file) {
        ((MainActivity) activity).importGame(file);
    }

    static void confirmDelete(FragmentActivity activity, List<Store.OutputFile> files, OnDeleted callback) {
        if (files.isEmpty()) {
            return;
        }
        if (ChineseActions.isBusy()) {
            android.widget.Toast.makeText(activity, Localization.get(R.string.ChineseActions_busy),
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        String message = files.size() == 1
                ? Localization.get(R.string.OutputActions_03) + files.get(0).name + Localization.get(R.string.OutputActions_04)
                : Localization.get(R.string.OutputActions_05) + files.size() + Localization.get(R.string.OutputActions_06);
        new MaterialAlertDialogBuilder(activity)
                .setTitle(Localization.get(R.string.OutputActions_07))
                .setMessage(message)
                .setNegativeButton(Localization.get(R.string.OutputActions_08), null)
                .setPositiveButton(Localization.get(R.string.OutputActions_09), (dialog, which) -> {
                    Store.get(activity).deleteOutputs(files);
                    if (callback != null) {
                        callback.onDeleted();
                    }
                })
                .show();
    }

    /** Wrap a file produced by this round so the shared actions can be reused for it. */
    static Store.OutputFile wrap(File file) {
        com.frenetic.litechunk.sdk.ChineseArchive.Kind kind =
                com.frenetic.litechunk.sdk.ChineseArchive.inspect(file);
        boolean bedrock = file.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".mcworld")
                || kind != com.frenetic.litechunk.sdk.ChineseArchive.Kind.NOT_BEDROCK_ARCHIVE
                || WorldFiles.isBedrockArchive(file);
        return new Store.OutputFile(file, file.isFile() ? file.length() : 0L, bedrock, kind);
    }
}
