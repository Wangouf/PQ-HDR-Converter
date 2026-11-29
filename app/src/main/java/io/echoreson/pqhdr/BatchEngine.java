package io.echoreson.pqhdr;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ColorSpace;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class BatchEngine {
    private static final BatchEngine INSTANCE = new BatchEngine();
    static BatchEngine get() { return INSTANCE; }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Set<Listener> listeners = new LinkedHashSet<>();
    private State state = new State(false, false, 0, 0, "选择输入和输出文件夹", null, Collections.emptyList());
    private volatile boolean stop;

    static final class FolderFile {
        final String name;
        final Uri uri;

        FolderFile(String name, Uri uri) {
            this.name = name;
            this.uri = uri;
        }
    }

    static final class State {
        final boolean busy, previewing;
        final int done, total;
        final String message;
        final Bitmap preview;
        final List<String> errors;

        State(boolean busy, boolean previewing, int done, int total, String message, Bitmap preview,
              List<String> errors) {
            this.busy = busy;
            this.previewing = previewing;
            this.done = done;
            this.total = total;
            this.message = message;
            this.preview = preview;
            this.errors = errors;
        }
    }

    interface Listener { void onState(State state); }

    void attach(Listener value) {
        listeners.add(value);
        value.onState(state);
    }

    void detach(Listener value) {
        listeners.remove(value);
    }

    void clearPreview() {
        if (!state.busy) {
            set(new State(false, false, 0, 0, "已更新输入文件夹", null, Collections.emptyList()));
        }
    }

    boolean isBusy() { return state.busy; }
    boolean isStopping() { return state.busy && !state.previewing && stop; }

    void cancel() {
        if (!state.busy || state.previewing || stop) return;
        stop = true;
        set(state);
    }

    void reportStartFailure(RuntimeException failure) {
        if (!state.busy) {
            set(new State(false, false, 0, 0, "无法启动后台转换", state.preview,
                    Collections.singletonList(message(failure))));
        }
    }

    private void set(State value) {
        state = value;
        for (Listener listener : new ArrayList<>(listeners)) listener.onState(value);
    }

    private void post(State value) { ui.post(() -> set(value)); }

    void start(Context application, Uri input, Uri output, NativeConverter.Settings settings) {
        if (state.busy) return;
        stop = false;
        set(new State(true, false, 0, 0, "正在读取文件夹…", state.preview, Collections.emptyList()));
        final Bitmap preview = state.preview;
        worker.execute(() -> runBatch(application.getApplicationContext(), input, output, settings, preview));
    }

    void preview(Context application, Uri input, NativeConverter.Settings settings) {
        if (state.busy) return;
        stop = false;
        final Bitmap previous = state.preview;
        set(new State(true, true, 0, 0, "正在生成 SDR 预览…", previous, Collections.emptyList()));
        worker.execute(() -> {
            File cached = null, rendered = null;
            try {
                Context context = application.getApplicationContext();
                List<FolderFile> images = inputImages(context.getContentResolver(), input);
                if (images.isEmpty()) throw new IOException("输入文件夹中没有 HIF 照片");
                FolderFile image = images.get(0);
                cached = File.createTempFile("input-", ".tmp", context.getCacheDir());
                rendered = File.createTempFile("preview-", ".jpg", context.getCacheDir());
                cacheInput(context.getContentResolver(), image.uri, cached);
                NativeConverter.render(cached, rendered, true, settings);
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.DISPLAY_P3);
                Bitmap bitmap = BitmapFactory.decodeFile(rendered.getPath(), options);
                if (bitmap == null) throw new IOException("无法显示预览");
                post(new State(false, false, 0, 0, "SDR 预览 · " + image.name, bitmap, Collections.emptyList()));
            } catch (Exception | LinkageError e) {
                post(new State(false, false, 0, 0, "预览失败", previous, Collections.singletonList(message(e))));
            } finally {
                deleteCached(cached);
                deleteCached(rendered);
            }
        });
    }

    private void runBatch(Context context, Uri input, Uri output,
                          NativeConverter.Settings settings, Bitmap preview) {
        final long started = SystemClock.elapsedRealtime();
        ContentResolver resolver = context.getContentResolver();
        ArrayList<String> errors = new ArrayList<>();
        int done = 0, success = 0, total = 0;
        try {
            List<FolderFile> images = inputImages(resolver, input);
            total = images.size();
            if (total == 0) throw new IOException("输入文件夹中没有 HIF 照片");
            Set<String> existingNames = new HashSet<>();
            for (FolderFile file : list(resolver, output, true)) {
                existingNames.add(normalized(file.name));
            }
            Uri destinationFolder = rootOf(output);
            for (FolderFile image : images) {
                if (stop) break;
                post(new State(true, false, done, total,
                        "正在转换 " + image.name,
                        preview, new ArrayList<>(errors)));
                try {
                    String filename = uniqueName(image.name, existingNames);
                    renderAndSave(context, image.uri, destinationFolder, settings, filename);
                    existingNames.add(normalized(filename));
                    success++;
                } catch (Exception | LinkageError e) {
                    errors.add(image.name + " · " + message(e));
                }
                done++;
            }
        } catch (Exception e) {
            errors.add(message(e));
        }
        boolean cancelled = stop && done < total;
        String result = cancelled ? "已停止" : done == 0 && !errors.isEmpty() ? "未开始转换" : "转换完成";
        if (total > 0) {
            result += " · 成功 " + success + " 张";
            if (done > success) result += "，失败 " + (done - success) + " 张";
            if (cancelled) result += "，剩余 " + (total - done) + " 张";
            if (done > 0) {
                double seconds = (SystemClock.elapsedRealtime() - started) / 1000.0;
                result += String.format(Locale.US, "\n用时 %.1f 秒", seconds);
            }
        }
        post(new State(false, false, done, total, result, preview, new ArrayList<>(errors)));
    }

    private void renderAndSave(Context context, Uri source, Uri folder,
                               NativeConverter.Settings settings, String name) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        File input = null, output = null;
        Uri document = null;
        try {
            input = File.createTempFile("input-", ".tmp", context.getCacheDir());
            output = File.createTempFile("converted-", ".tmp", context.getCacheDir());
            cacheInput(resolver, source, input);
            NativeConverter.render(input, output, false, settings);
            document = DocumentsContract.createDocument(resolver, folder, "image/jpeg", name);
            if (document == null) throw new IOException("无法在输出文件夹中创建照片");
            try (InputStream in = new FileInputStream(output);
                 OutputStream out = resolver.openOutputStream(document, "w")) {
                if (out == null) throw new IOException("输出文件无法写入");
                copy(in, out);
            }
            document = null;
        } finally {
            if (document != null) {
                try { DocumentsContract.deleteDocument(resolver, document); } catch (Exception ignored) {}
            }
            deleteCached(input);
            deleteCached(output);
        }
    }

    private static List<FolderFile> inputImages(ContentResolver resolver, Uri folder) throws IOException {
        ArrayList<FolderFile> images = new ArrayList<>();
        for (FolderFile file : list(resolver, folder, false)) {
            String name = normalized(file.name);
            if (name.endsWith(".hif") || name.endsWith(".hiff") ||
                    name.endsWith(".heif") || (name.endsWith(".heic") && !name.contains("_ultrahdr"))) {
                images.add(file);
            }
        }
        images.sort(Comparator.comparing(file -> normalized(file.name)));
        return images;
    }

    private static List<FolderFile> list(ContentResolver resolver, Uri folder, boolean includeDirectories)
            throws IOException {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(folder,
                DocumentsContract.getTreeDocumentId(folder));
        String[] columns = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE};
        ArrayList<FolderFile> files = new ArrayList<>();
        try (Cursor cursor = resolver.query(children, columns, null, null, null)) {
            if (cursor == null) throw new IOException("无法读取文件夹，请重新选择");
            while (cursor.moveToNext()) {
                String id = cursor.getString(0);
                String name = cursor.getString(1);
                if (id != null && name != null && (includeDirectories ||
                        !Document.MIME_TYPE_DIR.equals(cursor.getString(2)))) {
                    files.add(new FolderFile(name, DocumentsContract.buildDocumentUriUsingTree(folder, id)));
                }
            }
        }
        return files;
    }

    static Uri rootOf(Uri folder) {
        return DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder));
    }

    private static void cacheInput(ContentResolver resolver, Uri source, File destination) throws IOException {
        try (InputStream input = resolver.openInputStream(source);
             OutputStream output = new FileOutputStream(destination)) {
            if (input == null) throw new IOException("无法读取原始照片");
            copy(input, output);
        }
    }

    private static void copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[65536];
        int size;
        while ((size = input.read(buffer)) != -1) output.write(buffer, 0, size);
    }

    private static String uniqueName(String input, Set<String> existing) {
        String name = input.substring(0, input.lastIndexOf('.')) + "_UltraHDR";
        String candidate = name + ".jpg";
        int suffix = 2;
        while (existing.contains(normalized(candidate))) candidate = name + "_" + suffix++ + ".jpg";
        return candidate;
    }

    private static String normalized(String value) { return value.toLowerCase(Locale.ROOT); }

    private static String message(Throwable error) {
        String value = error.getMessage();
        return value == null || value.trim().isEmpty() ? error.getClass().getSimpleName() : value;
    }

    private static void deleteCached(File file) {
        if (file != null) file.delete();
    }
}
