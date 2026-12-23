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

import com.frenetic.litechunk.util.Space;

import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import rikka.shizuku.Shizuku;

/**
 * Runs one shell command as the Shizuku user (uid 2000).
 * <p>
 * The launchers keep their game directory under {@code Android/data/<package>/files/.minecraft}, which neither
 * {@code MANAGE_EXTERNAL_STORAGE} nor SAF can reach: the first is scoped out of {@code Android/data} by the platform,
 * the second hides {@code Android/data} from the picker. The shell user is exempt from both rules, so going through
 * Shizuku is the only way to write there without asking the user to move files by hand.
 * <p>
 * Optional every step of the way: no Shizuku installed, no Shizuku running, or a refused permission all fall back to
 * "export a zip and import it in the launcher".
 */
public final class ShizukuShell {

    private static final String PACKAGE = "moe.shizuku.privileged.api";
    private static final int REQUEST = 0x5A17;

    /** Called on the UI thread once the answer is known. */
    public interface Then {
        void run(boolean granted);
    }

    private static Then pending;

    private static final Shizuku.OnRequestPermissionResultListener LISTENER = ShizukuShell::onPermissionResult;

    private static void onPermissionResult(int requestCode, int grantResult) {
        if (requestCode != REQUEST) {
            return;
        }
        Shizuku.removeRequestPermissionResultListener(LISTENER);
        Then callback = pending;
        pending = null;
        if (callback != null) {
            callback.run(grantResult == PackageManager.PERMISSION_GRANTED);
        }
    }

    private ShizukuShell() {
    }

    /** The manager app is installed, whether or not it is running. */
    static boolean installed(Context context) {
        try {
            context.getPackageManager().getPackageInfo(PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException missing) {
            return false;
        }
    }

    /** The service is up. */
    static boolean running() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable unavailable) {
            return false;
        }
    }

    /** The service is up *and* this app may use it. */
    static boolean ready() {
        try {
            return Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    /** Ask for the permission if needed; {then} is always called exactly once. */
    static void request(Activity activity, Then then) {
        if (ready()) {
            then.run(true);
            return;
        }
        if (!running()) {
            then.run(false);
            return;
        }
        pending = then;
        Shizuku.addRequestPermissionResultListener(LISTENER);
        try {
            Shizuku.requestPermission(REQUEST);
        } catch (Throwable refused) {
            Shizuku.removeRequestPermissionResultListener(LISTENER);
            pending = null;
            then.run(false);
        }
    }

    /**
     * Run {@code sh -c command} and return its stdout.
     *
     * @throws IOException with stderr (or the launch failure) in the message
     */
    static String exec(String command) throws IOException {
        Process process;
        try {
            process = launch(command);
        } catch (Throwable failure) {
            throw new IOException(failure.getMessage() == null ? failure.toString() : failure.getMessage(), failure);
        }
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        Thread drain = new Thread(() -> copyQuietly(process.getErrorStream(), stderr));
        drain.start();
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        copyQuietly(process.getInputStream(), stdout);
        int code;
        try {
            code = process.waitFor();
            drain.join(2000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            process.destroy();
            throw new IOException("interrupted", interrupted);
        }
        String error = stderr.toString(StandardCharsets.UTF_8);
        if (code != 0) {
            throw new IOException(error.isEmpty() ? "exit " + code : error.trim());
        }
        return stdout.toString(StandardCharsets.UTF_8);
    }

    /** Single-quote a path for the shell, so a world name with a space survives. */
    static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    /**
     * {@code Shizuku.newProcess} is the only way to start a process as the shell user but is private
     * in the published API artifact; reflection is the documented way in. If a future Shizuku release
     * moves it, the failure surfaces as an ordinary IOException and the caller falls back to zip export.
     */
    private static Process launch(String command) throws ReflectiveOperationException {
        java.lang.reflect.Method method = Shizuku.class.getDeclaredMethod(
                "newProcess", String[].class, String[].class, String.class);
        method.setAccessible(true);
        return (Process) method.invoke(null, new String[]{"sh", "-c", command}, null, null);
    }

    private static void copyQuietly(InputStream in, ByteArrayOutputStream out) {
        byte[] buffer = new byte[8192];
        try {
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        } catch (IOException ignored) {
            // The exit code and whatever bytes arrived are the diagnostics; a partial read is not worth a throw.
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
                // Nothing left to close.
            }
        }
    }
}
