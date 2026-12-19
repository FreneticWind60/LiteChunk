package com.frenetic.litechunk;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.frenetic.litechunk.databinding.FragmentConvertBinding;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.checkbox.MaterialCheckBox;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;


import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * The conversion page: a batch list, the target format and the result of this round.
 */
public class ConvertFragment extends Fragment implements Store.Listener, Controller.Listener {

    private FragmentConvertBinding binding;
    private QueueAdapter queueAdapter;
    private OutputAdapter outputAdapter;

    private ActivityResultLauncher<String[]> pickArchive;
    private ActivityResultLauncher<Uri> pickFolder;

    private Formats formats;
    private String edition = "BEDROCK";
    private String formatId;
    /** Set when the user dismissed the error card for a specific message, so it does not reappear instantly. */
    private String dismissedError;
    /** Guards against the toggle group listener re-entering render(). */
    private boolean rendering;
    private int renderedQueueSize = -1;
    private boolean renderedRunning;
    private String renderedSignature = "";

    /** Bundled once; the resource lookup is not worth repeating five times a second. */
    private String[] quotes;
    /** Last line put in {@code tvQuote}, so a progress tick that lands inside the same window does not re-layout. */
    private String shownQuote = "";
    /** One scroll per run, see {@link #renderInternal()}. */
    private boolean autoScrolled;
    /** Remembered independently of the edition toggle, so switching to Java and back does not lose the choice. */
    private boolean chineseOutput;
    private static final String KEY_CHINESE_OUTPUT = "convertChineseOutput";

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Batch add: several archives queued in one pick is the common case (a folder full of exports).
        pickArchive = registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(), this::onArchivesPicked);
        pickFolder = registerForActivityResult(new ActivityResultContracts.OpenDocumentTree(), this::onFolderPicked);
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = FragmentConvertBinding.inflate(inflater, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        Store store = Store.get(requireContext());
        Controller controller = Controller.get(requireContext());

        queueAdapter = new QueueAdapter(store.queue, this::removeQueueItem);
        binding.rvQueue.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.rvQueue.setAdapter(queueAdapter);
        // Swipe either way to drop an entry: the row is 58dp tall and the remove button is small on purpose.
        new ItemTouchHelper(new SwipeToRemove()).attachToRecyclerView(binding.rvQueue);
        // ViewPager2 sits above this list with its own RecyclerView, which claims every horizontal drag before
        // ItemTouchHelper ever sees it, so swiping a row switched pages instead of removing it. Take the gesture
        // on touch-down and hand it back as soon as it turns out to be vertical, so the page still scrolls.
        binding.rvQueue.addOnItemTouchListener(new HorizontalGestureOwner());

        outputAdapter = new OutputAdapter(Controller.get(requireContext()).roundOutputs().isEmpty()
                ? new ArrayList<>()
                : OutputAdapter.wrap(controller.roundOutputs()),
                this::openOutput);
        binding.rvOutputs.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.rvOutputs.setAdapter(outputAdapter);

        binding.btnAdd.setOnClickListener(this::showSourceSheet);
        binding.btnConvert.setOnClickListener(this::startConversion);
        binding.btnCancel.setOnClickListener(v -> controller.cancel());
        quotes = getResources().getStringArray(R.array.quote_lines);
        binding.tvGoFiles.setOnClickListener(v -> {
            if (requireActivity() instanceof MainActivity activity) {
                activity.showFilesPage();
            }
        });
        binding.btnDismissError.setOnClickListener(v -> {
            dismissedError = controller.lastError();
            render();
        });

        binding.toggleEdition.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (!isChecked) {
                return;
            }
            String wanted = checkedId == R.id.btnJava ? "JAVA" : "BEDROCK";
            if (wanted.equals(edition)) {
                return; // also the path taken by render(), which re-checks the current edition
            }
            edition = wanted;
            formatId = null; // reset to the newest version of the chosen edition
            render();
        });
        binding.rowVersion.setOnClickListener(v -> showVersionPicker());
        binding.rowNaming.setOnClickListener(v -> showNamingSheet());
        chineseOutput = requireContext().getSharedPreferences("litechunk", Context.MODE_PRIVATE)
                .getBoolean(KEY_CHINESE_OUTPUT, false);
        binding.cbChineseOutput.setChecked(chineseOutput);
        binding.cbChineseOutput.setOnCheckedChangeListener((button, checked) -> {
            chineseOutput = checked;
            requireContext().getSharedPreferences("litechunk", Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_CHINESE_OUTPUT, checked).apply();
            render();
        });

        store.addListener(this);
        controller.addListener(this);
        controller.loadFormats(loaded -> {
            formats = loaded;
            render();
        });
        render();
    }

    @Override
    public void onDestroyView() {
        Store.get(requireContext()).removeListener(this);
        Controller.get(requireContext()).removeListener(this);
        binding = null;
        super.onDestroyView();
    }

    // ---------------------------------------------------------------------------------------------
    // Adding sources
    // ---------------------------------------------------------------------------------------------

    /**
     * Open the actions for one finished file, and drop the row when the user deletes it - the list is the controller's
     * record of this round, not a folder scan, so nothing else would notice the file is gone.
     */
    private void openOutput(Store.OutputFile output) {
        OutputActions.showSheet(requireActivity(), output, () -> {
            Controller.get(requireContext()).forgetRoundOutput(output.file);
            render();
        });
    }

    private void showSourceSheet(View anchor) {
        BottomSheetDialog sheet = new BottomSheetDialog(requireContext());
        View content = LayoutInflater.from(requireContext()).inflate(R.layout.sheet_pick_source, null);
        content.findViewById(R.id.rowArchive).setOnClickListener(v -> {
            sheet.dismiss();
            pickArchive.launch(new String[]{"*/*"});
        });
        content.findViewById(R.id.rowFolder).setOnClickListener(v -> {
            sheet.dismiss();
            pickFolder.launch(null);
        });
        content.findViewById(R.id.btnSheetCancel).setOnClickListener(v -> sheet.dismiss());
        sheet.setContentView(content);
        sheet.show();
    }

    private void onArchivesPicked(List<Uri> uris) {
        if (uris == null || uris.isEmpty()) {
            return;
        }
        Store store = Store.get(requireContext());
        List<QueueItem> added = new ArrayList<>();
        for (Uri uri : uris) {
            QueueItem item = QueueItem.fromDocument(requireContext(), uri);
            if (store.add(item)) {
                added.add(item);
            }
        }
        if (added.isEmpty()) {
            Toast.makeText(requireContext(), Text.get(R.string.ConvertFragment_01), Toast.LENGTH_SHORT).show();
        }
        for (QueueItem item : added) {
            Controller.get(requireContext()).detect(requireContext(), item);
        }
        pickDefaultTarget();
    }

    private void onFolderPicked(Uri uri) {
        if (uri == null) {
            return;
        }
        // Keep the grant across a restart: the entry only stores the URI, the bytes are read at conversion time.
        try {
            requireContext().getContentResolver().takePersistableUriPermission(
                    uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (RuntimeException ignored) {
            // Not every provider offers persistable grants.
        }
        QueueItem item = QueueItem.fromTree(requireContext(), uri);
        if (!Store.get(requireContext()).add(item)) {
            Toast.makeText(requireContext(), Text.get(R.string.ConvertFragment_02), Toast.LENGTH_SHORT).show();
            return;
        }
        Controller.get(requireContext()).detect(requireContext(), item);
        pickDefaultTarget();
    }

    private void removeQueueItem(int position) {
        if (Controller.get(requireContext()).isRunning()) {
            Toast.makeText(requireContext(), Text.get(R.string.ConvertFragment_03), Toast.LENGTH_SHORT).show();
            return;
        }
        Store.get(requireContext()).removeAt(position);
    }

    /**
     * Pick the edition the list most likely wants: a list of Bedrock worlds usually means "give me Java", and the
     * other way round. Only applied while the user has not chosen a version explicitly.
     */
    private void pickDefaultTarget() {
        if (binding == null || formatId != null) {
            return;
        }
        int java = 0;
        int bedrock = 0;
        for (QueueItem item : Store.get(requireContext()).queue) {
            if (item.formatId == null) {
                continue;
            }
            if (item.formatId.toUpperCase(Locale.ROOT).startsWith("JAVA")) {
                java++;
            } else {
                bedrock++;
            }
        }
        // Nothing recognised yet (detection still running, or the list just emptied after a finished batch): keep
        // the target the user is looking at instead of snapping back to a default.
        if (java + bedrock == 0) {
            return;
        }
        String wanted = bedrock > java ? "JAVA" : "BEDROCK";
        if (!wanted.equals(edition)) {
            // Do not set `edition` here: the toggle listener owns that field and early-returns when it already
            // matches, which used to leave the target version label showing the previous edition (Java selected,
            // Bedrock's 1.26.60 still on screen). Letting the listener run makes it reset formatId and re-render.
            binding.toggleEdition.check("JAVA".equals(wanted) ? R.id.btnJava : R.id.btnBedrock);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Target format
    // ---------------------------------------------------------------------------------------------

    private void showVersionPicker() {
        if (Controller.get(requireContext()).isRunning()) {
            Toast.makeText(requireContext(), Text.get(R.string.ConvertFragment_04), Toast.LENGTH_SHORT).show();
            return;
        }
        Formats.Group group = formats == null ? null : formats.group(edition);
        if (group == null) {
            Toast.makeText(requireContext(), Text.get(R.string.ConvertFragment_05), Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = group.versions;
        String theCurrent = currentFormatId();
        int checked = theCurrent == null ? 0 : group.indexOf(theCurrent);

        View content = getLayoutInflater().inflate(R.layout.sheet_version_picker, null);
        RecyclerView list = content.findViewById(R.id.listVersions);
        list.setLayoutManager(new LinearLayoutManager(requireContext()));
        ((TextView) content.findViewById(R.id.tvTitle)).setText(
                formats.editionLabel(edition) + Text.get(R.string.ConvertFragment_06));
        ((TextView) content.findViewById(R.id.tvSubtitle)).setText(R.string.ConvertFragment_43);

        BottomSheetDialog sheet = new BottomSheetDialog(requireContext());
        // Picking applies immediately: the row is the choice, not a staging state a dismissed sheet throws away.
        VersionAdapter adapter = new VersionAdapter(labels, checked, "BEDROCK".equals(edition), index -> {
            formatId = group.formatIds[index];
            sheet.dismiss();
            render();
        });
        list.setAdapter(adapter);

        // 48dp rows, capped to most of the screen: a Java list runs to eighty entries, and the sheet has to fit on a
        // phone without pushing its own header off the top. Lifted out of the open path because a filter that leaves
        // three rows must shrink the sheet too, or the rest of the screen is empty sheet.
        int rowHeight = dp(48);
        int cap = (int) (getResources().getDisplayMetrics().heightPixels * 0.58f);
        fitListHeight(list, adapter.getItemCount(), rowHeight, cap);

        TextView empty = content.findViewById(R.id.tvEmpty);
        TextInputEditText search = content.findViewById(R.id.etSearch);
        // Live filtering: the adapter is rebuilt on every keystroke and the empty state takes the list's place when
        // nothing is left, so there is no search button to press and no second copy of the query to keep in step.
        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {
                // Nothing to undo: the adapter rebuilds from the labels array, not from the rows on screen.
            }

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {
                // afterTextChanged is the hook that has the final text; this one fires too early to filter on.
            }

            @Override
            public void afterTextChanged(Editable text) {
                adapter.setQuery(text.toString());
                int rows = adapter.getItemCount();
                boolean nothing = adapter.countVersions() == 0;
                empty.setVisibility(nothing ? View.VISIBLE : View.GONE);
                list.setVisibility(nothing ? View.GONE : View.VISIBLE);
                if (!nothing) {
                    fitListHeight(list, rows, rowHeight, cap);
                    list.scrollToPosition(adapter.positionOfSelected());
                }
            }
        });
        // Enter is a search action, not a newline: the list already filtered, so all that is left for it to do is
        // drop the keyboard that is covering the rows.
        search.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId != EditorInfo.IME_ACTION_SEARCH && actionId != EditorInfo.IME_ACTION_DONE) {
                return false;
            }
            InputMethodManager keyboard =
                    (InputMethodManager) requireContext().getSystemService(Context.INPUT_METHOD_SERVICE);
            keyboard.hideSoftInputFromWindow(view.getWindowToken(), 0);
            view.clearFocus();
            return true;
        });

        // The params must match the parent (a LinearLayout here), not the view: LinearLayout casts every child to
        // LinearLayout.LayoutParams while measuring, and a RecyclerView.LayoutParams crashes the sheet on open.
        sheet.setContentView(content);
        sheet.show();
        list.scrollToPosition(adapter.positionOfSelected());
    }

    /**
     * Sizes the version list to the rows it currently holds, capped to most of the screen.
     * <p>
     * Three rows are the floor even when fewer match, so a two-row result does not leave the row itself jammed
     * against the sheet's bottom edge while the user is still typing.
     *
     * @param rows adapter item count, headings included.
     */
    private static void fitListHeight(RecyclerView list, int rows, int rowHeight, int cap) {
        list.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                Math.min(cap, Math.max(rowHeight * 3, Math.max(1, rows) * rowHeight))));
    }

    private String currentFormatId() {
        if (formats == null) {
            return null;
        }
        Formats.Group group = formats.group(edition);
        if (group == null) {
            return null;
        }
        return formatId != null && formatId.startsWith(edition + "_") ? formatId : group.latestFormatId();
    }

    private String currentVersionLabel() {
        if (formats == null) {
            return "—";
        }
        Formats.Group group = formats.group(edition);
        if (group == null) {
            return "—";
        }
        String id = currentFormatId();
        int index = id == null ? 0 : group.indexOf(id);
        return index >= 0 && index < group.versions.length ? group.versions[index] : "—";
    }

    // ---------------------------------------------------------------------------------------------
    // Output naming
    // ---------------------------------------------------------------------------------------------

    /** A real name to preview the template with, so the row shows something meaningful before any conversion. */
    private String namingSampleName() {
        List<QueueItem> queue = Store.get(requireContext()).queue;
        return queue.isEmpty() ? Text.get(R.string.ConvertFragment_08) : queue.get(0).name;
    }

    private String namingPreview(boolean bedrock) {
        String name = Naming.preview(requireContext(), namingSampleName(), bedrock,
                bedrock && chineseOutput);
        // The extension is part of what the user is choosing: turning off Text.get(R.string.ConvertFragment_09) changes it.
        String extension = bedrock && Naming.mcworld(requireContext()) ? ".mcworld" : ".zip";
        return name + extension;
    }

    /**
     * The naming sheet: order, inclusion and separator, with a live preview.
     * <p>
     * Rows are built in code rather than declared three times in XML because the row order itself is what the user is
     * editing — a fixed row could not be moved.
     */
    private void showNamingSheet() {
        Controller controller = Controller.get(requireContext());
        if (controller.isRunning()) {
            Toast.makeText(requireContext(), Text.get(R.string.ConvertFragment_10), Toast.LENGTH_SHORT).show();
            return;
        }
        Context context = requireContext();
        BottomSheetDialog sheet = new BottomSheetDialog(context);
        View content = LayoutInflater.from(context).inflate(R.layout.sheet_naming, null);
        RecyclerView rows = content.findViewById(R.id.namingRows);
        TextView preview = content.findViewById(R.id.tvSheetPreview);
        TextView note = content.findViewById(R.id.tvSheetNote);
        MaterialButtonToggleGroup separators = content.findViewById(R.id.toggleSeparator);
        View mcworldRow = content.findViewById(R.id.rowSheetMcworld);
        MaterialCheckBox mcworld = content.findViewById(R.id.cbSheetMcworld);

        List<String> order = Naming.split(Naming.order(context));
        List<String> enabled = Naming.split(Naming.enabled(context));
        String[] separator = {Naming.separator(context)};
        boolean bedrock = edition.equals("BEDROCK");
        boolean encrypted = bedrock && chineseOutput;
        String sample = namingSampleName();
        // One timestamp for the whole session in the sheet. Re-reading the clock on every refresh made the minute
        // field tick over while the user was still deciding, which looks like a bug in the preview.
        long sampleTime = System.currentTimeMillis();

        Runnable refresh = () -> {
            String rendered = Naming.render(Naming.join(order), Naming.join(enabled), separator[0],
                    sample, bedrock, sampleTime, encrypted);
            String extension = bedrock && Naming.mcworld(context) ? ".mcworld" : ".zip";
            preview.setText(rendered + extension);
            note.setText(enabled.isEmpty()
                    ? Text.get(R.string.ConvertFragment_11)
                    : Text.get(R.string.ConvertFragment_12) + Naming.describeSeparator(separator[0]) + Text.get(R.string.ConvertFragment_13));
        };

        rows.setLayoutManager(new LinearLayoutManager(context));
        NamingAdapter adapter = new NamingAdapter(context, order, enabled, refresh, encrypted);
        rows.setAdapter(adapter);
        ItemTouchHelper drag = new ItemTouchHelper(new ItemTouchHelper.SimpleCallback(
                ItemTouchHelper.UP | ItemTouchHelper.DOWN, 0) {
            @Override
            public boolean onMove(@NonNull RecyclerView recycler, @NonNull RecyclerView.ViewHolder from,
                                  @NonNull RecyclerView.ViewHolder to) {
                int start = from.getBindingAdapterPosition();
                int end = to.getBindingAdapterPosition();
                if (start < 0 || end < 0) {
                    return false;
                }
                Collections.swap(order, order.indexOf(adapter.visibleToken(start)),
                        order.indexOf(adapter.visibleToken(end)));
                adapter.notifyItemMoved(start, end);
                refresh.run();
                return true;
            }

            @Override
            public void onSwiped(@NonNull RecyclerView.ViewHolder holder, int direction) {
                // Swiping a row away would silently drop a token, and there is no sensible replacement for it.
            }

            @Override
            public boolean isLongPressDragEnabled() {
                return true;
            }
        });
        drag.attachToRecyclerView(rows);
        adapter.setDrag(drag);

        separators.check("-".equals(separator[0]) ? R.id.sepDash
                : "_".equals(separator[0]) ? R.id.sepUnder : R.id.sepNone);
        separators.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (!isChecked) {
                return;
            }
            separator[0] = checkedId == R.id.sepDash ? "-" : checkedId == R.id.sepUnder ? "_" : "";
            refresh.run();
        });

        mcworldRow.setVisibility(bedrock ? View.VISIBLE : View.GONE);
        mcworld.setChecked(Naming.mcworld(context));
        mcworld.setOnCheckedChangeListener((button, checked) -> {
            Naming.saveMcworld(context, checked);
            refresh.run();
        });

        content.findViewById(R.id.btnNamingReset).setOnClickListener(v -> {
            Naming.reset(context);
            order.clear();
            order.addAll(Naming.split(Naming.DEFAULT_ORDER));
            enabled.clear();
            enabled.addAll(Naming.split(Naming.DEFAULT_ENABLED));
            separator[0] = Naming.DEFAULT_SEPARATOR;
            separators.check(R.id.sepDash);
            mcworld.setChecked(true);
            adapter.notifyDataSetChanged();
            refresh.run();
        });
        content.findViewById(R.id.btnNamingDone).setOnClickListener(v -> {
            Naming.save(context, Naming.join(order), Naming.join(enabled), separator[0]);
            Naming.saveMcworld(context, mcworld.isChecked());
            sheet.dismiss();
            render();
        });

        refresh.run();
        sheet.setContentView(content);
        sheet.show();
    }

    /**
     * One draggable row per naming token: the checkbox that includes it, and a handle that starts the drag.
     * <p>
     * A RecyclerView rather than three hand-built rows because reordering is now a drag: an {@link ItemTouchHelper}
     * needs positions to move between, and rebuilding the whole list on every change — which is what the old
     * arrow-button version did — would cancel the drag under the user's finger on the first move.
     */
    private final class NamingAdapter extends RecyclerView.Adapter<NamingAdapter.Holder> {

        private final Context context;
        private final List<String> order;
        private final List<String> enabled;
        private final Runnable onChanged;
        private final boolean showEncrypted;
        private ItemTouchHelper drag;

        NamingAdapter(Context context, List<String> order, List<String> enabled, Runnable onChanged,
                      boolean showEncrypted) {
            this.context = context;
            this.order = order;
            this.enabled = enabled;
            this.onChanged = onChanged;
            this.showEncrypted = showEncrypted;
        }

        String visibleToken(int position) {
            int seen = 0;
            for (String token : order) {
                if (Naming.TOKEN_ENC.equals(token) && !showEncrypted) {
                    continue;
                }
                if (seen++ == position) {
                    return token;
                }
            }
            return order.get(0);
        }

        void setDrag(ItemTouchHelper drag) {
            this.drag = drag;
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setLayoutParams(new RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT, dp(48)));

            MaterialCheckBox check = new MaterialCheckBox(context);
            check.setTextSize(14F);
            check.setTextColor(ContextCompat.getColor(context, R.color.text));
            check.setLayoutParams(new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1F));

            ImageView handle = new ImageView(context);
            handle.setImageResource(R.drawable.ic_drag);
            handle.setColorFilter(ContextCompat.getColor(context, R.color.text_faint));
            handle.setPadding(dp(8), dp(8), dp(8), dp(8));
            handle.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
            handle.setContentDescription(Text.get(R.string.ConvertFragment_14));

            row.addView(check);
            row.addView(handle);
            return new Holder(row, check, handle);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder holder, int position) {
            String token = visibleToken(position);
            // Detached first: assigning the saved state would otherwise fire the listener and rewrite the list
            // while the adapter is still binding it.
            holder.check.setOnCheckedChangeListener(null);
            holder.check.setText(Naming.label(token));
            holder.check.setChecked(enabled.contains(token));
            holder.check.setOnCheckedChangeListener((button, checked) -> {
                if (checked && !enabled.contains(token)) {
                    enabled.add(token);
                } else if (!checked) {
                    enabled.remove(token);
                }
                onChanged.run();
            });
            holder.handle.setOnTouchListener((view, event) -> {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN && drag != null) {
                    drag.startDrag(holder);
                }
                return false;
            });
        }

        @Override
        public int getItemCount() {
            int count = order.size();
            if (!showEncrypted && order.contains(Naming.TOKEN_ENC)) {
                count--;
            }
            return count;
        }

        static final class Holder extends RecyclerView.ViewHolder {
            final MaterialCheckBox check;
            final ImageView handle;

            Holder(LinearLayout row, MaterialCheckBox check, ImageView handle) {
                super(row);
                this.check = check;
                this.handle = handle;
            }
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /**
     * The shared two-line dialog header: what to decide in Chinese at 19sp, the NBT / system key in English at 11sp.
     * A plain {@code setTitle()} renders both at the same size, which made the English line read as a second heading.
     */
    private View dialogTitle(String titleZh, String titleEn) {
        com.frenetic.litechunk.databinding.DialogHeaderBinding header =
                com.frenetic.litechunk.databinding.DialogHeaderBinding.inflate(getLayoutInflater());
        header.tvTitle.setText(titleZh);
        if (titleEn == null || titleEn.isEmpty()) {
            header.tvSubtitle.setVisibility(View.GONE);
        } else {
            header.tvSubtitle.setText(titleEn);
        }
        return header.getRoot();
    }

    // ---------------------------------------------------------------------------------------------
    // Conversion
    // ---------------------------------------------------------------------------------------------

    private void startConversion(View anchor) {
        Controller controller = Controller.get(requireContext());
        Store store = Store.get(requireContext());
        if (controller.isRunning()) {
            return;
        }
        if (ChineseActions.isBusy() || ChineseImport.isBusy()) {
            Toast.makeText(requireContext(), Text.get(R.string.ChineseActions_busy), Toast.LENGTH_SHORT).show();
            return;
        }
        String id = currentFormatId();
        if (id == null) {
            Toast.makeText(requireContext(), Text.get(R.string.ConvertFragment_15), Toast.LENGTH_SHORT).show();
            return;
        }
        if (store.queue.isEmpty()) {
            Toast.makeText(requireContext(), Text.get(R.string.ConvertFragment_16), Toast.LENGTH_SHORT).show();
            return;
        }
        boolean bedrock = edition.equals("BEDROCK");
        boolean packMcworld = bedrock && Naming.mcworld(requireContext());
        boolean deleteSource = binding.cbDeleteSource.isChecked();
        boolean convertEntities = binding.cbConvertEntities.isChecked();
        boolean protectForChinese = bedrock && chineseOutput;

        // A conversion that runs out of room fails halfway, and the user is left guessing which of the two things
        // went wrong (bad save, or full disk). Asking here turns that into a decision. Only a warning: the estimate
        // is deliberately generous, so refusing outright would block work that would have fit.
        long needed = Space.estimate(store.queue);
        long free = Space.free(requireContext());
        if (needed > 0L && free > 0L && free < needed) {
            new MaterialAlertDialogBuilder(requireContext())
                    .setTitle(Text.get(R.string.ConvertFragment_17))
                    .setMessage(Text.get(R.string.ConvertFragment_18) + WorldFiles.humanSize(needed)
                            + Text.get(R.string.ConvertFragment_19) + WorldFiles.humanSize(free) + "。\n\n"
                            + Text.get(R.string.ConvertFragment_20)
                            + Text.get(R.string.ConvertFragment_21))
                    .setNegativeButton(Text.get(R.string.ConvertFragment_22), null)
                    .setPositiveButton(Text.get(R.string.ConvertFragment_23), (dialog, which) -> {
                        announceBackgroundLimits(() -> begin(controller, store, id, packMcworld, deleteSource,
                                convertEntities, protectForChinese));
                    })
                    .show();
            return;
        }
        announceBackgroundLimits(() -> begin(controller, store, id, packMcworld, deleteSource, convertEntities,
                protectForChinese));
    }

    /**
     * Explain, once, that the system is allowed to freeze a background app and how to stop it doing so.
     * <p>
     * The screen already stays on while the conversion runs (see {@link MainActivity}), which is what removes the
     * need to babysit it. The remaining risk is the OEM freezer — a foreground service survives it in theory, but
     * MIUI, ColorOS and OriginOS suspend workers anyway — and there is no API to lift that except asking the user
     * to whitelist the app. Shown on the first conversion only, and never when the app is already exempt, so the
     * user who has dealt with it is not asked twice.
     */
    /**
     * Turn the engine's stage code into text.
     * <p>
     * The engine reports stable codes ({@code terrain}, {@code entities}, {@code compact}, {@code finish}) instead of
     * display strings, because the engine has no resources. The service's own stages are already localised before they
     * reach here, so anything unknown is shown as it came in.
     *
     * @param stage the code reported by the engine or the service, may be null.
     * @return text to show.
     */
    private static String localizedStage(String stage) {
        if (stage == null) {
            return null;
        }
        return switch (stage) {
            case "terrain" -> Text.get(R.string.stage_terrain);
            case "entities" -> Text.get(R.string.stage_entities);
            case "compact" -> Text.get(R.string.stage_compact);
            case "finish" -> Text.get(R.string.stage_finish);
            default -> stage;
        };
    }

    private void announceBackgroundLimits(Runnable start) {
        Context context = requireContext();
        if (LiteChunkApp.hasSeenBackgroundHint(context) || isExemptFromBatteryOptimisation(context)) {
            LiteChunkApp.markBackgroundHintSeen(context);
            start.run();
            return;
        }
        new MaterialAlertDialogBuilder(context)
                .setCustomTitle(dialogTitle(Text.get(R.string.ConvertFragment_24), "Background limits"))
                .setMessage(Text.get(R.string.ConvertFragment_25)
                        + Text.get(R.string.ConvertFragment_26)
                        + Text.get(R.string.ConvertFragment_27))
                .setNegativeButton(Text.get(R.string.ConvertFragment_28), (dialog, which) -> {
                    LiteChunkApp.markBackgroundHintSeen(context);
                    start.run();
                })
                .setPositiveButton(Text.get(R.string.ConvertFragment_29), (dialog, which) -> {
                    LiteChunkApp.markBackgroundHintSeen(context);
                    openBatterySettings(context);
                    start.run();
                })
                .show();
    }

    private static boolean isExemptFromBatteryOptimisation(Context context) {
        PowerManager power = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        return power != null && power.isIgnoringBatteryOptimizations(context.getPackageName());
    }

    /** The request dialog first; the settings list is the fallback when a ROM does not implement the former. */
    private static void openBatterySettings(Context context) {
        try {
            Intent request = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + context.getPackageName()));
            context.startActivity(request);
            return;
        } catch (RuntimeException ignored) {
            // Some OEMs ship a stub for this action; fall through to the list.
        }
        try {
            context.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (RuntimeException ignored) {
            // Nothing left to try, the hint text was still read.
        }
    }

    private void begin(Controller controller, Store store, String id, boolean packMcworld, boolean deleteSource,
                       boolean convertEntities, boolean protectForChinese) {
        controller.start(new ArrayList<>(store.queue), id, packMcworld, deleteSource, convertEntities,
                protectForChinese);
        render();
    }

    // ---------------------------------------------------------------------------------------------
    // Rendering
    // ---------------------------------------------------------------------------------------------

    @Override
    public void onQueueChanged() {
        render();
        // An entry can arrive from the file page too (Text.get(R.string.ConvertFragment_30)), and a Bedrock-only list should still default to Java.
        // pickDefaultTarget() itself backs off once the user has picked a target explicitly.
        pickDefaultTarget();
    }

    @Override
    public void onOutputsChanged() {
        // The outputs of this round live in the controller, not in the scanned folder, so nothing to do here.
    }

    @Override
    public void onControllerChanged() {
        render();
    }

    private void render() {
        if (binding == null || rendering) {
            return;
        }
        rendering = true;
        try {
            renderInternal();
        } finally {
            rendering = false;
        }
    }

    private void renderInternal() {
        Controller controller = Controller.get(requireContext());
        Store store = Store.get(requireContext());
        boolean running = controller.isRunning();
        boolean bedrock = edition.equals("BEDROCK");

        binding.toggleEdition.check(bedrock ? R.id.btnBedrock : R.id.btnJava);
        binding.tvVersion.setText(currentVersionLabel());
        binding.tvNamingPreview.setText(namingPreview(bedrock));

        int count = store.queue.size();
        binding.tvQueueCount.setText(count == 0 ? "" : count + Text.get(R.string.ConvertFragment_31));
        binding.tvQueueEmpty.setVisibility(count == 0 ? View.VISIBLE : View.GONE);
        binding.tvQueueHint.setVisibility(count == 0 ? View.GONE : View.VISIBLE);
        // Re-binding the whole list on every progress tick would fight the swipe animation for nothing, so the
        // rows are only rebuilt when something a row actually shows has changed.
        String signature = queueSignature(store, running);
        if (!signature.equals(renderedSignature)) {
            renderedSignature = signature;
            renderedQueueSize = count;
            renderedRunning = running;
            queueAdapter.notifyDataSetChanged();
        }

        boolean formatsReady = formats != null && currentFormatId() != null;
        boolean canConvert = formatsReady && count > 0 && !running;
        binding.btnConvert.setEnabled(canConvert);
        // A Material button with a custom backgroundTint does not visibly dim when disabled, and Text.get(R.string.ConvertFragment_32) looking
        // active on an empty list is the first thing a new user taps.
        binding.btnConvert.setAlpha(canConvert ? 1F : 0.4F);
        binding.btnConvert.setText(running ? Text.get(R.string.ConvertFragment_33) : Text.get(R.string.ConvertFragment_34));
        binding.btnAdd.setEnabled(!running);
        binding.cbDeleteSource.setEnabled(!running);
        binding.rowVersion.setEnabled(!running);
        binding.rowNaming.setEnabled(!running);
        binding.cbChineseOutput.setEnabled(bedrock && !running);
        binding.cbChineseOutput.setAlpha(bedrock && !running ? 1F : 0.45F);
        binding.tvChineseOutputHint.setAlpha(bedrock ? 1F : 0.45F);

        if (formats == null) {
            binding.tvEngine.setText(Text.get(R.string.ConvertFragment_35));
        } else {
            binding.tvEngine.setText(Text.get(R.string.ConvertFragment_36) + formats.engineVersion + Text.get(R.string.ConvertFragment_37)
                    + formats.groups.length + Text.get(R.string.ConvertFragment_38));
        }

        // Progress
        if (running) {
            binding.cardProgress.setVisibility(View.VISIBLE);
            String title = controller.total() <= 1
                    ? controller.currentName()
                    : (controller.index() + 1) + "/" + controller.total() + " " + controller.currentName();
            binding.tvProgressTitle.setText(title);
            int percent = (int) Math.round(Math.max(0D, Math.min(1D, controller.progress())) * 100D);
            binding.tvProgressPercent.setText(percent + "%");
            binding.progress.setProgressCompat(percent, true);
            String stage = localizedStage(controller.stage());
            binding.tvStage.setText(stage == null || stage.isEmpty()
                    ? Text.get(R.string.ConvertFragment_39) + controller.elapsedSeconds() + Text.get(R.string.ConvertFragment_40)
                    : stage + " · " + controller.elapsedSeconds() + Text.get(R.string.ConvertFragment_41));
            // Indexed off the elapsed time rather than a counter: this method runs on every progress tick (five
            // times a second), so any "advance to the next line" state would burn the whole list in 12 seconds.
            String quote = quoteFor(controller.elapsedSeconds());
            if (!quote.equals(shownQuote)) {
                shownQuote = quote;
                binding.tvQuote.setText(quote);
            }
            if (!autoScrolled) {
                // The cancel row is the last thing in the card, and on a tall phone the card grows past the fold the
                // moment it appears: the row would land under the gesture area, where taps never arrive.
                // Scrolling to the end once, at the start of a run, is also what a user would do by hand.
                autoScrolled = true;
                binding.getRoot().post(() -> binding.getRoot()
                        .smoothScrollTo(0, binding.getRoot().getChildAt(0).getHeight()));
            }
        } else {
            autoScrolled = false;
            binding.cardProgress.setVisibility(View.GONE);
        }

        // Outputs of this round
        List<File> round = controller.roundOutputs();
        if (round.isEmpty()) {
            binding.cardOutputs.setVisibility(View.GONE);
        } else {
            binding.cardOutputs.setVisibility(View.VISIBLE);
            outputAdapter.submit(OutputAdapter.wrap(round));
        }

        // Error
        String error = controller.lastError();
        if (error == null || error.equals(dismissedError)) {
            binding.cardError.setVisibility(View.GONE);
        } else {
            binding.cardError.setVisibility(View.VISIBLE);
            binding.tvError.setText(error);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Passing the time
    // ---------------------------------------------------------------------------------------------

    /** How long one line stays on screen. The brief was "every 5 to 10 seconds"; the middle is 7. */
    private static final long QUOTE_SECONDS = 7L;

    /**
     * The line for a given moment of this run.
     * <p>
     * Derived from the clock instead of being stepped forward on each render, because {@link #renderInternal()} is
     * driven by the progress callback and runs roughly five times a second. A counter would cycle through the whole
     * list in seconds and look like flicker; a time window is also stable across a re-render, a rotation and a
     * configuration change, and needs no extra timer to wake the device up for.
     */
    private String quoteFor(long elapsedSeconds) {
        if (quotes == null || quotes.length == 0) {
            return "";
        }
        int index = (int) ((elapsedSeconds / QUOTE_SECONDS) % quotes.length);
        return quotes[index];
    }

    private String queueSignature(Store store, boolean running) {
        StringBuilder builder = new StringBuilder();
        builder.append(running).append('|');
        for (QueueItem item : store.queue) {
            builder.append(item.id).append(':').append(item.detectDescription()).append(';');
        }
        return builder.toString();
    }

    // ---------------------------------------------------------------------------------------------
    // Swipe to remove
    // ---------------------------------------------------------------------------------------------

    /**
     * Keeps horizontal drags inside the queue list.
     * <p>
     * The page lives in a ViewPager2 (itself a RecyclerView), which intercepts any sideways drag as a page
     * change long before {@link ItemTouchHelper} can start a swipe, so "swipe a row to remove it" silently did
     * nothing. Grabbing the gesture on touch-down and only releasing it when the movement turns out to be
     * vertical keeps both behaviours: sideways removes, up and down still scrolls the page.
     */
    private final class HorizontalGestureOwner implements RecyclerView.OnItemTouchListener {
        private final int touchSlop = ViewConfiguration.get(requireContext()).getScaledTouchSlop();
        private float downX;
        private float downY;

        @Override
        public boolean onInterceptTouchEvent(@NonNull RecyclerView recyclerView, @NonNull MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = event.getX();
                    downY = event.getY();
                    recyclerView.getParent().requestDisallowInterceptTouchEvent(true);
                    break;
                case MotionEvent.ACTION_MOVE:
                    float dx = Math.abs(event.getX() - downX);
                    float dy = Math.abs(event.getY() - downY);
                    if (dy > touchSlop && dy > dx) {
                        recyclerView.getParent().requestDisallowInterceptTouchEvent(false);
                    }
                    break;
                default:
                    recyclerView.getParent().requestDisallowInterceptTouchEvent(false);
                    break;
            }
            return false;
        }

        @Override
        public void onTouchEvent(@NonNull RecyclerView recyclerView, @NonNull MotionEvent event) {
        }

        @Override
        public void onRequestDisallowInterceptTouchEvent(boolean disallowIntercept) {
        }
    }

    /**
     * Left or right swipe on a queue row removes it, which is what makes cleaning up a mis-picked list quick.
     * The row is only removed from the model: the store persists the change and the listener re-renders.
     */
    private final class SwipeToRemove extends ItemTouchHelper.SimpleCallback {
        SwipeToRemove() {
            super(0, ItemTouchHelper.LEFT | ItemTouchHelper.RIGHT);
        }

        @Override
        public boolean onMove(@NonNull RecyclerView recyclerView, @NonNull RecyclerView.ViewHolder viewHolder,
                              @NonNull RecyclerView.ViewHolder target) {
            return false;
        }

        @Override
        public void onSwiped(@NonNull RecyclerView.ViewHolder viewHolder, int direction) {
            int position = viewHolder.getBindingAdapterPosition();
            if (position == RecyclerView.NO_POSITION) {
                return;
            }
            if (Controller.get(requireContext()).isRunning()) {
                queueAdapter.notifyItemChanged(position);
                Toast.makeText(requireContext(), Text.get(R.string.ConvertFragment_42), Toast.LENGTH_SHORT).show();
                return;
            }
            Store.get(requireContext()).removeAt(position);
        }
    }
}
