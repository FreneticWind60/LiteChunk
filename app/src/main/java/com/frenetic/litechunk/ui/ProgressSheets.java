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

import com.frenetic.litechunk.util.Localization;

import android.app.Activity;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.LinearProgressIndicator;

/**
 * The shared indeterminate progress sheet shown while a background action runs.
 *
 * <p>Only one sheet exists at a time; each caller pops the previous one before showing its own, and every path that
 * finishes an action calls {@link #hide()}. Hiding tolerates an activity that is already finishing.
 */
public final class ProgressSheets {

    private static AlertDialog progress;

    private ProgressSheets() {
    }

    public static void show(Activity activity, String message) {
        hide();
        View content = LayoutInflater.from(activity).inflate(R.layout.dialog_progress, null, false);
        ((TextView) content.findViewById(R.id.progressText)).setText(message);
        ((LinearProgressIndicator) content.findViewById(R.id.progressBar)).setIndeterminate(true);
        progress = new MaterialAlertDialogBuilder(activity)
                .setView(content)
                .setCancelable(false)
                .show();
    }

    public static void show(Activity activity, int label) {
        show(activity, Localization.get(label));
    }

    public static void hide() {
        if (progress != null) {
            try {
                progress.dismiss();
            } catch (RuntimeException ignored) {
                // The activity may already be finishing.
            }
            progress = null;
        }
    }
}
