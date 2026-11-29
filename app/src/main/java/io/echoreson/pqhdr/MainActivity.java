package io.echoreson.pqhdr;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.content.res.ColorStateList;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import io.echoreson.pqhdr.fast.R;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class MainActivity extends Activity implements BatchEngine.Listener {
    private static final int BG = 0xfff4f7f6;
    private static final int PANEL = Color.WHITE;
    private static final int LINE = 0xffd5dfdb;
    private static final int CONTROL_LINE = 0xff788e85;
    private static final int TEXT = 0xff172a24;
    private static final int MUTED = 0xff52665f;
    private static final int ACCENT = 0xff176950;
    private static final int BUTTON_FILL = 0xfff0f5f3;
    private static final int DISABLED_FILL = 0xffe8eeeb;
    private static final int PICK_INPUT = 100, PICK_OUTPUT = 101, REQUEST_NOTIFICATIONS = 102;
    private static final int DEFAULT_SCALE_INDEX = 0;
    private static final int EXPOSURE_ZERO = 40;
    private static final String EXPOSURE_PREF = "exposure_compensation";

    private final List<View> controls = new ArrayList<>();
    private final BatchEngine engine = BatchEngine.get();
    private SharedPreferences preferences;
    private Uri input, output;
    private int scale;
    private final int availableDecodeThreads = Math.max(1, Runtime.getRuntime().availableProcessors());
    private boolean chroma422;
    private Button inputButton, outputButton, previewButton, convertButton;
    private Button stopButton, errorsButton;
    private Button chroma420Button, chroma422Button;
    private final Button[] scaleButtons = new Button[3];
    private TextView status;
    private ImageView preview;
    private ProgressBar progress;
    private CheckBox useMaxDecodeThreads;
    private LinearLayout manualDecodeThreads;
    private Slider decodeThreads;
    private Slider exposure, white, knee, headroom, saturation, quality;
    private BatchEngine.State state;

    interface ValueLabel { String label(int value); }

    private final class Slider {
        final SeekBar bar;
        Slider(LinearLayout panel, String name, String hint, int max, int current, ValueLabel labels) {
            LinearLayout row = row();
            TextView title = text(name, 15, TEXT, true);
            row.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
            TextView value = text(labels.label(current), 14, ACCENT, true);
            value.setGravity(Gravity.END);
            row.addView(value, new LinearLayout.LayoutParams(-2, -2));
            panel.addView(row, new LinearLayout.LayoutParams(-1, -2));
            TextView help = text(hint, 12, MUTED, false);
            add(panel, help, 3);
            bar = new SeekBar(MainActivity.this);
            bar.setMax(max);
            bar.setProgress(current);
            bar.setContentDescription(name);
            bar.setProgressTintList(ColorStateList.valueOf(ACCENT));
            bar.setThumbTintList(ColorStateList.valueOf(ACCENT));
            bar.setProgressBackgroundTintList(ColorStateList.valueOf(CONTROL_LINE));
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                public void onProgressChanged(SeekBar seek, int position, boolean fromUser) {
                    value.setText(labels.label(position));
                    if (fromUser) saveSettings();
                }
                public void onStartTrackingTouch(SeekBar seek) {}
                public void onStopTrackingTouch(SeekBar seek) {}
            });
            panel.addView(bar, new LinearLayout.LayoutParams(-1, dp(45)));
            controls.add(bar);
        }

        int value() { return bar.getProgress(); }
        void reset(int value) { bar.setProgress(value); }
    }

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        preferences = getSharedPreferences("pqhdr", MODE_PRIVATE);
        input = storedUri("input", false);
        output = storedUri("output", true);
        chroma422 = preferences.getBoolean("chroma422", false);
        scale = pref("scale", DEFAULT_SCALE_INDEX, scaleButtons.length - 1);

        ScrollView page = new ScrollView(this);
        page.setFillViewport(true);
        page.setBackgroundColor(BG);
        page.setClipToPadding(false);
        page.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets area = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(area.left, area.top, area.right, area.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        LinearLayout pageBody = new LinearLayout(this);
        pageBody.setOrientation(LinearLayout.VERTICAL);
        pageBody.setGravity(Gravity.CENTER_HORIZONTAL);
        pageBody.setPadding(dp(18), dp(22), dp(18), dp(22));
        page.addView(pageBody, new ScrollView.LayoutParams(-1, -2));
        int available = Math.max(dp(180), getResources().getDisplayMetrics().widthPixels - dp(36));
        LinearLayout body = column();
        pageBody.addView(body, new LinearLayout.LayoutParams(Math.min(dp(700), available), -2));

        add(body, text(getString(R.string.app_name), 32, TEXT, true), 0);
        add(body, text("佳能 HIF → Ultra HDR JPG", 15, MUTED, false), 4);

        LinearLayout folders = section(body, "文件夹");
        inputButton = folderButton(folders, "输入文件夹", input, PICK_INPUT);
        outputButton = folderButton(folders, "输出文件夹", output, PICK_OUTPUT);

        LinearLayout operation = section(body, "批量转换");
        status = text("", 14, MUTED, false);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(operation, status, 9);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setProgressTintList(ColorStateList.valueOf(ACCENT));
        progress.setIndeterminateTintList(ColorStateList.valueOf(ACCENT));
        progress.setProgressBackgroundTintList(ColorStateList.valueOf(LINE));
        add(operation, progress, 4);
        progress.setVisibility(View.GONE);

        convertButton = action("开始转换", this::startConversion);
        skin(convertButton, true);
        add(operation, convertButton, 10);
        stopButton = action("处理完当前照片后停止", engine::cancel);
        controls.remove(stopButton);
        add(operation, stopButton, 8);
        errorsButton = action("查看失败详情", this::showErrors);
        controls.remove(errorsButton);
        add(operation, errorsButton, 8);

        LinearLayout sampling = section(body, "JPG 色度采样");
        LinearLayout samplingOptions = row();
        chroma420Button = action("4:2:0", () -> selectChroma(false));
        chroma422Button = action("4:2:2", () -> selectChroma(true));
        option(samplingOptions, chroma420Button, 0);
        option(samplingOptions, chroma422Button, 8);
        add(sampling, samplingOptions, 10);
        updateChroma();

        LinearLayout decoding = section(body, "HIF 解码");
        useMaxDecodeThreads = new CheckBox(this);
        useMaxDecodeThreads.setText("使用最大线程数（" + availableDecodeThreads + "）");
        useMaxDecodeThreads.setTextColor(TEXT);
        useMaxDecodeThreads.setMinHeight(dp(44));
        useMaxDecodeThreads.setChecked(preferences.getBoolean("maxDecodeThreads", false));
        controls.add(useMaxDecodeThreads);
        add(decoding, useMaxDecodeThreads, 5);

        manualDecodeThreads = column();
        decodeThreads = new Slider(manualDecodeThreads, "并行线程数", "选 1 使用单线程解码。",
                availableDecodeThreads - 1, pref("decodeThreads", defaultDecodeThreads() - 1, availableDecodeThreads - 1),
                value -> (value + 1) + " 线程");
        add(decoding, manualDecodeThreads, 2);
        add(decoding, text("实际并行数受照片图块和解码内存限制。", 12, MUTED, false), 2);
        updateDecodeThreadsVisibility();
        useMaxDecodeThreads.setOnCheckedChangeListener((button, checked) -> {
            updateDecodeThreadsVisibility();
            saveSettings();
        });

        LinearLayout settings = section(body, "转换参数");
        add(settings, new View(this), 11);
        exposure = new Slider(settings, "曝光", "在默认亮度基础上调整整个画面。", 80,
                pref(EXPOSURE_PREF, EXPOSURE_ZERO, 80),
                pos -> pos == EXPOSURE_ZERO ? "0 EV"
                        : String.format(Locale.US, "%+.1f EV", (pos - EXPOSURE_ZERO) / 10f));
        white = new Slider(settings, "PQ 参考白", "决定多少尼特对应线性 SDR 白点。", 320,
                pref("white", 123, 320), pos -> (pos + 80) + " nit");
        knee = new Slider(settings, "SDR 高光压缩起点", "数值越低，越早开始压缩亮部。", 80,
                pref("knee", 30, 80), pos -> (pos + 10) + "%");
        headroom = new Slider(settings, "HDR 峰值上限", "相对于 SDR 白点的最大亮度，单位为档。", 35,
                pref("headroom", 25, 35), pos -> String.format(Locale.US, "%.1f 档", (pos + 5) / 10f));
        saturation = new Slider(settings, "饱和度", "在线性色彩空间中调整。", 150,
                pref("saturation", 100, 150), pos -> pos + "%");
        quality = new Slider(settings, "编码质量", "质量提高时，文件通常更大。", 40,
                pref("quality", 32, 40), pos -> Integer.toString(pos + 60));
        add(settings, text("HDR 增益图尺寸", 15, TEXT, true), 0);
        LinearLayout scaleOptions = row();
        String[] sizes = {"1/2", "1/4", "1/8"};
        for (int i = 0; i < sizes.length; i++) {
            final int index = i;
            scaleButtons[i] = action(sizes[i], () -> {
                scale = index;
                updateScale();
                saveSettings();
            });
            option(scaleOptions, scaleButtons[i], i == 0 ? 0 : 8);
        }
        add(settings, scaleOptions, 8);
        updateScale();
        LinearLayout settingsActions = row();
        Button reset = action("恢复默认", this::reset);
        previewButton = action("预览首张", () -> engine.preview(this, input, settings()));
        option(settingsActions, reset, 0);
        option(settingsActions, previewButton, 8);
        add(settings, settingsActions, 12);

        preview = new ImageView(this);
        preview.setContentDescription("当前设置下的 SDR 照片预览");
        preview.setAdjustViewBounds(true);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setMaxHeight(dp(450));
        preview.setBackground(background(PANEL, 12, LINE));
        add(body, preview, 12);
        preview.setVisibility(View.GONE);

        setContentView(page);
    }

    @Override protected void onStart() {
        super.onStart();
        engine.attach(this);
    }

    @Override protected void onStop() {
        engine.detach(this);
        super.onStop();
    }

    @Override public void onState(BatchEngine.State statusValue) {
        state = statusValue;
        for (View view : controls) view.setEnabled(!state.busy);
        previewButton.setEnabled(!state.busy && input != null);
        convertButton.setEnabled(!state.busy && input != null && output != null);
        stopButton.setVisibility(state.busy && !state.previewing ? View.VISIBLE : View.GONE);
        stopButton.setEnabled(!engine.isStopping());
        errorsButton.setVisibility(state.busy || state.errors.isEmpty() ? View.GONE : View.VISIBLE);
        String message = engine.isStopping() ? "处理完当前照片后停止" : state.message;
        status.setText(state.total > 0 && state.busy
                ? message + "  (" + (state.done + 1) + "/" + state.total + ")" : message);
        progress.setVisibility(state.busy ? View.VISIBLE : View.GONE);
        progress.setIndeterminate(state.total <= 0);
        if (state.total > 0) {
            progress.setMax(state.total);
            progress.setProgress(state.done);
        }
        preview.setImageBitmap(state.preview);
        preview.setVisibility(state.preview == null ? View.GONE : View.VISIBLE);
    }

    private void startConversion() {
        if (input == null || output == null || engine.isBusy()) return;
        try {
            ConversionService.start(this, input, output, settings());
        } catch (RuntimeException failure) {
            engine.reportStartFailure(failure);
            return;
        }
        for (View control : controls) control.setEnabled(false);
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                !preferences.getBoolean("askedForNotifications", false)) {
            preferences.edit().putBoolean("askedForNotifications", true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST_NOTIFICATIONS);
        }
    }

    private void showErrors() {
        if (state == null || state.errors.isEmpty()) return;
        new AlertDialog.Builder(this).setTitle("处理详情").setMessage(String.join("\n\n", state.errors))
                .setPositiveButton("关闭", null).show();
    }

    private Uri storedUri(String key, boolean write) {
        String value = preferences.getString(key, null);
        if (value == null) return null;
        Uri uri = Uri.parse(value);
        for (UriPermission permission : getContentResolver().getPersistedUriPermissions()) {
            if (permission.getUri().equals(uri) && permission.isReadPermission() &&
                    (!write || permission.isWritePermission())) return uri;
        }
        return null;
    }

    private Button folderButton(LinearLayout panel, String label, Uri uri, int request) {
        Button button = action("", () -> pickFolder(request));
        button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        button.setMinHeight(dp(58));
        updateFolder(button, label, uri);
        add(panel, button, 9);
        return button;
    }

    private void updateFolder(Button button, String label, Uri uri) {
        String name = uri == null ? "点击选择" : folderName(uri);
        button.setText(label + "\n" + name);
    }

    private String folderName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(BatchEngine.rootOf(uri),
                new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String name = cursor.getString(0);
                if (name != null && !name.isEmpty()) return name;
            }
        } catch (RuntimeException ignored) {
            // The provider can become unavailable after access was granted.
        }
        return DocumentsContract.getTreeDocumentId(uri);
    }

    private void pickFolder(int request) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        if (request == PICK_OUTPUT) intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        Uri current = request == PICK_INPUT ? input : output;
        if (current != null) intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, BatchEngine.rootOf(current));
        startActivityForResult(intent, request);
    }

    @Override protected void onActivityResult(int request, int code, Intent data) {
        super.onActivityResult(request, code, data);
        if ((request != PICK_INPUT && request != PICK_OUTPUT) || code != RESULT_OK ||
                data == null || data.getData() == null) return;
        Uri uri = data.getData();
        int needed = Intent.FLAG_GRANT_READ_URI_PERMISSION;
        if (request == PICK_OUTPUT) needed |= Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        try {
            getContentResolver().takePersistableUriPermission(uri, needed);
        } catch (SecurityException e) {
            new AlertDialog.Builder(this).setMessage("该位置未提供所需的文件夹权限，请选择其他位置。")
                    .setPositiveButton("关闭", null).show();
            return;
        }
        Uri previous;
        if (request == PICK_INPUT) {
            previous = input;
            input = uri;
            preferences.edit().putString("input", uri.toString()).apply();
            updateFolder(inputButton, "输入文件夹", uri);
            if (!uri.equals(previous)) engine.clearPreview();
        } else {
            previous = output;
            output = uri;
            preferences.edit().putString("output", uri.toString()).apply();
            updateFolder(outputButton, "输出文件夹", uri);
        }
        if (previous != null && !previous.equals(input) && !previous.equals(output)) {
            for (UriPermission permission : getContentResolver().getPersistedUriPermissions()) {
                if (permission.getUri().equals(previous)) {
                    int flags = (permission.isReadPermission() ? Intent.FLAG_GRANT_READ_URI_PERMISSION : 0) |
                            (permission.isWritePermission() ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION : 0);
                    try { getContentResolver().releasePersistableUriPermission(previous, flags); }
                    catch (SecurityException ignored) {}
                    break;
                }
            }
        }
        if (state != null) onState(state);
    }

    private void selectChroma(boolean use422) {
        chroma422 = use422;
        updateChroma();
        saveSettings();
    }

    private void updateChroma() {
        chroma420Button.setSelected(!chroma422);
        chroma422Button.setSelected(chroma422);
        skin(chroma420Button, !chroma422);
        skin(chroma422Button, chroma422);
    }

    private void updateScale() {
        for (int i = 0; i < scaleButtons.length; i++) {
            skin(scaleButtons[i], scale == i);
            scaleButtons[i].setSelected(scale == i);
        }
    }

    private int pref(String key, int fallback, int max) {
        return Math.min(max, Math.max(0, preferences.getInt(key, fallback)));
    }

    private int defaultDecodeThreads() {
        return Math.min(4, availableDecodeThreads);
    }

    private void updateDecodeThreadsVisibility() {
        manualDecodeThreads.setVisibility(useMaxDecodeThreads.isChecked() ? View.GONE : View.VISIBLE);
    }

    private void reset() {
        exposure.reset(EXPOSURE_ZERO);
        white.reset(123);
        knee.reset(30);
        headroom.reset(25);
        saturation.reset(100);
        quality.reset(32);
        scale = DEFAULT_SCALE_INDEX;
        decodeThreads.reset(defaultDecodeThreads() - 1);
        useMaxDecodeThreads.setChecked(false);
        chroma422 = false;
        updateChroma();
        updateScale();
        saveSettings();
    }

    private void saveSettings() {
        preferences.edit().putInt(EXPOSURE_PREF, exposure.value())
                .putInt("white", white.value()).putInt("knee", knee.value())
                .putInt("headroom", headroom.value()).putInt("saturation", saturation.value())
                .putInt("quality", quality.value()).putInt("scale", scale)
                .putBoolean("chroma422", chroma422).putInt("decodeThreads", decodeThreads.value())
                .putBoolean("maxDecodeThreads", useMaxDecodeThreads.isChecked()).apply();
    }

    private NativeConverter.Settings settings() {
        return new NativeConverter.Settings((exposure.value() - EXPOSURE_ZERO) / 10f, white.value() + 80,
                knee.value() + 10, (headroom.value() + 5) / 10f, saturation.value(),
                quality.value() + 60, 2 << scale, chroma422,
                useMaxDecodeThreads.isChecked() ? availableDecodeThreads : decodeThreads.value() + 1);
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private LinearLayout row() {
        LinearLayout view = new LinearLayout(this);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    private LinearLayout section(LinearLayout root, String name) {
        LinearLayout box = column();
        box.setPadding(dp(14), dp(14), dp(14), dp(14));
        box.setBackground(background(PANEL, 17, LINE));
        add(root, box, 15);
        add(box, text(name, 18, TEXT, true), 0);
        return box;
    }

    private void add(LinearLayout parent, View view, int gap) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(gap);
        parent.addView(view, params);
    }

    private void option(LinearLayout group, Button button, int gap) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
        params.setMarginStart(dp(gap));
        group.addView(button, params);
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private Button action(String title, Runnable operation) {
        Button view = new Button(this);
        view.setText(title);
        view.setTextSize(14);
        view.setAllCaps(false);
        view.setMinHeight(dp(46));
        view.setPadding(dp(12), dp(8), dp(12), dp(8));
        view.setStateListAnimator(null);
        view.setOnClickListener(button -> operation.run());
        skin(view, false);
        controls.add(view);
        return view;
    }

    private void skin(Button view, boolean selected) {
        int[] disabled = {-android.R.attr.state_enabled};
        view.setTextColor(new ColorStateList(
                new int[][]{disabled, new int[]{}},
                new int[]{MUTED, selected ? Color.WHITE : TEXT}));
        StateListDrawable fill = new StateListDrawable();
        fill.addState(disabled, background(DISABLED_FILL, 10, LINE));
        fill.addState(new int[]{}, background(selected ? ACCENT : BUTTON_FILL, 10,
                selected ? 0 : CONTROL_LINE));
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(selected ? 0x33ffffff : 0x1f176950),
                fill, background(Color.WHITE, 10, 0)));
    }

    private GradientDrawable background(int fill, int radius, int border) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(radius));
        if (border != 0) drawable.setStroke(dp(1), border);
        return drawable;
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
