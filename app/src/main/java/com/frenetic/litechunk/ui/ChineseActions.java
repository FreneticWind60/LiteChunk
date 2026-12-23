package com.frenetic.litechunk.ui;

import com.frenetic.litechunk.R;

import com.frenetic.litechunk.io.WorldFiles;
import com.frenetic.litechunk.transfer.BusyState;
import com.frenetic.litechunk.transfer.Controller;
import com.frenetic.litechunk.transfer.Store;
import com.frenetic.litechunk.util.Localization;

import android.content.Context;
import android.graphics.Typeface;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import android.widget.RadioButton;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.FragmentActivity;

import com.frenetic.litechunk.sdk.ChineseArchive;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputLayout;

import java.io.File;
import java.util.Locale;

/**
 * File-page entry points for the ordinary mainland-China XOR protection. The archive algorithms live in the SDK;
 * this class only asks for a key, picks a new sibling name, keeps the UI responsive and cleans up failed attempts.
 */
public final class ChineseActions {

    private ChineseActions() {
    }

    static boolean isBusy() {
        return BusyState.cryptoBusy();
    }

    static void encrypt(FragmentActivity activity, Store.OutputFile file) {
        if (!file.canEncryptChinese() || blocked(activity)) {
            return;
        }
        ask(activity, file, true);
    }

    static void decrypt(FragmentActivity activity, Store.OutputFile file) {
        if (!file.canAttemptDecryptChinese() || blocked(activity)) {
            return;
        }
        if (file.chineseKind == ChineseArchive.Kind.SECONDARY_UNSUPPORTED) {
            new MaterialAlertDialogBuilder(activity)
                    .setTitle(Localization.get(R.string.ChineseActions_secondary_title))
                    .setMessage(Localization.get(R.string.ChineseActions_secondary_message))
                    .setPositiveButton(Localization.get(R.string.ChineseActions_ok), null)
                    .show();
            return;
        }
        ask(activity, file, false);
    }

    private static boolean blocked(FragmentActivity activity) {
        if (BusyState.any()) {
            Toast.makeText(activity, Localization.get(R.string.ChineseActions_busy), Toast.LENGTH_SHORT).show();
            return true;
        }
        if (Controller.get(activity).isRunning()) {
            Toast.makeText(activity, Localization.get(R.string.ChineseActions_wait_conversion), Toast.LENGTH_SHORT).show();
            return true;
        }
        return false;
    }

    private static void ask(FragmentActivity activity, Store.OutputFile file, boolean encrypt) {
        View content = LayoutInflater.from(activity).inflate(R.layout.dialog_chinese_crypto, null, false);
        TextView intro = content.findViewById(R.id.tvChineseIntro);
        RadioButton passive = content.findViewById(R.id.rbChinesePassive);
        RadioButton active = content.findViewById(R.id.rbChineseActive);
        TextInputLayout keyLayout = content.findViewById(R.id.tilChineseKey);
        EditText key = content.findViewById(R.id.etChineseKey);

        intro.setText(Localization.get(encrypt ? R.string.ChineseActions_encrypt_intro
                : R.string.ChineseActions_decrypt_intro));
        passive.setText(Localization.get(encrypt ? R.string.ChineseActions_passive_encrypt
                : R.string.ChineseActions_passive_decrypt));
        active.setText(Localization.get(encrypt ? R.string.ChineseActions_active_encrypt
                : R.string.ChineseActions_active_decrypt));
        key.setTypeface(Typeface.MONOSPACE);

        Runnable updateMode = () -> {
            boolean editable = active.isChecked();
            keyLayout.setEnabled(editable);
            keyLayout.setAlpha(editable ? 1F : 0.45F);
            key.setEnabled(editable);
            keyLayout.setError(null);
            if (editable) {
                key.requestFocus();
            }
        };
        active.setOnCheckedChangeListener((button, checked) -> updateMode.run());
        passive.setChecked(true);
        updateMode.run();

        AlertDialog dialog = new MaterialAlertDialogBuilder(activity)
                .setTitle(Localization.get(encrypt ? R.string.ChineseActions_encrypt_title
                        : R.string.ChineseActions_decrypt_title))
                .setView(content)
                .setNegativeButton(Localization.get(R.string.ChineseActions_cancel), null)
                .setPositiveButton(Localization.get(encrypt ? R.string.ChineseActions_encrypt_confirm
                        : R.string.ChineseActions_decrypt_confirm), null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String raw = key.getText().toString().trim();
            String keyForSdk;
            if (passive.isChecked()) {
                // Encryption uses the passive default key. Decryption tries that key and then derives one
                // from CURRENT + MANIFEST, validating the .ldb plaintext before accepting either.
                keyForSdk = null;
            } else if (raw.isEmpty()) {
                keyForSdk = null;
                Toast.makeText(activity, Localization.get(encrypt ? R.string.ChineseActions_empty_fallback
                        : R.string.ChineseActions_empty_derive), Toast.LENGTH_SHORT).show();
            } else {
                try {
                    // Validate the exact same lenient rule the SDK will apply, and keep the dialog open on a typo.
                    ChineseArchive.parseHexKey(raw);
                } catch (IllegalArgumentException badKey) {
                    keyLayout.setError(Localization.get(R.string.ChineseActions_invalid_key));
                    key.requestFocus();
                    return;
                }
                keyForSdk = raw;
            }
            dialog.dismiss();
            run(activity, file, encrypt, keyForSdk);
        }));
        dialog.show();
    }

    private static void run(FragmentActivity activity, Store.OutputFile file, boolean encrypt, String keyForSdk) {
        if (!BusyState.cryptoBegin()) {
            Toast.makeText(activity, Localization.get(R.string.ChineseActions_busy), Toast.LENGTH_SHORT).show();
            return;
        }
        Context app = activity.getApplicationContext();
        ProgressSheets.show(activity, Localization.get(encrypt ? R.string.ChineseActions_encrypting
                : R.string.ChineseActions_decrypting));
        Store.get(app).runOnIo(() -> {
            File target = null;
            String targetName = null;
            Throwable failure = null;
            try {
                String lower = file.name.toLowerCase(Locale.ROOT);
                String extension = lower.endsWith(".mcworld") ? ".mcworld" : ".zip";
                String base = WorldFiles.baseName(file.name);
                String wanted = base + (encrypt ? "_CN_Enc" : "_CN_Dec") + extension;
                target = WorldFiles.unique(file.file.getParentFile(), wanted);
                if (encrypt) {
                    ChineseArchive.encrypt(file.file, target, keyForSdk);
                } else {
                    ChineseArchive.decrypt(file.file, target, keyForSdk);
                }
                targetName = target.getName();
            } catch (Throwable problem) {
                failure = problem;
                if (target != null && target.exists()) {
                    WorldFiles.delete(target);
                }
            }
            final File created = target;
            final String doneName = targetName;
            final Throwable error = failure;
            activity.runOnUiThread(() -> {
                ProgressSheets.hide();
                BusyState.cryptoEnd();
                if (error == null) {
                    Toast.makeText(app, Localization.get(R.string.ChineseActions_done).replace("$1", doneName),
                            Toast.LENGTH_LONG).show();
                    Store.get(app).refreshOutputs();
                } else {
                    String reason = error.getMessage();
                    if (reason == null || reason.trim().isEmpty()) {
                        reason = error.getClass().getSimpleName();
                    }
                    Toast.makeText(app, Localization.get(R.string.ChineseActions_failed).replace("$1", reason),
                            Toast.LENGTH_LONG).show();
                }
            });
        });
    }

}

