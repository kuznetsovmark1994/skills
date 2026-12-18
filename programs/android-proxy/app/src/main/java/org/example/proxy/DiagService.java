package org.example.proxy;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.IBinder;
import android.telephony.TelephonyManager;
import java.io.File;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.net.SocketFactory;

/**
 * Keeps a diagnostics journal running all the time, with or without the tunnel and with any other
 * VPN: network changes, timed probes over every path, Xray logs, optional uploads to a collector.
 */
public final class DiagService extends Service {
    private static final String CHANNEL = "proxy_journal";
    private static final int NOTICE = 41;
    /** A public Telegram data-center address: a plain TCP connect shows whether Telegram is reachable directly. */
    static final String TELEGRAM_DC = "149.154.167.51";
    private ScheduledExecutorService loops;
    private ConnectivityManager connectivity;
    /** Direct (outside any tunnel) TLS probes to each TCP exit, with that exit's TLS name. */
    private final java.util.List<String[]> direct = new java.util.ArrayList<>();
    private int cycle;
    private String lastNet = "";
    private final long[] tail = new long[2];

    private final ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) { network(); }
        @Override public void onLinkPropertiesChanged(Network network, LinkProperties link) { network(); }
        @Override public void onLost(Network network) { network(); }
    };

    static void start(Context context) {
        try { context.startForegroundService(new Intent(context, DiagService.class)); }
        catch (IllegalStateException | SecurityException blocked) {
            Journal.event("diag_start_blocked", "err", blocked.getClass().getSimpleName());
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        Journal.init(this);
        connectivity = getSystemService(ConnectivityManager.class);
        try (InputStream input = getAssets().open("servers.json")) {
            for (Servers.Server server : Servers.parse(Journal.read(input))) {
                if (server.udp) continue;
                org.json.JSONObject stream = new org.json.JSONObject(server.outbound).getJSONObject("streamSettings");
                org.json.JSONObject tls = stream.optJSONObject(stream.optString("security") + "Settings");
                String name = tls == null ? "" : tls.optString("serverName");
                if (!name.isEmpty() && direct.size() < 3)   // a few exits are enough to see the raw path
                    direct.add(new String[]{server.tag, server.host, String.valueOf(server.port), name});
            }
        } catch (Exception missing) { Journal.event("diag_no_servers", "err", missing.getClass().getSimpleName()); }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTICE, notification());
        if (loops != null) return START_STICKY;
        Journal.event("diag_start", "version", BuildConfig.VERSION_NAME, "sdk", Build.VERSION.SDK_INT,
                "device", Build.MANUFACTURER + " " + Build.MODEL);
        connectivity.registerDefaultNetworkCallback(callback);
        network();
        loops = Executors.newScheduledThreadPool(3, r -> { Thread t = new Thread(r, "proxy-diag"); t.setDaemon(true); return t; });
        loops.scheduleWithFixedDelay(this::uploadAll, 3, 15, TimeUnit.SECONDS);
        loops.scheduleWithFixedDelay(Journal::fetchConfig, 0, 60, TimeUnit.SECONDS);
        // Optional exit catalog from the collector (GET {url}/exits, 304 when unchanged).
        loops.scheduleWithFixedDelay(() -> {
            try { Catalog.refresh(this); }
            catch (RuntimeException failed) { Journal.event("catalog_crash", "err", failed.getClass().getSimpleName()); }
        }, 15, 1800, TimeUnit.SECONDS);
        loops.scheduleWithFixedDelay(this::tailXray, 5, 5, TimeUnit.SECONDS);
        loops.schedule(this::probeLoop, 10, TimeUnit.SECONDS);
        return START_STICKY;
    }

    private void uploadAll() {
        try {
            for (int i = 0; i < 8 && Journal.upload(); i++) { /* drain a backlog in small batches */ }
            getSystemService(NotificationManager.class).notify(NOTICE, notification());
        } catch (RuntimeException failed) { Journal.event("upload_crash", "err", failed.getClass().getSimpleName()); }
    }

    private void probeLoop() {
        try { probes(); }
        catch (RuntimeException failed) { Journal.event("probe_crash", "err", failed.getClass().getSimpleName()); }
        finally {
            if (loops != null && !loops.isShutdown()) loops.schedule(this::probeLoop, Journal.probeSeconds(), TimeUnit.SECONDS);
        }
    }

    private void probes() {
        boolean big = Journal.bulk() && cycle % 3 == 0;
        cycle++;
        int limit = big ? 262_144 : 24_576;
        String path = defaultIsOtherVpn() ? "vpn_other" : "direct";
        Journal.event("cycle", "bulk", big, "path", path, "vpn", String.valueOf(ProxyVpnService.state()),
                "pin", Journal.pin(), "via", ProxyVpnService.activeLabel(), "net", lastNet);
        SocketFactory plain = SocketFactory.getDefault();
        String token = Journal.token();
        for (String[] exit : direct) report("direct_" + exit[0], path, Probe.get(plain, exit[1],
                Integer.parseInt(exit[2]), null, exit[3], "/", null, limit, 8000));
        String blobHost = Journal.blobHost();
        if (blobHost != null) report("sb", path, Probe.get(plain, blobHost, 443, null,
                blobHost, Journal.blobPath(limit), token, limit, 8000));
        report("yt", path, Probe.get(plain, "www.youtube.com", 443, null, "www.youtube.com",
                big ? "/" : "/generate_204", null, limit, 8000));
        report("tg_tcp", path, Probe.connect(plain, TELEGRAM_DC, 443));
    }

    private static void report(String name, String path, Probe.Result result) {
        Journal.event("probe", result.fields(name, path));
    }

    private boolean defaultIsOtherVpn() {
        Network active = connectivity.getActiveNetwork();
        NetworkCapabilities caps = active == null ? null : connectivity.getNetworkCapabilities(active);
        return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
    }

    /** Our own app is outside our tunnel, so a VPN on our default network is someone else's. */
    private synchronized void network() {
        Network active = connectivity.getActiveNetwork();
        NetworkCapabilities caps = active == null ? null : connectivity.getNetworkCapabilities(active);
        String type = "none";
        if (caps != null) {
            type = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ? "vpn"
                    : caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "wifi"
                    : caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "cell" : "other";
        }
        String operator = "";
        try {
            TelephonyManager phone = getSystemService(TelephonyManager.class);
            if (phone != null) operator = phone.getNetworkOperatorName() + "/" + phone.getSimOperatorName();
        } catch (RuntimeException unavailable) { /* No telephony. */ }
        String summary = type + " " + operator
                + (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ? " ok" : " unvalidated");
        if (summary.equals(lastNet)) return;
        lastNet = summary;
        Journal.event("net", "type", type, "operator", operator, "validated",
                caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                "down_kbps", caps == null ? -1 : caps.getLinkDownstreamBandwidthKbps(),
                "vpn", String.valueOf(ProxyVpnService.state()));
    }

    /** Ships new Xray access/warning lines into the journal, capped per pass. */
    private void tailXray() {
        try {
            tailFile(new File(new File(getFilesDir(), "diag"), "xray-access.log"), 0, "xa");
            tailFile(new File(new File(getFilesDir(), "diag"), "xray-error.log"), 1, "xe");
        } catch (RuntimeException failed) { Journal.event("tail_crash", "err", failed.getClass().getSimpleName()); }
    }

    private void tailFile(File file, int slot, String kind) {
        if (!file.exists()) return;
        long length = file.length();
        if (length < tail[slot]) tail[slot] = 0;               // rotated or truncated
        if (length == tail[slot]) return;
        int size = (int) Math.min(256 * 1024, length - tail[slot]);
        byte[] data = new byte[size];
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            input.seek(tail[slot]); input.readFully(data);
        } catch (Exception failed) { return; }
        int end = size;
        while (end > 0 && data[end - 1] != '\n') end--;
        if (end == 0) return;
        tail[slot] += end;
        String[] lines = new String(data, 0, end, StandardCharsets.UTF_8).split("\n");
        int kept = 0;
        for (String line : lines) {
            if (line.isEmpty()) continue;
            if (kept++ >= 300) continue;
            Journal.event(kind, "l", line.length() > 300 ? line.substring(0, 300) : line);
        }
        if (kept > 300) Journal.event(kind + "_skipped", "lines", kept - 300);
        if (tail[slot] > 4L << 20) {                             // keep the files small
            try (RandomAccessFile out = new RandomAccessFile(file, "rw")) { out.setLength(0); tail[slot] = 0; }
            catch (Exception ignored) { /* next pass retries */ }
        }
    }

    private Notification notification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL,
                getString(R.string.journal_channel), NotificationManager.IMPORTANCE_MIN));
        return new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_power)
                .setContentTitle(getString(R.string.journal_title))
                .setContentText(journalText(this))
                .setOngoing(true).setOnlyAlertOnce(true)
                .setContentIntent(PendingIntent.getActivity(this, 0,
                        new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE)).build();
    }

    static String journalText(Context context) {
        long sent = Journal.lastUpload();
        if (sent > 0) return context.getString(R.string.journal_sent,
                new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(sent)));
        if (Journal.lastAttempt() > 0) return context.getString(R.string.journal_waiting);
        return context.getString(R.string.journal_on);
    }

    @Override public void onDestroy() {
        if (loops != null) loops.shutdownNow();
        loops = null;
        try { connectivity.unregisterNetworkCallback(callback); } catch (RuntimeException notRegistered) { /* fine */ }
        Journal.event("diag_stop");
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
