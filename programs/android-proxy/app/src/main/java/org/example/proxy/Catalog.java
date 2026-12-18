package org.example.proxy;

import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Optional remote exit catalog. Entry addresses of rented exits move when an operator blocks them,
 * so a list baked into the APK goes stale. A collector server (see diag.json) can serve a fresh list
 * at GET {url}/exits?v=version ({"version": "...", "exits": [servers.json items]}, 304 when unchanged);
 * the app keeps the last good copy in files/exits.json. A bad item is skipped, the rest is used.
 * Without a collector the APK's own servers.json is used.
 */
final class Catalog {
    static final String FILE = "exits.json";
    private static final Object LOCK = new Object();
    private static List<Servers.Server> cached;
    private static long cachedStamp = -1;
    private static volatile String version = "";

    private Catalog() {}

    static String version() { return version; }

    /** The saved catalog, or null when none was ever fetched (the APK's own list is used then). */
    static List<Servers.Server> load(Context context) {
        File file = new File(context.getFilesDir(), FILE);
        synchronized (LOCK) {
            if (!file.isFile()) return null;
            long stamp = file.lastModified() ^ file.length();
            if (cached != null && stamp == cachedStamp) return cached;
            try (InputStream input = new FileInputStream(file)) {
                String body = Journal.read(input);
                cached = parse(body);
                cachedStamp = stamp;
                version = new JSONObject(body).optString("version", "");
                return cached;
            } catch (Exception broken) {
                Journal.event("catalog_bad", "err", broken.getClass().getSimpleName());
                return null;
            }
        }
    }

    static List<Servers.Server> parse(String json) throws Exception {
        JSONArray items = new JSONObject(json).getJSONArray("exits");
        List<Servers.Server> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < items.length(); i++) {
            try {
                Servers.Server server = Servers.parse(new JSONArray().put(items.getJSONObject(i)).toString()).get(0);
                if (seen.add(server.tag)) out.add(server);
            } catch (Exception skipped) { /* one odd exit must not cost the whole list */ }
        }
        if (out.isEmpty()) throw new IllegalArgumentException("No usable exits");
        return Collections.unmodifiableList(out);
    }

    /** Asks the collector for a newer catalog; true when one was saved. Network only, any thread. */
    static boolean refresh(Context context) {
        String base = Journal.base(), token = Journal.token();
        if (base == null || token == null) return false;
        if (version.isEmpty()) load(context);
        try {
            HttpURLConnection http = (HttpURLConnection) new URL(base + "/exits?v="
                    + URLEncoder.encode(version, "UTF-8")).openConnection();
            http.setConnectTimeout(10_000); http.setReadTimeout(20_000);
            http.setRequestProperty("X-Token", token);
            int code = http.getResponseCode();
            if (code == 304) { http.disconnect(); return false; }
            if (code != 200) {
                http.disconnect();
                Journal.event("catalog", "ok", false, "code", code);
                return false;
            }
            String body;
            try (InputStream input = http.getInputStream()) { body = Journal.read(input); }
            http.disconnect();
            List<Servers.Server> list = parse(body);
            String next = new JSONObject(body).optString("version", "");
            File file = new File(context.getFilesDir(), FILE), tmp = new File(context.getFilesDir(), FILE + ".tmp");
            synchronized (LOCK) {
                try (OutputStream out = new FileOutputStream(tmp)) { out.write(body.getBytes(StandardCharsets.UTF_8)); }
                if (!tmp.renameTo(file)) throw new java.io.IOException("rename failed");
                cached = list;
                cachedStamp = file.lastModified() ^ file.length();
                version = next;
            }
            Journal.event("catalog", "ok", true, "version", next, "exits", list.size());
            return true;
        } catch (Exception failed) {
            Journal.event("catalog", "ok", false, "err", failed.getClass().getSimpleName());
            return false;
        }
    }
}
