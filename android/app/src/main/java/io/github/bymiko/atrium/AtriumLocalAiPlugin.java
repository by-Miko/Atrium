package io.github.bymiko.atrium;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Base64;
import androidx.activity.result.ActivityResult;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

@CapacitorPlugin(name = "AtriumLocalAi")
public class AtriumLocalAiPlugin extends Plugin {
    private static boolean nativeLoaded = false;
    private static String nativeLoadError = "";

    static {
        try {
            System.loadLibrary("atrium_llama");
            nativeLoaded = true;
        } catch (Throwable t) {
            nativeLoaded = false;
            nativeLoadError = t.toString();
        }
    }

    private native void nativeInit();
    private native void nativeAbort();
    private native void nativeFree();
    private native boolean nativeLoadModel(String path, int nCtx);
    private native String nativeGenerate(String prompt, float temp, int maxTokens);

    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService aiExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean isGenerating = new AtomicBoolean(false);
    private String loadedModelId = null;

    @Override
    public void load() {
        super.load();
        if (nativeLoaded) nativeInit();
    }

    public void onNativeToken(String token) {
        JSObject data = new JSObject();
        data.put("token", token);
        notifyListeners("token", data);
    }

    private boolean isAllowedHuggingFaceUri(String urlStr) {
        if (urlStr == null) return false;
        try {
            URI uri = new URI(urlStr.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || !scheme.equalsIgnoreCase("https")) return false;
            if (uri.getUserInfo() != null && !uri.getUserInfo().isEmpty()) return false;
            if (host == null) return false;
            String h = host.toLowerCase(Locale.ROOT);
            return h.equals("huggingface.co")
                || h.endsWith(".huggingface.co")
                || h.equals("hf.co")
                || h.endsWith(".hf.co");
        } catch (Exception e) {
            return false;
        }
    }

    private String sanitizeGgufFilename(String raw) {
        String base = (raw == null || raw.trim().isEmpty()) ? "model.gguf" : raw.trim();
        int slashIdx = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
        if (slashIdx >= 0 && slashIdx + 1 < base.length()) {
            base = base.substring(slashIdx + 1);
        }
        String safe = base.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safe.isEmpty() || safe.equals(".") || safe.equals("..")) {
            safe = "model.gguf";
        }
        if (!safe.toLowerCase(Locale.ROOT).endsWith(".gguf")) {
            safe = safe + ".gguf";
        }
        return safe;
    }

    private String queryDisplayName(Uri uri) {
        String name = null;
        if ("content".equalsIgnoreCase(uri.getScheme())) {
            try (Cursor cursor = getContext().getContentResolver().query(uri, null, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (idx >= 0) {
                        name = cursor.getString(idx);
                    }
                }
            } catch (Exception ignored) {}
        }
        if (name == null || name.trim().isEmpty()) {
            String lastSegment = uri.getLastPathSegment();
            name = (lastSegment != null && !lastSegment.trim().isEmpty()) ? lastSegment : "imported-model.gguf";
        }
        return name;
    }

    private boolean verifyGgufMagicHeader(File file) {
        if (file == null || !file.exists() || file.length() < 4) return false;
        try (FileInputStream fis = new FileInputStream(file)) {
            ByteBuffer magic = ByteBuffer.allocate(4);
            if (fis.getChannel().read(magic) != 4) return false;
            return (magic.get(0) & 0xFF) == 0x47
                && (magic.get(1) & 0xFF) == 0x47
                && (magic.get(2) & 0xFF) == 0x55
                && (magic.get(3) & 0xFF) == 0x46;
        } catch (Exception e) {
            return false;
        }
    }
    @PluginMethod
    public void getDeviceMemoryGb(PluginCall call) {
        ActivityManager am = (ActivityManager) getContext().getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo memInfo = new ActivityManager.MemoryInfo();
        double totalGb = 6.0;
        if (am != null) {
            am.getMemoryInfo(memInfo);
            totalGb = Math.round((memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)) * 10.0) / 10.0;
        }
        JSObject ret = new JSObject();
        ret.put("totalGb", totalGb);
        call.resolve(ret);
    }

    @PluginMethod
    public void downloadModel(PluginCall call) {
        String urlStr = call.getString("url", "");
        String rawFilename = call.getString("filename", "model.gguf");
        if (!isAllowedHuggingFaceUri(urlStr)) {
            JSObject err = new JSObject();
            err.put("ok", false);
            err.put("error", "Only HTTPS Hugging Face URLs (huggingface.co / hf.co) are allowed.");
            call.resolve(err);
            return;
        }
        final String finalFilename = sanitizeGgufFilename(rawFilename);

        ioExecutor.execute(() -> {
            File modelsDir = new File(getContext().getFilesDir(), "models");
            if (!modelsDir.exists()) modelsDir.mkdirs();
            File tempFile = new File(modelsDir, finalFilename + ".part");
            File targetFile = new File(modelsDir, finalFilename);
            HttpURLConnection conn = null;
            try {
                String currentUrl = urlStr.trim();
                int redirects = 0;
                while (true) {
                    if (!isAllowedHuggingFaceUri(currentUrl)) {
                        throw new Exception("Redirect target blocked by Hugging Face domain policy.");
                    }
                    URL url = new URL(currentUrl);
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(30000);
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestProperty("User-Agent", "Atrium-Android/1.6.1");
                    int code = conn.getResponseCode();
                    if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                        String location = conn.getHeaderField("Location");
                        conn.disconnect();
                        if (location == null || redirects++ >= 6) {
                            throw new Exception("Too many or invalid redirects from Hugging Face.");
                        }
                        currentUrl = new URL(url, location).toString();
                        continue;
                    }
                    if (code < 200 || code >= 300) {
                        throw new Exception("HTTP " + code);
                    }
                    break;
                }

                long totalBytes = conn.getContentLengthLong();
                long receivedBytes = 0;
                long lastEmit = 0;
                try (InputStream in = new BufferedInputStream(conn.getInputStream());
                     FileOutputStream out = new FileOutputStream(tempFile)) {
                    byte[] buffer = ByteBuffer.allocate(8192).array();
                    int len;
                    while ((len = in.read(buffer)) != -1) {
                        out.write(buffer, 0, len);
                        receivedBytes += len;
                        long now = System.currentTimeMillis();
                        if (now - lastEmit > 250) {
                            lastEmit = now;
                            JSObject prog = new JSObject();
                            prog.put("receivedBytes", receivedBytes);
                            if (totalBytes > 0) prog.put("totalBytes", totalBytes);
                            notifyListeners("downloadProgress", prog);
                        }
                    }
                }
                if (!verifyGgufMagicHeader(tempFile)) {
                    tempFile.delete();
                    throw new Exception("Invalid GGUF binary header (missing 0x47475546).");
                }
                if (targetFile.exists()) targetFile.delete();
                if (!tempFile.renameTo(targetFile)) {
                    throw new Exception("Failed to finalize GGUF file in app storage.");
                }
                JSObject ok = new JSObject();
                ok.put("ok", true);
                ok.put("filename", finalFilename);
                ok.put("path", targetFile.getAbsolutePath());
                ok.put("sizeBytes", targetFile.length());
                call.resolve(ok);
            } catch (Exception e) {
                if (tempFile.exists()) tempFile.delete();
                JSObject err = new JSObject();
                err.put("ok", false);
                err.put("error", e.getMessage());
                call.resolve(err);
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    @PluginMethod
    public void importLocalModel(PluginCall call) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(call, intent, "handleImportLocalModelResult");
    }

    @ActivityCallback
    private void handleImportLocalModelResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
            JSObject cancelled = new JSObject();
            cancelled.put("ok", false);
            cancelled.put("cancelled", true);
            call.resolve(cancelled);
            return;
        }

        final Uri sourceUri = result.getData().getData();
        final String displayName = queryDisplayName(sourceUri);
        final String finalFilename = sanitizeGgufFilename(displayName);

        ioExecutor.execute(() -> {
            File modelsDir = new File(getContext().getFilesDir(), "models");
            if (!modelsDir.exists()) modelsDir.mkdirs();
            File tempFile = new File(modelsDir, finalFilename + ".part");
            File targetFile = new File(modelsDir, finalFilename);

            try {
                ContentResolver resolver = getContext().getContentResolver();
                long copiedBytes = 0;
                long lastEmit = 0;
                try (InputStream rawIn = resolver.openInputStream(sourceUri);
                     BufferedInputStream in = rawIn != null ? new BufferedInputStream(rawIn) : null;
                     FileOutputStream out = new FileOutputStream(tempFile)) {
                    if (in == null) {
                        throw new Exception("Unable to open input stream for selected file.");
                    }
                    byte[] buffer = ByteBuffer.allocate(8192).array();
                    int len;
                    while ((len = in.read(buffer)) != -1) {
                        out.write(buffer, 0, len);
                        copiedBytes += len;
                        long now = System.currentTimeMillis();
                        if (now - lastEmit > 250) {
                            lastEmit = now;
                            JSObject prog = new JSObject();
                            prog.put("receivedBytes", copiedBytes);
                            notifyListeners("downloadProgress", prog);
                        }
                    }
                }

                if (!verifyGgufMagicHeader(tempFile)) {
                    tempFile.delete();
                    throw new Exception("Invalid GGUF binary: missing 4-byte GGUF magic header (0x47475546).");
                }

                if (targetFile.exists()) targetFile.delete();
                if (!tempFile.renameTo(targetFile)) {
                    throw new Exception("Failed to finalize imported GGUF file.");
                }

                String cleanName = finalFilename.replaceAll("(?i)\\.gguf$", "");
                String cleanId = "local-" + cleanName.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]+", "-");

                JSObject ok = new JSObject();
                ok.put("ok", true);
                ok.put("id", cleanId);
                ok.put("name", cleanName);
                ok.put("filename", finalFilename);
                ok.put("path", targetFile.getAbsolutePath());
                ok.put("sizeBytes", targetFile.length());
                call.resolve(ok);
            } catch (Exception e) {
                if (tempFile.exists()) tempFile.delete();
                JSObject err = new JSObject();
                err.put("ok", false);
                err.put("error", e.getMessage());
                call.resolve(err);
            }
        });
    }
    @PluginMethod
    public void exportCharacterCard(PluginCall call) {
        String rawFilename = call.getString("filename", "character.png");
        String base64Data = call.getString("base64Data", "");
        if (base64Data == null || base64Data.isEmpty()) {
            JSObject err = new JSObject();
            err.put("ok", false);
            err.put("error", "Empty PNG payload.");
            call.resolve(err);
            return;
        }
        String cleanBase64 = base64Data;
        int commaIdx = cleanBase64.indexOf(',');
        if (commaIdx >= 0) {
            cleanBase64 = cleanBase64.substring(commaIdx + 1);
        }

        String safeName = rawFilename.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (!safeName.toLowerCase(Locale.ROOT).endsWith(".png")) {
            safeName = safeName + ".png";
        }
        final String finalName = safeName;
        final String payload = cleanBase64;

        ioExecutor.execute(() -> {
            try {
                byte[] bytes = Base64.decode(payload, Base64.DEFAULT);
                String savedLocation;

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Downloads.DISPLAY_NAME, finalName);
                    values.put(MediaStore.Downloads.MIME_TYPE, "image/png");
                    values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Atrium");
                    values.put(MediaStore.Downloads.IS_PENDING, 1);

                    ContentResolver resolver = getContext().getContentResolver();
                    Uri itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (itemUri == null) {
                        throw new Exception("Failed to create MediaStore entry in Downloads/Atrium.");
                    }
                    try (OutputStream out = resolver.openOutputStream(itemUri)) {
                        if (out == null) throw new Exception("Failed to open Downloads output stream.");
                        out.write(bytes);
                    }
                    values.clear();
                    values.put(MediaStore.Downloads.IS_PENDING, 0);
                    resolver.update(itemUri, values, null, null);
                    savedLocation = "Downloads/Atrium/" + finalName;
                } else {
                    File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    File atriumDir = new File(downloadsDir, "Atrium");
                    if (!atriumDir.exists()) atriumDir.mkdirs();
                    File outFile = new File(atriumDir, finalName);
                    try (FileOutputStream out = new FileOutputStream(outFile)) {
                        out.write(bytes);
                    }
                    savedLocation = outFile.getAbsolutePath();
                }

                JSObject ok = new JSObject();
                ok.put("ok", true);
                ok.put("filename", finalName);
                ok.put("location", savedLocation);
                call.resolve(ok);
            } catch (Exception e) {
                JSObject err = new JSObject();
                err.put("ok", false);
                err.put("error", e.getMessage());
                call.resolve(err);
            }
        });
    }

    @PluginMethod
    public void abortGeneration(PluginCall call) {
        if (nativeLoaded) {
            nativeAbort();
        }
        JSObject ok = new JSObject();
        ok.put("ok", true);
        call.resolve(ok);
    }

    @PluginMethod
    public void loadModel(PluginCall call) {
        String id = call.getString("id", "");
        String rawFilename = call.getString("filename", "");
        int ctx = call.getInt("contextLength", 2048);
        String safeFilename = sanitizeGgufFilename(rawFilename);
        File modelFile = new File(new File(getContext().getFilesDir(), "models"), safeFilename);

        if (rawFilename.trim().isEmpty() || !modelFile.exists() || !verifyGgufMagicHeader(modelFile)) {
            JSObject err = new JSObject();
            err.put("ok", false);
            err.put("error", "Valid GGUF model file not found in app storage.");
            call.resolve(err);
            return;
        }
        if (!nativeLoaded) {
            JSObject err = new JSObject();
            err.put("ok", false);
            err.put("error", "Native llama.cpp unavailable: " + nativeLoadError);
            call.resolve(err);
            return;
        }
        if (nativeLoaded) nativeAbort();

        aiExecutor.execute(() -> {
            if (!nativeLoadModel(modelFile.getAbsolutePath(), ctx)) {
                JSObject err = new JSObject();
                err.put("ok", false);
                err.put("error", "Failed to load GGUF in RAM.");
                call.resolve(err);
                return;
            }
            loadedModelId = id;
            long sizeMb = (modelFile.length() / (1024 * 1024)) + 350;
            JSObject ok = new JSObject();
            ok.put("ok", true);
            ok.put("estimatedRamMb", sizeMb);
            call.resolve(ok);
        });
    }

    @PluginMethod
    public void unloadModel(PluginCall call) {
        if (nativeLoaded) {
            nativeAbort();
        }
        loadedModelId = null;
        aiExecutor.execute(() -> {
            if (nativeLoaded) {
                nativeFree();
            }
            System.gc();
            JSObject ok = new JSObject();
            ok.put("ok", true);
            call.resolve(ok);
        });
    }

    @PluginMethod
    public void deleteModel(PluginCall call) {
        String id = call.getString("id", "");
        String rawFilename = call.getString("filename", "");
        String safeFilename = sanitizeGgufFilename(rawFilename);
        boolean wasLoaded = id.equals(loadedModelId);
        if (wasLoaded) {
            if (nativeLoaded) nativeAbort();
            loadedModelId = null;
        }
        aiExecutor.execute(() -> {
            if (wasLoaded && nativeLoaded) {
                nativeFree();
            }
            File modelFile = new File(new File(getContext().getFilesDir(), "models"), safeFilename);
            boolean deleted = !modelFile.exists() || modelFile.delete();
            JSObject ok = new JSObject();
            ok.put("ok", deleted);
            call.resolve(ok);
        });
    }

    @PluginMethod
    public void generateChat(PluginCall call) {
        if (!nativeLoaded || loadedModelId == null || loadedModelId.isEmpty()) {
            JSObject err = new JSObject();
            err.put("error", "No GGUF model loaded in RAM.");
            call.resolve(err);
            return;
        }
        JSArray messages = call.getArray("messages");
        float temp = call.getFloat("temperature", 0.75f);
        int maxTokens = call.getInt("maxTokens", 512);
        StringBuilder prompt = new StringBuilder();
        if (messages != null) {
            for (int i = 0; i < messages.length(); i++) {
                try {
                    JSONObject m = messages.getJSONObject(i);
                    String role = m.optString("role", "user");
                    String content = m.optString("content", "");
                    prompt.append("<|im_start|>").append(role).append("\n").append(content).append("<|im_end|>\n");
                } catch (Exception ignored) {}
            }
        }
        prompt.append("<|im_start|>assistant\n");
        final String finalPrompt = prompt.toString();

        aiExecutor.execute(() -> {
            isGenerating.set(true);
            try {
                String reply = nativeGenerate(finalPrompt, temp, maxTokens);
                JSObject res = new JSObject();
                res.put("text", reply);
                call.resolve(res);
            } finally {
                isGenerating.set(false);
            }
        });
    }
}
