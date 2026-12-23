package com.frenetic.litechunk.ui;

import com.frenetic.litechunk.R;

import com.frenetic.litechunk.io.Archives;
import com.frenetic.litechunk.LiteChunkApp;
import com.frenetic.litechunk.io.ChineseImport;
import com.frenetic.litechunk.io.Importers;
import com.frenetic.litechunk.io.Inbox;
import com.frenetic.litechunk.io.JavaImport;
import com.frenetic.litechunk.io.WorldFiles;
import com.frenetic.litechunk.transfer.Controller;
import com.frenetic.litechunk.transfer.Job;
import com.frenetic.litechunk.transfer.QueueItem;
import com.frenetic.litechunk.transfer.Store;
import com.frenetic.litechunk.util.Localization;

import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Parcelable;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.fragment.app.Fragment;
import androidx.viewpager2.adapter.FragmentStateAdapter;
import androidx.viewpager2.widget.ViewPager2;

import com.google.android.material.tabs.TabLayoutMediator;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.frenetic.litechunk.databinding.ActivityMainBinding;
import com.frenetic.litechunk.BuildConfig;

public class MainActivity extends AppCompatActivity {

    private ActivityMainBinding binding;
    private final ExecutorService io = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "litechunk-io");
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });

    private ActivityResultLauncher<String> createDocument;
    private ActivityResultLauncher<android.net.Uri> pickLauncherTree;
    private File pendingExport;
    private File pendingLauncherArchive;
    private int currentNightMode;

    /**
     * Keeps the display awake for exactly as long as a conversion runs: a conversion takes minutes
     * and letting the phone sleep stalls the worker, which reads as "the app froze". The flag is on
     * the window, so it only applies while this activity is visible; the wake lock in
     * {@link ConversionService} covers the background case.
     */
    private final Controller.Listener conversionListener = this::applyKeepScreenOn;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        binding = ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

        // Inset the whole column, not the scrolling content: that is what previously let cards slide underneath
        // the status bar and clip against the navigation bar.
        ViewCompat.setOnApplyWindowInsetsListener(binding.getRoot(), (view, windowInsets) -> {
            Insets bars = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsetsCompat.CONSUMED;
        });

        binding.tvVersion.setText(BuildConfig.VERSION_NAME);

        createDocument = registerForActivityResult(
                new ActivityResultContracts.CreateDocument("application/octet-stream"), this::copyToPickedLocation);
        pickLauncherTree = registerForActivityResult(
                new ActivityResultContracts.OpenDocumentTree(), this::onLauncherTreePicked);

        binding.pager.setAdapter(new PagerAdapter(this));
        binding.pager.setOffscreenPageLimit(1);
        new TabLayoutMediator(binding.tabs, binding.pager, (tab, position) -> tab.setText(
                position == 0 ? R.string.tab_convert : R.string.tab_files)).attach();

        currentNightMode = LiteChunkApp.readNightMode(this);
        binding.btnTheme.setOnClickListener(view -> cycleTheme());
        binding.btnAbout.setOnClickListener(view ->
                startActivity(new Intent(MainActivity.this, AboutActivity.class)));

        binding.pager.registerOnPageChangeCallback(new ViewPager2.OnPageChangeCallback() {
            @Override
            public void onPageSelected(int position) {
                if (position == 1) {
                    Store.get(MainActivity.this).refreshOutputs();
                }
            }
        });

        handleIntent(getIntent());
    }

    @Override
    protected void onResume() {
        super.onResume();
        // The state can change while this activity is stopped (a batch finishing in the background), and the window
        // flag is not restored automatically when the activity comes back.
        Controller.get(this).addListener(conversionListener);
        applyKeepScreenOn();
    }

    @Override
    protected void onPause() {
        Controller.get(this).removeListener(conversionListener);
        super.onPause();
    }

    private void applyKeepScreenOn() {
        boolean running = Controller.get(this).isRunning();
        if (running) {
            getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        io.shutdown();
    }

    void showFilesPage() {
        binding.pager.setCurrentItem(1, true);
    }

    void showConvertPage() {
        binding.pager.setCurrentItem(0, true);
    }

    // ---------------------------------------------------------------------------------------------
    // Incoming archives (share / open with)
    // ---------------------------------------------------------------------------------------------

    /**
     * Take a world handed over by another app and put it in the conversion list.
     * <p>
     * Two shapes arrive here. "Share" is {@code SEND} / {@code SEND_MULTIPLE}, which is what a file manager or a
     * cloud app offers. "Open with" is {@code VIEW}, which is what WeChat, QQ and browsers use when an
     * {@code .mcworld} is tapped. Neither grants a permission that outlives the activity, and the queue only stores
     * a reference to be read at conversion time, so the file is copied into {@code inbox/} before anything else —
     * see {@link Inbox} for why an archive that is not recognised there is rejected rather than listed.
     */
    private void handleIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        List<Uri> uris = incomingUris(intent);
        if (uris.isEmpty()) {
            return;
        }
        // Consume the action so a configuration change (or the activity being recreated) cannot import twice.
        intent.setAction(null);
        if (io.isShutdown()) {
            return;
        }
        android.util.Log.i("MainActivity", "importing " + uris.size() + " uri(s)");
        Toast.makeText(this, Localization.get(R.string.MainActivity_01), Toast.LENGTH_SHORT).show();
        io.execute(() -> {
            List<File> accepted = new ArrayList<>();
            List<String> rejected = new ArrayList<>();
            for (Uri uri : uris) {
                String name = WorldFiles.displayName(this, uri);
                String reason = Inbox.rejectionReason(name);
                if (reason != null) {
                    rejected.add(name + "：" + reason);
                    continue;
                }
                try {
                    accepted.add(Inbox.accept(this, uri));
                } catch (Throwable failure) {
                    rejected.add(name + "：" + Job.describe(failure));
                }
            }
            runOnUiThread(() -> onIncoming(accepted, rejected));
        });
    }

    private void onIncoming(List<File> files, List<String> rejected) {
        if (isFinishing() || isDestroyed()) {
            android.util.Log.w("MainActivity", "import finished after the activity went away");
            return;
        }
        android.util.Log.i("MainActivity", "import finished: " + files.size() + " accepted, "
                + rejected.size() + " rejected " + rejected);
        Store store = Store.get(this);
        int added = 0;
        for (File file : files) {
            QueueItem item = QueueItem.fromLocal(file);
            if (store.add(item)) {
                added++;
                // Detection needs real files, so it runs on its own thread and reports the version back into the row.
                Controller.get(this).detect(this, item);
            }
        }
        if (added > 0) {
            // The list is the whole point of accepting a share, so show it instead of leaving the user on a page
            // where nothing appears to have happened.
            showConvertPage();
            Toast.makeText(this, added == 1 ? Localization.get(R.string.MainActivity_02) : Localization.get(R.string.MainActivity_03) + added + Localization.get(R.string.MainActivity_04),
                    Toast.LENGTH_SHORT).show();
        }
        if (!rejected.isEmpty()) {
            String detail = rejected.size() == 1
                    ? rejected.get(0)
                    : rejected.get(0) + Localization.get(R.string.MainActivity_05) + rejected.size() + Localization.get(R.string.MainActivity_06);
            Toast.makeText(this, Localization.get(R.string.MainActivity_07) + detail, Toast.LENGTH_LONG).show();
        }
    }

    /**
     * Every URI an incoming intent carries, in the order the sender listed them.
     * <p>
     * Senders are inconsistent: {@code SEND} puts one URI in {@code EXTRA_STREAM}, {@code SEND_MULTIPLE} an
     * {@code ArrayList}, {@code VIEW} in the data field, and some only fill in the {@code ClipData}.
     */
    @SuppressWarnings("deprecation")
    private static List<Uri> incomingUris(Intent intent) {
        List<Uri> uris = new ArrayList<>();
        String action = intent.getAction();
        if (Intent.ACTION_VIEW.equals(action)) {
            if (intent.getData() != null) {
                uris.add(intent.getData());
            }
        } else if (Intent.ACTION_SEND.equals(action) || Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            Parcelable single = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (single instanceof Uri) {
                uris.add((Uri) single);
            }
            ArrayList<Parcelable> many = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (many != null) {
                for (Parcelable parcelable : many) {
                    if (parcelable instanceof Uri && !uris.contains(parcelable)) {
                        uris.add((Uri) parcelable);
                    }
                }
            }
        } else {
            return uris;
        }
        if (uris.isEmpty()) {
            ClipData clip = intent.getClipData();
            if (clip != null) {
                for (int index = 0; index < clip.getItemCount(); index++) {
                    Uri uri = clip.getItemAt(index).getUri();
                    if (uri != null && !uris.contains(uri)) {
                        uris.add(uri);
                    }
                }
            }
        }
        return uris;
    }

    // ---------------------------------------------------------------------------------------------
    // Theme
    // ---------------------------------------------------------------------------------------------

    private void cycleTheme() {
        currentNightMode = LiteChunkApp.nextNightMode(currentNightMode);
        LiteChunkApp.writeNightMode(this, currentNightMode);
        AppCompatDelegateHolder.set(currentNightMode);
        Toast.makeText(this, LiteChunkApp.describeNightMode(currentNightMode), Toast.LENGTH_SHORT).show();
    }

    /** Kept in one place so the delegate import does not drag a deprecation warning into the activity body. */
    public static final class AppCompatDelegateHolder {
        static void set(int mode) {
            androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(mode);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Export (copy an archive to a location the user picks)
    // ---------------------------------------------------------------------------------------------

    /**
     * Ask where to save a copy of {@code source}. The archive in {@code output/} is never moved: exporting is a
     * second copy at a path the user controls, optionally with the other extension.
     */
    public void startExport(File source, String suggestedName) {
        if (source == null || !source.isFile()) {
            Toast.makeText(this, Localization.get(R.string.MainActivity_08), Toast.LENGTH_SHORT).show();
            return;
        }
        pendingExport = source;
        createDocument.launch(suggestedName);
    }

    /**
     * Send a finished save into a Java launcher.
     * <p>
     * This lives on the activity rather than on a fragment because there are three entry points (the convert tab's
     * output list, the files tab's action sheet and the row swipe) and only the activity is reachable from all of
     * them; the tree picker launcher has to be registered here for the same reason.
     */
    void importGame(Store.OutputFile file) {
        if (file == null || file.file == null) {
            return;
        }
        if (file.isChineseImportable()) {
            ChineseImport.open(this, file.file);
            return;
        }
        if (file.chineseKind == com.frenetic.litechunk.sdk.ChineseArchive.Kind.SECONDARY_UNSUPPORTED) {
            Toast.makeText(this, Localization.get(R.string.ChineseActions_secondary_title) + "\n"
                    + Localization.get(R.string.ChineseActions_secondary_message), Toast.LENGTH_LONG).show();
            return;
        }
        if (file.bedrock) {
            Importers.openInGame(this, file.file, true);
            return;
        }
        importJava(file.file);
    }

    private void importJava(File archive) {
        JavaImport.showSheet(this, archive, new JavaImport.Chooser() {
            @Override
            public void direct(File directArchive) {
                Uri remembered = JavaImport.rememberedTree(MainActivity.this);
                if (remembered != null) {
                    writeToLauncher(remembered, directArchive);
                    return;
                }
                pendingLauncherArchive = directArchive;
                pickLauncherTree.launch(JavaImport.fclTreeHint());
            }

            @Override
            public void exportOnly(File exportArchive) {
                startExport(exportArchive, exportArchive.getName());
            }
        });
    }

    private void onLauncherTreePicked(@Nullable Uri tree) {
        File archive = pendingLauncherArchive;
        pendingLauncherArchive = null;
        if (tree == null || archive == null) {
            return;
        }
        try {
            getContentResolver().takePersistableUriPermission(tree,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (SecurityException ignored) {
            // The grant still works for this session; only remembering it for next time failed.
        }
        writeToLauncher(tree, archive);
    }

    private void writeToLauncher(Uri tree, File archive) {
        JavaImport.writeIntoTree(this, tree, archive, (ok, message) -> Toast.makeText(this,
                ok ? Localization.get(R.string.JavaImport_23).replace("$1", message) : message,
                ok ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG).show());
    }

    private void copyToPickedLocation(Uri target) {
        File source = pendingExport;
        pendingExport = null;
        if (target == null || source == null) {
            return;
        }
        Toast.makeText(this, Localization.get(R.string.MainActivity_09), Toast.LENGTH_SHORT).show();
        io.execute(() -> {
            try (InputStream in = new FileInputStream(source);
                 OutputStream out = getContentResolver().openOutputStream(target, "wt")) {
                if (out == null) {
                    throw new IOException(Localization.get(R.string.MainActivity_10));
                }
                byte[] buffer = new byte[128 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                }
                runOnUiThread(() -> Toast.makeText(this, Localization.get(R.string.MainActivity_11), Toast.LENGTH_SHORT).show());
            } catch (Throwable failure) {
                runOnUiThread(() -> Toast.makeText(this, Localization.get(R.string.MainActivity_12) + Job.describe(failure), Toast.LENGTH_LONG).show());
            }
        });
    }

    @Override
    public void onBackPressed() {
        if (binding.pager.getCurrentItem() == 1) {
            binding.pager.setCurrentItem(0, true);
            return;
        }
        super.onBackPressed();
    }

    @SuppressWarnings("unused")
    private static void unusedKeepImport(Intent ignored) {
    }

    // ---------------------------------------------------------------------------------------------
    // Pages
    // ---------------------------------------------------------------------------------------------

    public static final class PagerAdapter extends FragmentStateAdapter {

        PagerAdapter(@NonNull AppCompatActivity activity) {
            super(activity);
        }

        @NonNull
        @Override
        public Fragment createFragment(int position) {
            return position == 0 ? new ConvertFragment() : new FilesFragment();
        }

        @Override
        public int getItemCount() {
            return 2;
        }
    }
}
