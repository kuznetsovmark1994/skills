package org.example.proxy;

import android.content.Context;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPOutputStream;
import org.json.JSONObject;

/**
 * Diagnostics journal: events go to a local JSONL file (files/diag/journal.jsonl). If the optional
 * asset diag.json names a collector ("url", "token"), they are also uploaded there in small gzip
 * batches; with no collector (the default) the journal stays on the phone only.
 * Never put profile data (UUID, keys) into an event.
 */
final class Journal {
    interface RouteListener { void routeChanged(String pin); }

    private static final String TAG = "SelectiveProxy";
    static final int BATCH = 48 * 1024;          // raw bytes per upload; gzip keeps a POST far below 16 KB
    private static final long MAX_FILE = 16L << 20;
    private static final Object LOCK = new Object();
    private static File file, offsetFile;
    private static String base, token, relay;
    private static volatile String pin = "";
    private static volatile int probeSeconds = 60;
    private static volatile boolean bulk = true;
    private static volatile long lastUpload, lastAttempt;
    private static volatile String lastProblem = "";
    private static volatile RouteListener routeListener;
    private static long seq;

    private Journal() {}

    static boolean ready() { return file != null; }

    static void init(Context context) {
        synchronized (LOCK) {
            if (file != null) return;
            File dir = new File(context.getFilesDir(), "diag");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            file = new File(dir, "journal.jsonl");
            offsetFile = new File(dir, "journal.offset");
            try (InputStream input = context.getAssets().open("diag.json")) {
                JSONObject config = new JSONObject(read(input));
                String url = config.optString("url", "").trim();
                String key = config.optString("token", "").trim();
                // Upload, remote switches, catalog and the 256 KB check are off without a collector.
                if (!url.isEmpty() && !key.isEmpty()) {
                    base = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
                    token = key;
                }
                relay = config.optString("relay", "");
            } catch (Exception missing) {
                Log.i(TAG, "no diag.json: local journal only (" + missing.getClass().getSimpleName() + ")");
            }
        }
    }

    static String relayEndpoint() { return relay == null ? "" : relay; }
    /** Exit forced from the server config ("" = automatic choice). */
    static String pin() { return pin; }
    static int probeSeconds() { return probeSeconds; }
    static boolean bulk() { return bulk; }
    static long lastUpload() { return lastUpload; }
    static long lastAttempt() { return lastAttempt; }
    static String lastProblem() { return lastProblem; }
    static String base() { return base; }
    static String token() { return token; }
    /** Host of the collector, also used as the target of the 256 KB download check. */
    static String blobHost() {
        try { return base == null ? null : new URL(base).getHost(); } catch (Exception bad) { return null; }
    }
    /** Path of the collector's download check: GET {url}/blob?n=bytes returns n bytes. */
    static String blobPath(int bytes) {
        try {
            String path = base == null ? "" : new URL(base).getPath();
            return path + "/blob?n=" + bytes;
        } catch (Exception bad) { return "/blob?n=" + bytes; }
    }
    static void onRoute(RouteListener listener) { routeListener = listener; }

    /** Builds one JSON line: {"t":ms,"n":seq,"k":kind,...}. Pairs are key, value. */
    static String line(long time, long number, String kind, Object... pairs) {
        JSONObject event = new JSONObject();
        try {
            event.put("t", time).put("n", number).put("k", kind);
            for (int i = 0; i + 1 < pairs.length; i += 2) event.put(String.valueOf(pairs[i]), pairs[i + 1]);
        } catch (Exception impossible) { /* JSONObject.put only throws on NaN keys. */ }
        return event.toString();
    }

    static void event(String kind, Object... pairs) {
        synchronized (LOCK) {
            if (file == null) return;
            String text = line(System.currentTimeMillis(), ++seq, kind, pairs) + "\n";
            if (file.length() > MAX_FILE) {        // nothing could be sent for a long time: start over
                truncate();
                text = line(System.currentTimeMillis(), ++seq, "journal_dropped") + "\n" + text;
            }
            try (FileOutputStream out = new FileOutputStream(file, true)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            } catch (IOException failed) {
                Log.e(TAG, "journal write failed");
            }
        }
    }

    /** One upload step: sends the next unsent batch. Returns true when something was sent. */
    static boolean upload() {
        if (base == null || token == null) return false;
        byte[] batch; long from, to;
        synchronized (LOCK) {
            if (file == null || !file.exists()) return false;
            from = readOffset();
            long length = file.length();
            if (from > length) from = 0;
            if (from == length) return false;
            int size = (int) Math.min(BATCH, length - from);
            batch = new byte[size];
            try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
                input.seek(from); input.readFully(batch);
            } catch (IOException failed) { return false; }
            int end = size;
            if (length - from > size) {           // cut at the last full line
                while (end > 0 && batch[end - 1] != '\n') end--;
                if (end == 0) end = size;
            }
            if (end != size) { byte[] cut = new byte[end]; System.arraycopy(batch, 0, cut, 0, end); batch = cut; }
            to = from + batch.length;
        }
        lastAttempt = System.currentTimeMillis();
        try {
            ByteArrayOutputStream packed = new ByteArrayOutputStream();
            try (GZIPOutputStream zip = new GZIPOutputStream(packed)) { zip.write(batch); }
            HttpURLConnection http = (HttpURLConnection) new URL(base + "/log").openConnection();
            http.setConnectTimeout(10_000); http.setReadTimeout(20_000);
            http.setRequestMethod("POST"); http.setDoOutput(true);
            http.setRequestProperty("X-Token", token);
            http.setRequestProperty("Content-Encoding", "gzip");
            http.setRequestProperty("Content-Type", "application/x-ndjson");
            http.setFixedLengthStreamingMode(packed.size());
            try (OutputStream out = http.getOutputStream()) { packed.writeTo(out); }
            int code = http.getResponseCode();
            http.disconnect();
            if (code != 200) { lastProblem = "HTTP " + code; return false; }
        } catch (IOException failed) {
            lastProblem = failed.getClass().getSimpleName();
            return false;
        }
        synchronized (LOCK) {
            writeOffset(to);
            if (to == file.length() && to > MAX_FILE / 4) truncate();
        }
        lastUpload = System.currentTimeMillis();
        lastProblem = "";
        return true;
    }

    /** Pulls the remote switches: pin (exit tag or ""), probe pace, bulk probes. */
    static void fetchConfig() {
        if (base == null || token == null) return;
        try {
            HttpURLConnection http = (HttpURLConnection) new URL(base + "/config").openConnection();
            http.setConnectTimeout(10_000); http.setReadTimeout(15_000);
            http.setRequestProperty("X-Token", token);
            if (http.getResponseCode() != 200) { http.disconnect(); return; }
            String body;
            try (InputStream input = http.getInputStream()) { body = read(input); }
            http.disconnect();
            apply(new JSONObject(body));
        } catch (Exception failed) {
            /* Keep the last known switches. */
        }
    }

    /** A pin is an exit tag (lowercase letters, digits, underscore) or empty for automatic. */
    static String choosePin(String requested) {
        return requested != null && requested.matches("[a-z0-9_]{1,16}") ? requested : "";
    }
    static int pace(int seconds) { return Math.max(20, Math.min(600, seconds)); }

    static void apply(JSONObject config) {
        String next = choosePin(config.optString("pin", ""));
        probeSeconds = pace(config.optInt("probeSec", probeSeconds));
        bulk = config.optBoolean("bulk", bulk);
        if (!next.equals(pin)) {
            String before = pin;
            pin = next;
            event("pin", "from", before, "to", next);
            RouteListener listener = routeListener;
            if (listener != null) listener.routeChanged(next);
        }
    }

    private static long readOffset() {
        try (InputStream input = new java.io.FileInputStream(offsetFile)) {
            return Long.parseLong(read(input).trim());
        } catch (Exception none) { return 0; }
    }
    private static void writeOffset(long value) {
        try (FileOutputStream out = new FileOutputStream(offsetFile)) {
            out.write(Long.toString(value).getBytes(StandardCharsets.UTF_8));
        } catch (IOException failed) { Log.e(TAG, "journal offset write failed"); }
    }
    private static void truncate() {
        try (FileOutputStream out = new FileOutputStream(file, false)) { out.flush(); }
        catch (IOException failed) { return; }
        writeOffset(0);
    }
    static String read(InputStream input) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096]; int size;
        while ((size = input.read(buffer)) != -1) data.write(buffer, 0, size);
        return new String(data.toByteArray(), StandardCharsets.UTF_8);
    }
}
