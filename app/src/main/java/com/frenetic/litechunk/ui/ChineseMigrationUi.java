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

package com.frenetic.litechunk.ui;

import com.frenetic.litechunk.R;

import com.frenetic.litechunk.io.ChineseImport;
import com.frenetic.litechunk.transfer.Job;
import com.frenetic.litechunk.transfer.Store;
import com.frenetic.litechunk.util.Localization;

import android.app.Activity;
import android.content.Context;
import android.text.SpannableStringBuilder;
import android.text.style.ForegroundColorSpan;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.fragment.app.FragmentActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.File;
import java.io.IOException;
import java.text.DateFormat;
import java.util.Date;
import java.util.List;

/**
 * The dialogs of the Chinese Edition migration: the world picker bottom sheet, the confirmation prompt, and the
 * finished chain (optional zip backup question, then the mandatory in-game backup warning with the launch shortcut).
 *
 * <p>Everything here is presentation only. The migration flow itself lives in {@link ChineseImport}; this class calls
 * into it and is notified through the callbacks the flow passes in, never the other way around.
 */
public final class ChineseMigrationUi {

    private ChineseMigrationUi() {
    }

    // ---------------------------------------------------------------------------------------------
    // Picker + confirmation
    // ---------------------------------------------------------------------------------------------

    public interface OnWorldPicked {
        void picked(ChineseImport.World world);
    }

    public static void showWorldPicker(FragmentActivity activity, File archive, List<ChineseImport.World> worlds) {
        BottomSheetDialog sheet = new BottomSheetDialog(activity);
        View content = LayoutInflater.from(activity).inflate(R.layout.sheet_chinese_import, null, false);
        RecyclerView list = content.findViewById(R.id.listChineseWorlds);
        TextView empty = content.findViewById(R.id.tvNoChineseWorlds);
        View cancel = content.findViewById(R.id.btnChineseCancel);

        final boolean[] chosen = {false};
        WorldAdapter adapter = new WorldAdapter(worlds, world -> {
            chosen[0] = true;
            sheet.dismiss();
            confirmMigration(activity, archive, world);
        });
        list.setLayoutManager(new LinearLayoutManager(activity));
        list.setAdapter(adapter);
        list.setHasFixedSize(false);
        boolean none = worlds.isEmpty();
        empty.setVisibility(none ? View.VISIBLE : View.GONE);
        list.setVisibility(none ? View.GONE : View.VISIBLE);
        if (!none) {
            float density = activity.getResources().getDisplayMetrics().density;
            int height = Math.min(worlds.size() * Math.round(80 * density),
                    Math.round(activity.getResources().getDisplayMetrics().heightPixels * 0.56f));
            list.getLayoutParams().height = height;
            list.post(() -> {
                if (list.getChildCount() > 0) {
                    int measured = Math.min(list.getChildAt(0).getHeight() * worlds.size(),
                            Math.round(activity.getResources().getDisplayMetrics().heightPixels * 0.56f));
                    list.getLayoutParams().height = measured;
                    list.requestLayout();
                }
            });
        }
        cancel.setOnClickListener(v -> sheet.dismiss());
        sheet.setOnDismissListener(ignored -> {
            if (!chosen[0]) {
                ChineseImport.releaseBusy();
            }
        });
        sheet.setContentView(content);
        sheet.show();
    }

    public static final class WorldAdapter extends RecyclerView.Adapter<WorldAdapter.Row> {
        private final List<ChineseImport.World> worlds;
        private final OnWorldPicked picked;
        private final DateFormat timeFormat = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT);

        WorldAdapter(List<ChineseImport.World> worlds, OnWorldPicked picked) {
            this.worlds = worlds;
            this.picked = picked;
        }

        @Override
        public Row onCreateViewHolder(ViewGroup parent, int viewType) {
            return new Row(LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.row_chinese_world, parent, false));
        }

        @Override
        public void onBindViewHolder(Row holder, int position) {
            ChineseImport.World world = worlds.get(position);
            holder.name.setText(world.name);
            holder.folder.setText(world.folder);
            if (world.modified > 0) {
                holder.time.setText(timeFormat.format(new Date(world.modified * 1000L)));
                holder.time.setVisibility(View.VISIBLE);
            } else {
                holder.time.setVisibility(View.GONE);
            }
            holder.itemView.setOnClickListener(v -> picked.picked(world));
        }

        @Override
        public int getItemCount() {
            return worlds.size();
        }

        public static final class Row extends RecyclerView.ViewHolder {
            final TextView name;
            final TextView folder;
            final TextView time;

            Row(View itemView) {
                super(itemView);
                name = itemView.findViewById(R.id.tvChineseWorldName);
                folder = itemView.findViewById(R.id.tvChineseWorldFolder);
                time = itemView.findViewById(R.id.tvChineseWorldTime);
            }
        }
    }

    private static void confirmMigration(FragmentActivity activity, File archive, ChineseImport.World world) {
        new MaterialAlertDialogBuilder(activity)
                .setTitle(Localization.get(R.string.ChineseImport_title) + "：" + world.name)
                .setMessage(Localization.get(R.string.ChineseImport_confirm))
                .setCancelable(false)
                .setNegativeButton(Localization.get(R.string.ChineseActions_cancel),
                        (dialog, which) -> ChineseImport.releaseBusy())
                .setPositiveButton(Localization.get(R.string.ChineseImport_action),
                        (dialog, which) -> ChineseImport.migrate(activity, archive, world))
                .show();
    }

    // ---------------------------------------------------------------------------------------------
    // Done dialogs: the optional zip backup question, then the mandatory in-game backup warning
    // ---------------------------------------------------------------------------------------------

    public static void showFinished(FragmentActivity activity, ChineseImport.Migration migration) {
        // Step 8 question: keep the replaced world as a zip, or leave only the .bak sibling in the game directory.
        new MaterialAlertDialogBuilder(activity)
                .setTitle(Localization.get(R.string.ChineseImport_done_title))
                .setMessage(buildSummary(activity, migration, null))
                .setCancelable(false)
                .setNegativeButton(Localization.get(R.string.ChineseImport_backup_no),
                        (dialog, which) -> finishWithoutBackup(activity, migration))
                .setPositiveButton(Localization.get(R.string.ChineseImport_backup_yes),
                        (dialog, which) -> finishWithBackup(activity, migration))
                .show();
    }

    private static CharSequence buildSummary(FragmentActivity activity, ChineseImport.Migration migration,
                                             String extra) {
        String text = Localization.get(R.string.ChineseImport_done_message).replace("$1", migration.displayName);
        if (extra != null) {
            text += "\n\n" + extra;
        }
        // The mandatory warning is emphasised with the theme accent colour (step 9).
        String warning = Localization.get(R.string.ChineseImport_warning);
        String full = text + "\n\n" + warning;
        SpannableStringBuilder builder = new SpannableStringBuilder(full);
        int start = full.indexOf(warning);
        if (start >= 0) {
            int accent = attributeColor(activity, com.google.android.material.R.attr.colorError);
            builder.setSpan(new ForegroundColorSpan(accent), start, start + warning.length(),
                    SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return builder;
    }

    private static int attributeColor(Activity activity, int attribute) {
        android.util.TypedValue value = new android.util.TypedValue();
        activity.getTheme().resolveAttribute(attribute, value, true);
        return value.data;
    }

    private static void finishWithBackup(FragmentActivity activity, ChineseImport.Migration migration) {
        ProgressSheets.show(activity, R.string.ChineseImport_keeping);
        Context app = activity.getApplicationContext();
        Store.get(app).runOnIo(() -> {
            File zip = null;
            Throwable failure = null;
            try {
                if (migration.worldBackup != null) {
                    zip = ChineseImport.zipWorldBackup(app, migration.worldBackup, migration.displayName);
                } else {
                    throw new IOException("no replaced world to back up");
                }
            } catch (Throwable problem) {
                failure = problem;
                android.util.Log.e(ChineseImport.TAG, "Could not save the replaced Chinese world", problem);
            }
            final File saved = zip;
            final Throwable error = failure;
            activity.runOnUiThread(() -> {
                ProgressSheets.hide();
                if (error != null) {
                    Toast.makeText(app, Localization.get(R.string.ChineseImport_backup_failed)
                            .replace("$1", Job.describe(error)), Toast.LENGTH_LONG).show();
                    showLaunchPrompt(activity, migration, null);
                    return;
                }
                Store.get(app).refreshOutputs();
                showLaunchPrompt(activity, migration, saved);
            });
        });
    }

    private static void finishWithoutBackup(FragmentActivity activity, ChineseImport.Migration migration) {
        showLaunchPrompt(activity, migration, null);
    }

    /** Step 9: the mandatory in-game backup warning, plus the option to open the Chinese game right away. */
    private static void showLaunchPrompt(FragmentActivity activity, ChineseImport.Migration migration,
                                         File backupZip) {
        String extra = backupZip != null
                ? Localization.get(R.string.ChineseImport_backup_saved).replace("$1", backupZip.getAbsolutePath())
                : (migration.worldBackup != null
                        ? Localization.get(R.string.ChineseImport_backup_skipped) : null);
        String manual = migration.worldsBackup != null
                ? Localization.get(R.string.ChineseImport_manual_bak).replace("$1", migration.worldsBackup) : null;
        if (manual != null) {
            extra = extra == null ? manual : extra + "\n\n" + manual;
        }
        final String extraText = extra;
        new MaterialAlertDialogBuilder(activity)
                .setTitle(Localization.get(R.string.ChineseImport_done_title))
                .setMessage(buildSummary(activity,
                        new ChineseImport.Migration(migration.displayName, migration.worldBackup,
                                migration.worldsBackup),
                        extraText))
                .setCancelable(false)
                .setNegativeButton(Localization.get(R.string.ChineseImport_launch_later),
                        (dialog, which) -> ChineseImport.releaseBusy())
                .setPositiveButton(Localization.get(R.string.ChineseImport_launch), (dialog, which) -> {
                    ChineseImport.releaseBusy();
                    ChineseImport.launchChineseGame(activity);
                })
                .show();
    }
}
