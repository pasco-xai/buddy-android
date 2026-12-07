package app.buddy.assistant;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Direct in-app client for any OpenAI-compatible endpoint (baseUrl, apiKey, model).
 * Supports multi-turn chat, SSE streaming with non-streaming JSON fallback, multimodal base64 images,
 * model discovery (/models), and connection testing without requiring Buddy's Linux proot container.
 */
final class OpenAiCompatClient {
    private static final String TAG = "OpenAiCompatClient";
    private static final int CONNECT_TIMEOUT_MS = 20_000;
    private static final int READ_TIMEOUT_MS = 120_000;
    private static final int MAX_IMAGE_SIDE = 1536;
    private static final int MAX_TEXT_FILE_BYTES = 256 * 1024;
    static final String REF_PREFIX = "@compat/";

    static final String[][] PRESETS = {
            {"Custom", "", ""},
            {"OpenAI", "https://api.openai.com/v1", "gpt-4o"},
            {"OpenRouter", "https://openrouter.ai/api/v1", "openai/gpt-4o-mini"},
            {"Groq", "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile"},
            {"Google AI Studio", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.5-flash"},
            {"DeepSeek", "https://api.deepseek.com", "deepseek-chat"},
            {"Mistral", "https://api.mistral.ai/v1", "mistral-large-latest"},
            {"xAI", "https://api.x.ai/v1", "grok-3-mini"},
            {"Ollama", "http://localhost:11434/v1", "llama3.2"},
            {"LM Studio", "http://localhost:1234/v1", ""},
            {"llama.cpp", "http://localhost:8080/v1", ""},
    };

    static final class Endpoint {
        String id;
        String name;
        String baseUrl;
        String model;
        final List<String> fetchedModels = new ArrayList<>();

        Endpoint(String id, String name, String baseUrl, String model) {
            this.id = id;
            this.name = name;
            this.baseUrl = baseUrl;
            this.model = model;
        }
    }

    interface ChatCallback {
        void onDelta(String delta, String modelUsed);
        void onComplete(String fullText, String modelUsed);
        void onError(String message);
    }

    interface ModelsCallback {
        void onResult(List<String> models, String error);
    }

    interface TestCallback {
        void onResult(boolean ok, String message);
    }

    private static final class ActiveCall {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        volatile HttpURLConnection conn;
        volatile Thread thread;

        void abort() {
            cancelled.set(true);
            HttpURLConnection c = conn;
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Exception ignored) {
                }
            }
            Thread t = thread;
            if (t != null) t.interrupt();
        }
    }

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final Map<String, ActiveCall> activeCalls = new ConcurrentHashMap<>();

    private OpenAiCompatClient() {
    }

    static String secretName(String id) {
        return "openai_compat_key_" + id;
    }

    static synchronized List<Endpoint> all(Context c) {
        List<Endpoint> out = new ArrayList<>();
        if (c == null) return out;
        try {
            JSONArray arr = new JSONArray(Prefs.openAiCompatConfigs(c));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id");
                String url = o.optString("baseUrl");
                String model = o.optString("model");
                if (id.isEmpty() || url.isEmpty()) continue;
                Endpoint ep = new Endpoint(id, o.optString("name", hostLabel(url)), url, model);
                JSONArray ms = o.optJSONArray("models");
                if (ms != null) {
                    for (int j = 0; j < ms.length(); j++) {
                        String m = ms.optString(j);
                        if (!m.isEmpty()) ep.fetchedModels.add(m);
                    }
                }
                out.add(ep);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed reading OpenAI-compat configs", e);
        }
        return out;
    }

    static synchronized Endpoint find(Context c, String id) {
        if (c == null || id == null || id.isEmpty()) return null;
        for (Endpoint ep : all(c)) {
            if (ep.id.equals(id)) return ep;
        }
        return null;
    }

    static synchronized Endpoint active(Context c) {
        if (c == null) return null;
        List<Endpoint> list = all(c);
        if (list.isEmpty()) return null;
        String activeId = Prefs.openAiCompatActive(c);
        for (Endpoint ep : list) {
            if (ep.id.equals(activeId)) return ep;
        }
        return list.get(0);
    }

    static synchronized boolean hasConfigured(Context c) {
        Endpoint ep = active(c);
        return ep != null && !ep.baseUrl.isEmpty() && !ep.model.isEmpty();
    }

    static String activeDisplayName() {
        Endpoint ep = active(BuddyApp.context());
        return ep == null || ep.name.isEmpty() ? "OpenAI API" : ep.name;
    }

    static synchronized String newId(Context c, String nameOrHost) {
        String base = nameOrHost == null ? "endpoint"
                : nameOrHost.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        if (base.isEmpty()) base = "endpoint";
        if (base.length() > 24) base = base.substring(0, 24);
        String id = base;
        for (int n = 2; find(c, id) != null; n++) id = base + "-" + n;
        return id;
    }

    static synchronized void save(Context c, Endpoint ep, String newKey, boolean makeActive) throws Exception {
        if (ep.id == null || ep.id.isEmpty()) ep.id = newId(c, ep.name.isEmpty() ? hostLabel(ep.baseUrl) : ep.name);
        if (ep.name == null || ep.name.trim().isEmpty()) ep.name = hostLabel(ep.baseUrl);
        if (newKey != null) {
            String trimmed = newKey.trim();
            if (trimmed.isEmpty()) Secrets.remove(c, secretName(ep.id));
            else Secrets.put(c, secretName(ep.id), trimmed);
        }
        List<Endpoint> list = all(c);
        boolean replaced = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id.equals(ep.id)) {
                list.set(i, ep);
                replaced = true;
                break;
            }
        }
        if (!replaced) list.add(ep);
        writeAll(c, list);
        if (makeActive || Prefs.openAiCompatActive(c).isEmpty()) {
            Prefs.setOpenAiCompatActive(c, ep.id);
        }
    }

    static synchronized void remove(Context c, String id) {
        List<Endpoint> list = all(c);
        list.removeIf(ep -> ep.id.equals(id));
        Secrets.remove(c, secretName(id));
        writeAll(c, list);
        if (id.equals(Prefs.openAiCompatActive(c))) {
            Prefs.setOpenAiCompatActive(c, list.isEmpty() ? "" : list.get(0).id);
        }
    }

    static synchronized void setActive(Context c, String id) {
        Prefs.setOpenAiCompatActive(c, id);
    }

    static String getKey(Context c, String id) {
        if (c == null || id == null || id.isEmpty()) return "";
        String k = Secrets.get(c, secretName(id));
        return k == null ? "" : k;
    }

    private static void writeAll(Context c, List<Endpoint> list) {
        try {
            JSONArray arr = new JSONArray();
            for (Endpoint ep : list) {
                JSONObject o = new JSONObject();
                o.put("id", ep.id);
                o.put("name", ep.name);
                o.put("baseUrl", ep.baseUrl);
                o.put("model", ep.model);
                o.put("models", new JSONArray(ep.fetchedModels));
                arr.put(o);
            }
            Prefs.setOpenAiCompatConfigs(c, arr.toString());
        } catch (Exception e) {
            Log.e(TAG, "Failed writing OpenAI-compat configs", e);
        }
    }

    static String hostLabel(String url) {
        if (url == null || url.trim().isEmpty()) return "OpenAI API";
        String h = Uri.parse(url.trim()).getHost();
        if (h == null || h.isEmpty()) return "OpenAI API";
        h = h.replaceFirst("^api\\.", "").replaceFirst("\\.[^.]+$", "");
        if (h.isEmpty()) return "OpenAI API";
        return Character.toUpperCase(h.charAt(0)) + h.substring(1);
    }

    static boolean isUrlValid(String raw) {
        if (raw == null) return false;
        String u = raw.trim();
        if (!(u.startsWith("https://") || u.startsWith("http://"))) return false;
        String host = Uri.parse(u).getHost();
        return host != null && !host.trim().isEmpty();
    }

    static boolean needsKeyForUrl(String raw) {
        return raw != null && !Providers.isLocal(raw.trim());
    }

    static String normalizeBaseUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    static String chatCompletionsUrl(String baseUrl) {
        String s = normalizeBaseUrl(baseUrl);
        if (s.endsWith("/chat/completions")) return s;
        return s + "/chat/completions";
    }

    static String modelsUrl(String baseUrl) {
        String s = normalizeBaseUrl(baseUrl);
        if (s.endsWith("/chat/completions")) {
            s = s.substring(0, s.length() - "/chat/completions".length());
        }
        return s + "/models";
    }

    static String ref(String endpointId, String modelId) {
        return REF_PREFIX + endpointId + "/" + modelId;
    }

    static Endpoint resolveEndpoint(Context c, String modelSpec) {
        if (modelSpec != null && modelSpec.startsWith(REF_PREFIX)) {
            String rest = modelSpec.substring(REF_PREFIX.length());
            int slash = rest.indexOf('/');
            String id = slash >= 0 ? rest.substring(0, slash) : rest;
            Endpoint found = find(c, id);
            if (found != null) return found;
        }
        return active(c);
    }

    static String resolveModelName(Context c, String modelSpec) {
        if (modelSpec != null && modelSpec.startsWith(REF_PREFIX)) {
            String rest = modelSpec.substring(REF_PREFIX.length());
            int slash = rest.indexOf('/');
            if (slash >= 0) {
                String m = rest.substring(slash + 1).trim();
                if (!m.isEmpty()) return m;
            }
        } else if (modelSpec != null && !modelSpec.trim().isEmpty()) {
            return modelSpec.trim();
        }
        Endpoint ep = resolveEndpoint(c, modelSpec);
        return ep == null ? "" : ep.model;
    }

    static void cancel(String sessionId) {
        if (sessionId == null) return;
        ActiveCall call = activeCalls.remove(sessionId);
        if (call != null) call.abort();
    }

    static void send(
            Context context,
            String sessionId,
            List<Sessions.Msg> history,
            String prompt,
            List<String> files,
            String modelSpec,
            ChatCallback callback
    ) {
        final Context app = context.getApplicationContext();
        final Endpoint ep = resolveEndpoint(app, modelSpec);
        if (ep == null || ep.baseUrl.trim().isEmpty()) {
            main.post(() -> callback.onError(app.getString(R.string.openai_compat_not_configured)));
            return;
        }
        final String model = resolveModelName(app, modelSpec);
        if (model.isEmpty()) {
            main.post(() -> callback.onError(app.getString(R.string.openai_compat_need_model)));
            return;
        }
        final String apiKey = getKey(app, ep.id);
        final String endpointUrl = chatCompletionsUrl(ep.baseUrl);
        final List<Sessions.Msg> historySnapshot = new ArrayList<>(history);
        final List<String> fileSnapshot = files == null ? new ArrayList<>() : new ArrayList<>(files);

        cancel(sessionId);
        final ActiveCall call = new ActiveCall();
        activeCalls.put(sessionId, call);

        Thread t = new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                JSONObject body = new JSONObject();
                body.put("model", model);
                body.put("stream", true);
                JSONArray msgs = buildMessagesArray(app, historySnapshot, prompt, fileSnapshot);
                body.put("messages", msgs);

                if (call.cancelled.get()) return;
                conn = (HttpURLConnection) new URL(endpointUrl).openConnection();
                call.conn = conn;
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setRequestProperty("Accept", "text/event-stream, application/json");
                if (!apiKey.isEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer " + apiKey);
                }

                byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(payload.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(payload);
                }

                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    String errBody = readStream(conn.getErrorStream(), 64 * 1024);
                    String parsed = Relay.errorText(errBody);
                    String msg = "HTTP " + code + (parsed.isEmpty()
                            ? (errBody.trim().isEmpty() ? "" : ": " + trimText(errBody.trim(), 280))
                            : ": " + parsed);
                    String safeMsg = Relay.hideKey(msg, apiKey);
                    if (!call.cancelled.get()) main.post(() -> callback.onError(safeMsg));
                    return;
                }

                String ctype = String.valueOf(conn.getContentType()).toLowerCase(Locale.ROOT);
                StringBuilder fullText = new StringBuilder();
                String actualModel = model;

                if (ctype.contains("application/json")) {
                    String jsonRaw = readStream(conn.getInputStream(), 2 * 1024 * 1024);
                    JSONObject resp = new JSONObject(jsonRaw);
                    String m = resp.optString("model", "");
                    if (!m.isEmpty()) actualModel = m;
                    String content = extractFullContent(resp);
                    if (!content.isEmpty()) fullText.append(content);
                } else {
                    try (BufferedReader reader = new BufferedReader(
                            new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        StringBuilder nonSseFallback = new StringBuilder();
                        while (!call.cancelled.get() && (line = reader.readLine()) != null) {
                            String trimmed = line.trim();
                            if (trimmed.isEmpty()) continue;
                            if (trimmed.startsWith("data:")) {
                                String data = trimmed.substring(5).trim();
                                if ("[DONE]".equals(data)) break;
                                try {
                                    JSONObject chunk = new JSONObject(data);
                                    String m = chunk.optString("model", "");
                                    if (!m.isEmpty()) actualModel = m;
                                    String delta = extractDeltaContent(chunk);
                                    if (!delta.isEmpty()) {
                                        fullText.append(delta);
                                        final String outModel = actualModel;
                                        main.post(() -> {
                                            if (!call.cancelled.get()) callback.onDelta(delta, outModel);
                                        });
                                    }
                                } catch (Exception parseEx) {
                                    Log.d(TAG, "Ignoring unparseable SSE chunk", parseEx);
                                }
                            } else if (fullText.length() == 0) {
                                nonSseFallback.append(line).append('\n');
                            }
                        }
                        if (fullText.length() == 0 && nonSseFallback.length() > 0) {
                            try {
                                JSONObject resp = new JSONObject(nonSseFallback.toString().trim());
                                String m = resp.optString("model", "");
                                if (!m.isEmpty()) actualModel = m;
                                fullText.append(extractFullContent(resp));
                            } catch (Exception ignored) {
                            }
                        }
                    }
                }

                if (call.cancelled.get()) return;
                final String finalReply = fullText.toString();
                final String finalModel = actualModel;
                if (finalReply.trim().isEmpty()) {
                    main.post(() -> callback.onError("Endpoint returned an empty response."));
                } else {
                    main.post(() -> callback.onComplete(finalReply, finalModel));
                }
            } catch (Exception e) {
                if (!call.cancelled.get()) {
                    String safe = Relay.hideKey(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), apiKey);
                    main.post(() -> callback.onError(safe));
                }
            } finally {
                if (conn != null) conn.disconnect();
                activeCalls.remove(sessionId, call);
            }
        }, "openai-compat-" + sessionId);
        call.thread = t;
        t.start();
    }

    static void fetchModels(String baseUrl, String apiKey, ModelsCallback cb) {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(modelsUrl(baseUrl)).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(15_000);
                conn.setReadTimeout(20_000);
                if (apiKey != null && !apiKey.trim().isEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer " + apiKey.trim());
                }
                int code = conn.getResponseCode();
                InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
                String body = readStream(in, 2 * 1024 * 1024);
                if (code < 200 || code >= 300) {
                    String parsed = Relay.errorText(body);
                    String err = Relay.hideKey("HTTP " + code + (parsed.isEmpty() ? "" : ": " + parsed), apiKey);
                    main.post(() -> cb.onResult(new ArrayList<>(), err));
                    return;
                }
                List<String> ids = parseModelIds(body);
                main.post(() -> cb.onResult(ids, null));
            } catch (Exception e) {
                String safe = Relay.hideKey(String.valueOf(e.getMessage()), apiKey);
                main.post(() -> cb.onResult(new ArrayList<>(), safe));
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "openai-compat-models").start();
    }

    static void testConnection(String baseUrl, String apiKey, String model, TestCallback cb) {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                JSONObject req = new JSONObject();
                req.put("model", model);
                req.put("max_tokens", 8);
                req.put("stream", false);
                req.put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "Hi")));

                conn = (HttpURLConnection) new URL(chatCompletionsUrl(baseUrl)).openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(15_000);
                conn.setReadTimeout(30_000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                if (apiKey != null && !apiKey.trim().isEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer " + apiKey.trim());
                }
                byte[] bytes = req.toString().getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
                int code = conn.getResponseCode();
                InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
                String body = readStream(in, 64 * 1024);
                if (code >= 200 && code < 300) {
                    String used = model;
                    try {
                        String m = new JSONObject(body).optString("model", "");
                        if (!m.isEmpty()) used = m;
                    } catch (Exception ignored) {
                    }
                    final String mUsed = used;
                    main.post(() -> cb.onResult(true, mUsed));
                } else {
                    String parsed = Relay.errorText(body);
                    String err = Relay.hideKey("HTTP " + code + (parsed.isEmpty()
                            ? (body.trim().isEmpty() ? "" : ": " + trimText(body.trim(), 220))
                            : ": " + parsed), apiKey);
                    main.post(() -> cb.onResult(false, err));
                }
            } catch (Exception e) {
                String safe = Relay.hideKey(String.valueOf(e.getMessage()), apiKey);
                main.post(() -> cb.onResult(false, safe));
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "openai-compat-test").start();
    }

    private static List<String> parseModelIds(String body) {
        List<String> out = new ArrayList<>();
        try {
            String t = body.trim();
            JSONArray arr;
            if (t.startsWith("[")) arr = new JSONArray(t);
            else {
                JSONObject o = new JSONObject(t);
                arr = o.optJSONArray("data");
                if (arr == null) arr = o.optJSONArray("models");
            }
            if (arr != null) {
                for (int i = 0; i < arr.length() && out.size() < 200; i++) {
                    JSONObject item = arr.optJSONObject(i);
                    String id = item != null ? item.optString("id", "") : arr.optString(i, "");
                    if (!id.isEmpty() && !out.contains(id)) out.add(id);
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static String extractDeltaContent(JSONObject chunk) {
        JSONArray choices = chunk.optJSONArray("choices");
        if (choices == null || choices.length() == 0) return "";
        JSONObject c0 = choices.optJSONObject(0);
        if (c0 == null) return "";
        JSONObject delta = c0.optJSONObject("delta");
        if (delta != null) {
            String text = extractTextField(delta.opt("content"));
            if (!text.isEmpty()) return text;
        }
        JSONObject message = c0.optJSONObject("message");
        if (message != null) {
            String text = extractTextField(message.opt("content"));
            if (!text.isEmpty()) return text;
        }
        return "";
    }

    private static String extractFullContent(JSONObject resp) {
        JSONArray choices = resp.optJSONArray("choices");
        if (choices == null || choices.length() == 0) return "";
        JSONObject c0 = choices.optJSONObject(0);
        if (c0 == null) return "";
        JSONObject msg = c0.optJSONObject("message");
        if (msg != null) return extractTextField(msg.opt("content"));
        return c0.optString("text", "");
    }

    private static String extractTextField(Object contentObj) {
        if (contentObj instanceof String) return (String) contentObj;
        if (contentObj instanceof JSONArray) {
            JSONArray parts = (JSONArray) contentObj;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length(); i++) {
                JSONObject p = parts.optJSONObject(i);
                if (p != null && "text".equals(p.optString("type", "text"))) {
                    sb.append(p.optString("text", ""));
                }
            }
            return sb.toString();
        }
        return "";
    }

    private static JSONArray buildMessagesArray(Context c, List<Sessions.Msg> history, String prompt, List<String> files) throws Exception {
        JSONArray out = new JSONArray();
        out.put(new JSONObject()
                .put("role", "system")
                .put("content", "You are Buddy, a helpful AI assistant inside an Android app. Format replies cleanly in Markdown."));
        for (Sessions.Msg m : history) {
            if (m.kind == Bubble.Kind.USER) {
                Object content = buildUserMessageContent(c, m.text, m.files, false);
                out.put(new JSONObject().put("role", "user").put("content", content));
            } else if (m.kind == Bubble.Kind.BUDDY && !m.text.trim().isEmpty()) {
                out.put(new JSONObject().put("role", "assistant").put("content", m.text));
            }
        }
        Object current = buildUserMessageContent(c, prompt, files, true);
        out.put(new JSONObject().put("role", "user").put("content", current));
        return out;
    }

    private static Object buildUserMessageContent(Context c, String text, List<String> files, boolean includeImages) throws Exception {
        StringBuilder combinedText = new StringBuilder();
        if (text != null && !text.trim().isEmpty()) combinedText.append(text);
        List<String> imageDataUrls = new ArrayList<>();
        if (files != null) {
            for (String id : files) {
                File f = Attachments.file(c, id);
                if (f == null || !f.isFile()) continue;
                if (includeImages && Attachments.isImage(id)) {
                    String dataUrl = encodeImageDataUrl(f);
                    if (dataUrl != null) {
                        imageDataUrls.add(dataUrl);
                    } else {
                        appendNote(combinedText, "[Attached image: " + Attachments.name(id) + "]");
                    }
                } else {
                    String inline = readTextFile(f, Attachments.name(id));
                    appendNote(combinedText, inline != null ? inline : "[Attached file: " + Attachments.name(id) + "]");
                }
            }
        }
        if (imageDataUrls.isEmpty()) {
            return combinedText.length() == 0 ? "Hello" : combinedText.toString();
        }
        JSONArray parts = new JSONArray();
        String promptText = combinedText.length() == 0 ? "Analyze the attached image(s)." : combinedText.toString();
        parts.put(new JSONObject().put("type", "text").put("text", promptText));
        for (String url : imageDataUrls) {
            parts.put(new JSONObject()
                    .put("type", "image_url")
                    .put("image_url", new JSONObject().put("url", url)));
        }
        return parts;
    }

    private static void appendNote(StringBuilder sb, String note) {
        if (sb.length() > 0) sb.append("\n\n");
        sb.append(note);
    }

    private static String encodeImageDataUrl(File file) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getPath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_IMAGE_SIDE) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeFile(file.getPath(), opts);
            if (bmp == null) return null;
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 85, baos);
            bmp.recycle();
            String b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
            return "data:image/jpeg;base64," + b64;
        } catch (Exception e) {
            Log.w(TAG, "Failed encoding attached image", e);
            return null;
        }
    }

    private static String readTextFile(File f, String name) {
        if (f.length() > MAX_TEXT_FILE_BYTES) return null;
        String lower = name.toLowerCase(Locale.ROOT);
        if (!(lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".json")
                || lower.endsWith(".csv") || lower.endsWith(".xml") || lower.endsWith(".yaml")
                || lower.endsWith(".yml") || lower.endsWith(".py") || lower.endsWith(".js")
                || lower.endsWith(".ts") || lower.endsWith(".kt") || lower.endsWith(".java")
                || lower.endsWith(".sh") || lower.endsWith(".log") || lower.endsWith(".html"))) {
            return null;
        }
        try {
            byte[] bytes = java.nio.file.Files.readAllBytes(f.toPath());
            return "[Attached file: " + name + "]\n```\n" + new String(bytes, StandardCharsets.UTF_8) + "\n```";
        } catch (Exception e) {
            return null;
        }
    }

    private static String readStream(InputStream in, int maxBytes) throws Exception {
        if (in == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) > 0 && out.size() < maxBytes) {
            out.write(buf, 0, Math.min(n, maxBytes - out.size()));
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String trimText(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
