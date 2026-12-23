package com.frenetic.litechunk.ui;

import com.frenetic.litechunk.R;

import com.frenetic.litechunk.io.Archives;
import com.frenetic.litechunk.io.LevelDatZip;
import com.frenetic.litechunk.io.Paths;
import com.frenetic.litechunk.io.WorldFiles;
import com.frenetic.litechunk.transfer.Controller;
import com.frenetic.litechunk.transfer.Job;
import com.frenetic.litechunk.transfer.Store;
import com.frenetic.litechunk.util.Formats;
import com.frenetic.litechunk.util.LevelText;
import com.frenetic.litechunk.util.Limits;
import com.frenetic.litechunk.util.Localization;
import com.frenetic.litechunk.util.Space;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.text.InputType;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.PopupMenu;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.frenetic.litechunk.api.LevelField;
import com.frenetic.litechunk.api.LevelInfo;
import com.frenetic.litechunk.api.LevelNote;
import com.frenetic.litechunk.databinding.ActivityLevelBinding;
import com.frenetic.litechunk.databinding.DialogHeaderBinding;
import com.frenetic.litechunk.databinding.DialogLevelTextBinding;
import com.frenetic.litechunk.databinding.RowLevelFieldBinding;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Read and edit the parts of {@code level.dat} that can be changed safely — cheaper than a full
 * conversion for name/mode/seed-only changes. Works on a {@code level.dat} copied out of the
 * archive into cache; saving writes it back through a temporary file, so a failure leaves the
 * original untouched.
 */
public class LevelActivity extends AppCompatActivity {

    static final String EXTRA_PATH = "path";

    private static final int MENU_SAVE = 1;
    private static final int MENU_SAVE_AS = 2;
    private static final int MENU_DEFAULTS = 3;

    private ActivityLevelBinding binding;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "litechunk-level");
        thread.setPriority(Thread.NORM_PRIORITY);
        return thread;
    });

    /** The archive the world came from. */
    private File archive;
    /** Cache directory that holds the extracted {@code level.dat}. */
    private File workDirectory;
    /** Name of the level.dat entry inside the archive, needed to put it back. */
    private String entryName;

    private LevelInfo info;
    /** Edits made since the screen opened, in the engine's own value format. */
    private final Map<String, String> pending = new LinkedHashMap<>();

    /**
     * The three fields that declare a format version: the only edits that can leave a file the
     * engine writes correctly but the game refuses to open, so {@link #requestSave()} warns first.
     */
    private static final String[] VERSION_FIELDS = {"DataVersion", "StorageVersion", "NetworkVersion"};

    /** True while a read or write is in flight; the header buttons are disabled so a save cannot be doubled. */
    private boolean busy;
    /** True when the save in flight is meant to land in a new file rather than over the original. */
    private boolean saveAsCopy;
    /** What kind of archive {@link #archive} is; anything but ZIP has to be saved out as a zip. */
    private WorldFiles.Container container = WorldFiles.Container.ZIP;

    /** Set when leaving on purpose, so the unsaved-changes guard does not fire on the way out. */
    private boolean leaving;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        binding = ActivityLevelBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

        ViewCompat.setOnApplyWindowInsetsListener(binding.getRoot(), (view, windowInsets) -> {
            Insets bars = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsetsCompat.CONSUMED;
        });

        String path = getIntent().getStringExtra(EXTRA_PATH);
        if (path == null) {
            finish();
            return;
        }
        archive = new File(path);
        // Zip is rewritten in place; everything else can only be read (Arcana ships extractors, not compressors), so
        // a save for those formats lands next to the original as a zip.
        container = WorldFiles.sniff(archive);

        binding.btnBack.setOnClickListener(view -> attemptExit());
        binding.btnSave.setOnClickListener(view -> requestSave());
        binding.btnMenu.setOnClickListener(this::showMenu);
        binding.tvName.setText(archive.getName());
        binding.tvPath.setText(archive.getAbsolutePath());

        // Back has to ask the same question as the toolbar's arrow. Registering here rather than overriding
        // onBackPressed() keeps predictive back on Android 13+ working.
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                attemptExit();
            }
        });

        if (container == WorldFiles.Container.ZIP) {
            load();
        } else {
            openWhole();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        io.shutdown();
    }

    // ---------------------------------------------------------------------------------------------
    // Loading
    // ---------------------------------------------------------------------------------------------

    private void load() {
        setBusy(true);
        io.execute(() -> {
            try {
                workDirectory = new File(getCacheDir(), "detail/" + key(archive));
                WorldFiles.delete(workDirectory);
                entryName = LevelDatZip.extractLevelDat(archive, new File(workDirectory, "level.dat"));
                Controller.get(this).inspectLevel(workDirectory, receiver);
            } catch (Throwable failure) {
                post(() -> showFailure(failure));
            }
        });
    }

    /**
     * Open a non-zip archive, asking first when it could expand into something enormous: unlike zip
     * (read one entry at a time), 7z/rar/tar are unpacked whole, and a 300 MB archive can hold
     * several gigabytes.
     */
    private void openWhole() {
        setBusy(true);
        io.execute(() -> {
            try {
                long compressed = archive.length();
                long estimate = Archives.estimatedSize(archive, container);
                Limits limits = Limits.load(this);
                if (compressed > limits.extractIn && (estimate < 0L || estimate > limits.extractOut)) {
                    post(() -> askBomb(estimate));
                    return;
                }
                extractWhole();
            } catch (Throwable failure) {
                post(() -> showFailure(failure));
            }
        });
    }

    private void extractWhole() throws Exception {
        workDirectory = new File(getCacheDir(), "detail/" + key(archive));
        WorldFiles.delete(workDirectory);
        File levelDat = new File(workDirectory, "level.dat");
        // Unpacked whole through Arcana: no cheap single-entry read for these formats.
        if (!workDirectory.isDirectory() && !workDirectory.mkdirs()) {
            throw new java.io.IOException("cannot create " + workDirectory);
        }
        Archives.extract(archive, workDirectory, container);
        if (!levelDat.isFile()) {
            throw new java.io.IOException(Localization.get(R.string.LevelActivity_43));
        }
        Controller.get(this).inspectLevel(workDirectory, receiver);
    }

    private void askBomb(long estimate) {
        if (binding == null) {
            return;
        }
        setBusy(false);
        String unpacked = estimate < 0L ? "?" : WorldFiles.humanSize(estimate);
        new MaterialAlertDialogBuilder(this)
                .setTitle(Localization.get(R.string.LevelActivity_47))
                .setMessage(Localization.get(R.string.LevelActivity_48)
                        .replace("$1", WorldFiles.humanSize(archive.length()))
                        .replace("$2", unpacked)
                        .replace("$3", Space.free(this) > 0L ? WorldFiles.humanSize(Space.free(this)) : "?"))
                .setNegativeButton(Localization.get(R.string.action_cancel), (dialog, which) -> leave())
                .setPositiveButton(Localization.get(R.string.LevelActivity_49), (dialog, which) -> {
                    io.execute(() -> {
                        try {
                            extractWhole();
                        } catch (Throwable failure) {
                            post(() -> showFailure(failure));
                        }
                    });
                })
                .show();
    }

    private final ResultReceiver receiver = new ResultReceiver(main) {
        @Override
        protected void onReceiveResult(int code, Bundle data) {
            if (binding == null) {
                return;
            }
            if (code == Job.CODE_LEVEL_INFO) {
                info = Job.unpackLevel(data);
                setBusy(false);
                render();
            } else if (code == Job.CODE_LEVEL_SAVED) {
                writeBack();
            } else if (code == Job.CODE_FATAL) {
                setBusy(false);
                showFailure(new IllegalStateException(
                        data == null ? Localization.get(R.string.LevelActivity_01) : data.getString(Job.KEY_ERROR, Localization.get(R.string.LevelActivity_02))));
            }
        }
    };

    private void render() {
        if (info == null) {
            showFailure(new IllegalStateException(Localization.get(R.string.LevelActivity_03)));
            return;
        }

        StringBuilder summary = new StringBuilder();
        summary.append(formatLabel());
        if (info.version != null) {
            summary.append(" ").append(info.version);
        }
        summary.append(" · ").append(WorldFiles.humanSize(archive.length()));
        if (!pending.isEmpty()) {
            summary.append(Localization.get(R.string.LevelActivity_04)).append(pending.size()).append(Localization.get(R.string.LevelActivity_05));
        }
        binding.tvSummary.setText(summary.toString());

        renderNotes();
        renderFields();
        updateActions();
    }

    /** The save button reflects "there is something to write"; the menu stays reachable either way. */
    private void updateActions() {
        binding.btnSave.setEnabled(!busy && !pending.isEmpty());
        binding.btnMenu.setEnabled(!busy);
    }

    private void renderNotes() {
        binding.noteContainer.removeAllViews();
        if (info.notes.isEmpty()) {
            binding.cardNotes.setVisibility(View.GONE);
            return;
        }
        binding.cardNotes.setVisibility(View.VISIBLE);
        for (LevelNote note : info.notes) {
            TextView row = new TextView(this);
            row.setText(note.textZh + "\n" + note.textEn);
            row.setTextSize(13);
            row.setLineSpacing(4f, 1f);
            row.setTextColor(severityColor(note.severity));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            params.bottomMargin = dp(10);
            row.setLayoutParams(params);
            binding.noteContainer.addView(row);
        }
    }

    private void renderFields() {
        binding.fieldContainer.removeAllViews();
        LayoutInflater inflater = getLayoutInflater();
        boolean first = true;
        for (LevelField field : info.fields) {
            RowLevelFieldBinding row = RowLevelFieldBinding.inflate(inflater, binding.fieldContainer, false);
            row.tvLabel.setText(LevelText.label(field));
            row.tvKey.setText(field.labelEn);

            String value = display(field);
            row.tvValue.setText(value);
            if (field.isEditable()) {
                row.tvValue.setTextColor(getColor(R.color.accent));
                row.ivChevron.setVisibility(View.VISIBLE);
                row.getRoot().setOnClickListener(view -> edit(field));
            } else {
                row.tvValue.setTextColor(getColor(R.color.text_dim));
                row.ivChevron.setVisibility(View.GONE);
                row.getRoot().setOnClickListener(null);
                row.getRoot().setClickable(false);
            }
            // Hints get their own line; appending them to the key truncated them to uselessness.
            String hint = hint(field);
            if (hint != null) {
                row.tvHint.setText(hint);
                row.tvHint.setVisibility(View.VISIBLE);
            } else {
                row.tvHint.setVisibility(View.GONE);
            }

            if (!first) {
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                params.topMargin = dp(4);
                row.getRoot().setLayoutParams(params);
            }
            first = false;
            binding.fieldContainer.addView(row.getRoot());
        }
    }

    /** @return the edition in the current language, falling back to what the engine sent. */
    private String formatLabel() {
        if ("BEDROCK".equals(info.formatId)) {
            return Localization.get(R.string.level_format_bedrock);
        }
        if ("JAVA".equals(info.formatId)) {
            return Localization.get(R.string.level_format_java);
        }
        return info.formatLabel;
    }

    private String display(LevelField field) {
        String current = pending.containsKey(field.id) ? pending.get(field.id) : field.value;
        if (field.kind == LevelField.KIND_BOOL) {
            return "true".equalsIgnoreCase(current) ? Localization.get(R.string.LevelActivity_06) : Localization.get(R.string.LevelActivity_07);
        }
        if (field.kind == LevelField.KIND_ENUM) {
            int index = field.optionIndex(current);
            return index < 0 ? current : LevelText.option(field, index);
        }
        return current == null || current.isEmpty() ? Localization.get(R.string.LevelActivity_08) : current;
    }

    private String hint(LevelField field) {
        return LevelText.hint(field);
    }

    private int severityColor(int severity) {
        if (severity == LevelNote.SEVERITY_ERROR) {
            return getColor(R.color.danger);
        }
        if (severity == LevelNote.SEVERITY_WARN) {
            return getColor(R.color.accent_dim);
        }
        return getColor(R.color.text_dim);
    }

    // ---------------------------------------------------------------------------------------------
    // Editing
    // ---------------------------------------------------------------------------------------------

    private void edit(LevelField field) {
        String current = pending.containsKey(field.id) ? pending.get(field.id) : field.value;
        if (field.kind == LevelField.KIND_ENUM) {
            editChoice(field, current);
        } else if (field.kind == LevelField.KIND_BOOL) {
            editFlag(field, current);
        } else {
            editText(field, current);
        }
    }

    private void editChoice(LevelField field, String current) {
        String[] labels = new String[field.optionIds.length];
        for (int i = 0; i < labels.length; i++) {
            labels[i] = LevelText.option(field, i);
        }
        int checked = field.optionIndex(current);
        titled(LevelText.label(field), field.labelEn)
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    pending.put(field.id, field.optionIds[which]);
                    dialog.dismiss();
                    render();
                })
                .setNegativeButton(Localization.get(R.string.LevelActivity_09), null)
                .show();
    }

    private void editFlag(LevelField field, String current) {
        boolean on = "true".equalsIgnoreCase(current);
        titled(LevelText.label(field), field.labelEn)
                .setSingleChoiceItems(new String[]{Localization.get(R.string.LevelActivity_10), Localization.get(R.string.LevelActivity_11)}, on ? 0 : 1, (dialog, which) -> {
                    pending.put(field.id, which == 0 ? "true" : "false");
                    dialog.dismiss();
                    render();
                })
                .setNegativeButton(Localization.get(R.string.LevelActivity_12), null)
                .show();
    }

    /** Text / number editor; the value is pre-selected because replacing it is the common case. */
    private void editText(LevelField field, String current) {
        DialogLevelTextBinding editor = DialogLevelTextBinding.inflate(getLayoutInflater());
        editor.tvTitle.setText(LevelText.label(field));
        editor.tvSubtitle.setText(field.labelEn);

        boolean numeric = field.kind == LevelField.KIND_INT || field.kind == LevelField.KIND_LONG;
        editor.inputLayout.setHint(getString(numeric
                ? R.string.level_field_number_hint : R.string.level_field_text_hint));
        TextInputEditText input = editor.etValue;
        if (numeric) {
            input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
        }
        input.setText(current == null ? "" : current);
        if (input.length() > 0) {
            input.setSelection(0, input.length());
        }

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setView(editor.getRoot())
                .setNegativeButton(Localization.get(R.string.LevelActivity_13), null)
                .setPositiveButton(Localization.get(R.string.LevelActivity_14), null)
                .create();
        dialog.show();
        // Wired after show() so the button can reject an empty value without closing the dialog.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String value = input.getText() == null ? "" : input.getText().toString().trim();
            if (value.isEmpty()) {
                editor.inputLayout.setError(getString(R.string.level_field_empty_error));
                return;
            }
            if (value.equals(field.value)) {
                pending.remove(field.id);
            } else {
                pending.put(field.id, value);
            }
            dialog.dismiss();
            render();
        });
        input.requestFocus();
    }

    // ---------------------------------------------------------------------------------------------
    // Saving
    // ---------------------------------------------------------------------------------------------

    /** Ask before overwriting; copies are an explicit "save as", never automatic. */
    private void requestSave() {
        if (busy || pending.isEmpty()) {
            return;
        }
        String versions = changedVersions();
        if (versions != null) {
            // Version fields: the engine verifies the bytes, but the game may still refuse to open
            // the save. This warning is the only one describing an irreversible consequence.
            new MaterialAlertDialogBuilder(this)
                    .setTitle(Localization.get(R.string.LevelActivity_50))
                    .setMessage(Localization.get(R.string.LevelActivity_51).replace("$1", versions))
                    .setNegativeButton(Localization.get(R.string.LevelActivity_13), null)
                    .setPositiveButton(Localization.get(R.string.LevelActivity_52), (dialog, which) -> requestSaveConfirmed())
                    .show();
            return;
        }
        requestSaveConfirmed();
    }

    /** @return the ids of the changed version fields, or {@code null} when none of them is being saved. */
    private String changedVersions() {
        List<String> changed = new ArrayList<>(3);
        for (String id : VERSION_FIELDS) {
            if (pending.containsKey(id)) {
                changed.add(id);
            }
        }
        return changed.isEmpty() ? null : String.join(", ", changed);
    }

    private void requestSaveConfirmed() {
        if (container != WorldFiles.Container.ZIP) {
            // Overwriting is not on the table for these formats, so the dialog asks about the only thing it can do.
            titled(Localization.get(R.string.LevelActivity_15), "SaveAsZip")
                    .setMessage(Localization.get(R.string.LevelActivity_44) + archive.getName() + Localization.get(R.string.LevelActivity_45))
                    .setNegativeButton(Localization.get(R.string.LevelActivity_29), null)
                    .setPositiveButton(Localization.get(R.string.LevelActivity_46), (dialog, which) -> startSave(true))
                    .show();
            return;
        }
        titled(Localization.get(R.string.LevelActivity_15), "Overwrite")
                .setMessage(Localization.get(R.string.LevelActivity_16) + pending.size() + Localization.get(R.string.LevelActivity_17) + archive.getName() + "」，"
                        + Localization.get(R.string.LevelActivity_18)
                        + Localization.get(R.string.LevelActivity_19))
                .setNeutralButton(Localization.get(R.string.LevelActivity_20), null)
                .setNegativeButton(Localization.get(R.string.LevelActivity_21), (dialog, which) -> startSave(true))
                .setPositiveButton(Localization.get(R.string.LevelActivity_22), (dialog, which) -> startSave(false))
                .show();
    }

    private void startSave(boolean asCopy) {
        if (busy || pending.isEmpty()) {
            return;
        }
        // Both paths write a whole second archive copy before replacing anything, so the room
        // needed is the archive's own size.
        long needed = archive.length();
        long free = Space.free(this);
        if (free > 0L && free < needed) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle(Localization.get(R.string.LevelActivity_23))
                    .setMessage((asCopy ? Localization.get(R.string.LevelActivity_24) : Localization.get(R.string.LevelActivity_25))
                            + Localization.get(R.string.LevelActivity_26) + WorldFiles.humanSize(needed) + Localization.get(R.string.LevelActivity_27)
                            + WorldFiles.humanSize(free) + Localization.get(R.string.LevelActivity_28))
                    .setNegativeButton(Localization.get(R.string.LevelActivity_29), null)
                    .setPositiveButton(Localization.get(R.string.LevelActivity_30), (dialog, which) -> performSave(asCopy))
                    .show();
            return;
        }
        performSave(asCopy);
    }

    private void performSave(boolean asCopy) {
        saveAsCopy = asCopy;
        setBusy(true);
        Controller.get(this).applyLevel(workDirectory, new LinkedHashMap<>(pending), receiver);
    }

    /**
     * Write the edited {@code level.dat} into an archive once the engine has verified it.
     * "Save as" produces the copy and the rewrite in one pass ({@link LevelDatZip#rewrite}).
     */
    private void writeBack() {
        File levelDat = new File(workDirectory, "level.dat");
        boolean asCopy = saveAsCopy;
        io.execute(() -> {
            try {
                File target;
                if (container == WorldFiles.Container.ZIP) {
                    target = asCopy ? copyTarget() : archive;
                    LevelDatZip.rewrite(archive, target, entryName, levelDat);
                } else {
                    // Zip is the one archive this app can write; the original is left untouched.
                    target = WorldFiles.unique(archive.getParentFile(),
                            WorldFiles.stripArchiveExtension(archive.getName()) + ".zip");
                    WorldFiles.zip(workDirectory, target);
                }
                WorldFiles.delete(workDirectory);
                post(() -> {
                    setBusy(false);
                    pending.clear();
                    Store.get(this).refreshOutputs();
                    String message;
                    if (container == WorldFiles.Container.ZIP && !asCopy) {
                        message = Localization.get(R.string.LevelActivity_32) + archive.getName() + Localization.get(R.string.LevelActivity_33);
                    } else {
                        message = Localization.get(R.string.LevelActivity_31) + target.getName();
                    }
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show();
                    leave();
                });
            } catch (Throwable failure) {
                post(() -> {
                    setBusy(false);
                    showFailure(failure);
                });
            }
        });
    }

    /**
     * Name for a "save as" copy: the original name plus a fresh timestamp, in the same folder so the file list
     * picks it up immediately.
     */
    private File copyTarget() {
        String base = WorldFiles.stripArchiveExtension(archive.getName());
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
        String extension = archive.getName().toLowerCase(Locale.ROOT).endsWith(".mcworld")
                ? ".mcworld" : ".zip";
        return WorldFiles.unique(archive.getParentFile(), base + "-" + stamp + extension);
    }

    // ---------------------------------------------------------------------------------------------
    // Leaving
    // ---------------------------------------------------------------------------------------------

    private void showMenu(View anchor) {
        if (busy) {
            return;
        }
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(0, MENU_SAVE, 0, R.string.level_menu_save);
        menu.getMenu().add(0, MENU_SAVE_AS, 1, R.string.level_menu_save_as);
        menu.getMenu().add(0, MENU_DEFAULTS, 2, R.string.level_menu_defaults);
        boolean dirty = !pending.isEmpty();
        for (int id : new int[]{MENU_SAVE, MENU_SAVE_AS, MENU_DEFAULTS}) {
            menu.getMenu().findItem(id).setEnabled(dirty);
        }
        menu.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == MENU_SAVE) {
                requestSave();
                return true;
            }
            if (id == MENU_SAVE_AS) {
                startSave(true);
                return true;
            }
            if (id == MENU_DEFAULTS) {
                restoreDefaults();
                return true;
            }
            return false;
        });
        menu.show();
    }

    /** Drop every edit and show the values the file had when it was opened. Nothing is written. */
    private void restoreDefaults() {
        if (pending.isEmpty()) {
            return;
        }
        pending.clear();
        render();
        Toast.makeText(this, Localization.get(R.string.LevelActivity_34), Toast.LENGTH_SHORT).show();
    }

    /** Single exit point for the toolbar arrow and system back; asks before discarding edits. */
    private void attemptExit() {
        if (leaving) {
            finish();
            return;
        }
        if (busy) {
            return;
        }
        if (pending.isEmpty()) {
            leave();
            return;
        }
        titled(Localization.get(R.string.LevelActivity_35), "Unsaved changes")
                .setMessage(Localization.get(R.string.LevelActivity_36) + pending.size() + Localization.get(R.string.LevelActivity_37))
                .setNegativeButton(Localization.get(R.string.LevelActivity_38), (dialog, which) -> leave())
                .setNeutralButton(Localization.get(R.string.LevelActivity_39), (dialog, which) -> startSave(true))
                .setPositiveButton(Localization.get(R.string.LevelActivity_40), (dialog, which) -> startSave(false))
                .show();
    }

    private void leave() {
        leaving = true;
        finish();
    }

    // ---------------------------------------------------------------------------------------------
    // Plumbing
    // ---------------------------------------------------------------------------------------------

    private void setBusy(boolean value) {
        busy = value;
        binding.progress.setVisibility(value ? View.VISIBLE : View.GONE);
        updateActions();
        // Leaving mid-write would strand the work directory and lose the result silently.
        binding.btnBack.setEnabled(!value);
    }

    /** Title block shared by every dialog: Chinese title, the NBT key in small English beneath. */
    private DialogHeaderBinding header(String titleZh, String titleEn) {
        DialogHeaderBinding header = DialogHeaderBinding.inflate(getLayoutInflater());
        header.tvTitle.setText(titleZh);
        if (titleEn == null || titleEn.isEmpty()) {
            header.tvSubtitle.setVisibility(View.GONE);
        } else {
            header.tvSubtitle.setText(titleEn);
        }
        return header;
    }

    private MaterialAlertDialogBuilder titled(String titleZh, String titleEn) {
        return new MaterialAlertDialogBuilder(this).setCustomTitle(header(titleZh, titleEn).getRoot());
    }

    private void showFailure(Throwable failure) {
        setBusy(false);
        // The only way out of a failure is the button below; an unsaved-changes prompt would trap
        // the user in an unanswerable loop.
        leaving = true;
        titled(Localization.get(R.string.LevelActivity_41), "Failed")
                .setMessage(Job.describe(failure))
                .setPositiveButton(Localization.get(R.string.LevelActivity_42), (dialog, which) -> finish())
                .setCancelable(false)
                .show();
    }

    /** Distinct cache directory per archive, so two details screens cannot read each other's copy. */
    private static String key(File archive) {
        String path = archive.getAbsolutePath();
        return Integer.toHexString(path.hashCode()) + "-" + archive.length();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /** {@link #render()} is called from the receiver, which already runs on the main thread. */
    private void post(Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else {
            main.post(action);
        }
    }
}
