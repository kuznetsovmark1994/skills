package org.example.proxy;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.IpPrefix;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.Base64;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import go.Seq;
import libv2ray.CoreCallbackHandler;
import libv2ray.CoreController;
import libv2ray.Libv2ray;

public final class ProxyVpnService extends VpnService {
    static final String START = "org.example.proxy.START";
    static final String STOP = "org.example.proxy.STOP";
    static final String PREFS = "connection";
    private static final String CHANNEL = "proxy_connection";
    private static final String TAG = "SelectiveProxy";
    private static final int NOTICE = 40;
    // Native Xray is process-global. This executor outlives individual service instances,
    // so old-instance cleanup completes before a new instance can open another core.
    private static final ExecutorService CORE = Executors.newSingleThreadExecutor(r ->
            new Thread(r, "proxy-core"));
    private static boolean nativeReady;
    private static volatile ProxyVpnService current;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<Network, NetworkCapabilities> networks = new LinkedHashMap<>();
    private ConnectionController controller;
    private ConnectivityManager connectivity;
    private volatile Network upstream;
    /** 0.10.0: the upstream is a cell network without Android's check (operator whitelist): LTE exits only. */
    private volatile boolean restricted;
    private boolean watching, foreground, stopRequested;
    private static final long[] RETRY_MS = {3_000, 10_000, 30_000, 60_000};
    private int retries;
    private boolean retryPending;
    private String lastLogged = "", lastSmartFor = "";
    // Smart proxy: health rounds through every exit, decisions on their own thread.
    private static final java.util.concurrent.ScheduledExecutorService SMART =
            Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "proxy-smart"); t.setDaemon(true); return t; });
    private static final ExecutorService PROBES = Executors.newFixedThreadPool(10,
            r -> { Thread t = new Thread(r, "proxy-probe"); t.setDaemon(true); return t; });
    // 0.9.2: cooldowns on the monotonic clock; blocks and holds survive a service restart (same boot).
    private final ServerChoice choice = new ServerChoice(android.os.SystemClock::elapsedRealtime);
    private String probeNetwork;   // network the last probe round ran on (probe-loop thread only)
    private volatile java.util.List<Servers.Server> servers;
    private volatile String active = "";
    private static volatile Map<String, Probe.Socks> probeTargets = java.util.Collections.emptyMap();
    private java.util.concurrent.ScheduledFuture<?> smartTask;
    private int round;
    // 0.11.0: exits from the subscription catalog, chosen by ping; rebuilt on a new catalog, network or repool.
    private volatile java.util.List<Servers.Server> pool;
    private volatile String poolKey = "";
    private volatile int repools;
    private volatile java.util.Set<String> avoidNext = java.util.Collections.emptySet();   // set by repool()
    private long lastRepool = Long.MIN_VALUE / 2;   // elapsedRealtime; smart thread only
    private int allFailRounds;                       // smart thread only
    static final long REPOOL_GAP_MS = 5 * 60_000L;

    /** Label of the exit the phone's traffic uses now, or empty when the tunnel is not up. */
    static String activeLabel() {
        ProxyVpnService owner = current;
        if (owner == null || owner.controller.state() != ConnectionController.State.RUNNING) return "";
        java.util.List<Servers.Server> list = owner.servers;
        Servers.Server server = list == null ? null : Servers.find(list, owner.active);
        return server == null ? "" : server.label;
    }

    private final Runnable retry = () -> {
        retryPending = false;
        // Another VPN app took the slot; without consent every start fails (seen in the field: an hour
        // of IllegalStateException). Stop like onRevoke: the screen shows "off", one tap asks for consent again.
        if (current == this && controller.wantsConnection() && VpnService.prepare(this) != null) {
            Journal.event("consent_lost", "state", String.valueOf(controller.state()));
            onRevoke();
            return;
        }
        if (current == this && controller.wantsConnection()
                && controller.state() == ConnectionController.State.ERROR) controller.reconnect();
    };

    private final Runnable handover = () -> {
        if (current == this && upstream != null && controller.wantsConnection()) controller.reconnect();
    };
    private final ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            networks.put(network, caps); selectUpstream();
        }
        @Override public void onLost(Network network) {
            networks.remove(network); selectUpstream();
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        connectivity = getSystemService(ConnectivityManager.class);
        controller = new ConnectionController(CORE, this::openSession, () -> main.post(this::changed));
        current = this;
        Journal.init(this);
        active = getSharedPreferences(PREFS, MODE_PRIVATE).getString("active", "");
        loadChoiceState();
        Journal.onRoute(pin -> main.post(() -> {
            java.util.List<Servers.Server> list = servers;
            if (current == this && !pin.isEmpty() && list != null && Servers.find(list, pin) != null)
                switchTo(pin, "pin");
        }));
    }

    static ConnectionController.State state() {
        ProxyVpnService owner = current;
        return owner == null ? ConnectionController.State.STOPPED : owner.controller.state();
    }
    static boolean waitingForNetwork() {
        ProxyVpnService owner = current;
        return owner != null && owner.controller.wantsConnection() && owner.upstream == null;
    }
    static boolean managedByAndroid() {
        ProxyVpnService owner = current;
        return Build.VERSION.SDK_INT >= 29 && owner != null && owner.isAlwaysOn();
    }
    static boolean connectionRequested() {
        ProxyVpnService owner = current;
        return owner != null && owner.controller.wantsConnection();
    }
    /**
     * Always-on VPN with "block connections without VPN": Android then blocks every app that is
     * not in the tunnel, Android Auto, navigation and music included.
     */
    static boolean lockdownRisk(int sdk, boolean alwaysOn, boolean lockdown) {
        return sdk >= 29 && alwaysOn && lockdown;
    }
    static boolean lockdownEnabled() {
        ProxyVpnService owner = current;
        if (owner == null || Build.VERSION.SDK_INT < 29) return false;
        try { return lockdownRisk(Build.VERSION.SDK_INT, owner.isAlwaysOn(), owner.isLockdownEnabled()); }
        catch (RuntimeException unavailable) { return false; }
    }
    static int statusText(ConnectionController.State state, boolean waiting) {
        if (waiting) return R.string.waiting;
        switch (state) {
            case RUNNING: return R.string.running;
            case STARTING: return R.string.starting;
            case ERROR: return R.string.failed;
            default: return R.string.stopped;
        }
    }
    static boolean enabled(Context context) {
        return context.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("enabled", false);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        // Foreground precedes configuration reads, package queries and native setup.
        foreground = true;
        startForeground(NOTICE, notification());
        String action = intent == null ? null : intent.getAction();
        boolean stop = STOP.equals(action) || (intent == null && !enabled(this));
        if (stop || VpnService.prepare(this) != null) {
            stopRequested = true;
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("enabled", false).apply();
            main.removeCallbacks(handover);
            main.removeCallbacks(retry); retryPending = false;
            controller.stop();
            return START_NOT_STICKY;
        }
        stopRequested = false;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("enabled", true).apply();
        watchNetworks();
        controller.start();
        changed();
        return START_STICKY;
    }

    private void watchNetworks() {
        if (watching) return;
        Network active = connectivity.getActiveNetwork();
        NetworkCapabilities caps = connectivity.getNetworkCapabilities(active);
        if (active != null && caps != null) networks.put(active, caps);
        selectUpstream();
        NetworkRequest request = new NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build();
        connectivity.registerNetworkCallback(request, callback, main);
        watching = true;
    }

    private void selectUpstream() {
        ArrayList<NetworkPolicy.Link> links = new ArrayList<>();
        for (Map.Entry<Network, NetworkCapabilities> entry : networks.entrySet()) {
            NetworkCapabilities caps = entry.getValue();
            links.add(new NetworkPolicy.Link(entry.getKey().getNetworkHandle(),
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                            && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                            && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)));
        }
        Network active = connectivity.getActiveNetwork();
        long chosen = NetworkPolicy.choose(links, active == null ? -1 : active.getNetworkHandle());
        // 0.10.0: no checked network, but LTE is up unchecked (whitelist): go through LTE exits, don't wait.
        boolean whitelist = false;
        if (chosen == -1) {
            chosen = NetworkPolicy.restrictedCell(links);
            whitelist = chosen != -1;
        }
        Network next = null;
        for (Network candidate : networks.keySet()) if (candidate.getNetworkHandle() == chosen) next = candidate;
        boolean modeChanged = whitelist != restricted;
        if (modeChanged) enterWhitelist(whitelist);
        if (java.util.Objects.equals(upstream, next)) {
            // Same network, new mode (cell lost or got its check): restart the transport on the right exit.
            if (modeChanged && next != null && controller.wantsConnection()) {
                main.removeCallbacks(handover);
                main.postDelayed(handover, 600);
            }
            if (modeChanged) changed();
            return;
        }
        upstream = next;
        NetworkCapabilities picked = next == null ? null : networks.get(next);
        Journal.event("upstream", "type", picked == null ? "none"
                : picked.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "wifi"
                : picked.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "cell" : "other",
                "whitelist", whitelist);
        // No process or global Wi-Fi rebinding: Android Auto keeps its local network.
        setUnderlyingNetworks(next == null ? null : new Network[]{next});
        main.removeCallbacks(handover);
        if (next != null && controller.wantsConnection()) main.postDelayed(handover, 600);
        changed();
    }

    /**
     * 0.11.0: the exits for this start — from the subscription catalog, the fastest by TCP ping over the
     * phone's real network. Null without a catalog (then the APK's own list). The same catalog, network,
     * mode and repool count give the same pool without a new ping.
     */
    private java.util.List<Servers.Server> pool(Network up) {
        java.util.List<Servers.Server> catalog = Catalog.load(this);
        if (catalog == null || up == null) return null;
        String key = Catalog.version() + "|" + up.getNetworkHandle() + "|" + restricted + "|" + repools;
        java.util.List<Servers.Server> built = pool;
        if (built != null && key.equals(poolKey)) return built;
        java.util.Set<String> avoid = avoidNext;
        long started = android.os.SystemClock.elapsedRealtime();
        Map<String, Long> ping = Pinger.ping(catalog, up.getSocketFactory(), 1500);
        try {
            built = Pool.build(catalog, ping, active, avoid);
        } catch (IllegalArgumentException empty) {
            return null;
        }
        StringBuilder chosen = new StringBuilder();
        for (Servers.Server server : built) {
            Long ms = ping.get(server.tag);
            chosen.append(server.tag).append(':').append(server.label.replace(' ', '_'))
                    .append(':').append(ms == null ? "-" : ms + "ms").append(' ');
        }
        Journal.event("pool", "version", Catalog.version(), "catalog", catalog.size(), "reachable", ping.size(),
                "avoid", avoid.size(), "ping_ms", android.os.SystemClock.elapsedRealtime() - started,
                "whitelist", restricted, "exits", chosen.toString().trim());
        pool = built;
        poolKey = key;
        return built;
    }

    /** A new pool: keep the exit in use if it is there, else the first (LTE first in whitelist mode); pin wins. */
    private void adopt(java.util.List<Servers.Server> list) {
        String next = active;
        if (Servers.find(list, next) == null) next = list.get(0).tag;
        if (restricted) next = Whitelist.start(Whitelist.order(list), next);
        String pinned = Journal.pin();
        if (!pinned.isEmpty() && Servers.find(list, pinned) != null) next = pinned;
        if (!next.equals(active)) {
            Journal.event("switch", "from", active, "to", next, "reason", "new_pool");
            active = next;
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("active", next).apply();
        }
    }

    /** Smart thread: a fresh catalog and a new pool, then the tunnel restarts on it. */
    private void repool(String reason, String summary) {
        lastRepool = android.os.SystemClock.elapsedRealtime();
        allFailRounds = 0;
        // Exits that just failed sit out the next pool (health lives on this thread).
        java.util.Set<String> avoid = new java.util.HashSet<>();
        java.util.List<Servers.Server> before = servers;
        if (before != null) for (Servers.Server server : before) if (choice.of(server.tag).fails > 0) avoid.add(server.tag);
        avoidNext = java.util.Collections.unmodifiableSet(avoid);
        boolean fresh = Catalog.refresh(this);
        repools++;
        Journal.event("repool", "reason", reason, "new_catalog", fresh, "exits", summary);
        main.post(() -> { if (current == this && controller.wantsConnection()) controller.reconnect(); });
    }

    /** Whitelist mode on/off: on — the tunnel starts on the first LTE-entry exit right away. */
    private void enterWhitelist(boolean on) {
        restricted = on;
        java.util.List<Servers.Server> list = servers;
        java.util.List<String> lte = list == null ? java.util.Collections.emptyList() : Whitelist.order(list);
        String from = active;
        if (on && list != null) {
            String start = Whitelist.start(lte, active);
            if (!start.equals(active)) {
                active = start;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("active", start).apply();
            }
        }
        Journal.event("whitelist", "on", on, "from", from, "to", active, "lte", lte.toString());
    }

    private ConnectionController.Session openSession() throws Exception {
        if (upstream == null) throw new IllegalStateException("No validated physical network");
        // client.json (one VLESS profile) is optional when servers.json lists the exits.
        String profile = null;
        try (InputStream input = getAssets().open("client.json");
             ByteArrayOutputStream data = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096]; int size;
            while ((size = input.read(buffer)) != -1) data.write(buffer, 0, size);
            profile = new String(data.toByteArray(), StandardCharsets.UTF_8);
        } catch (java.io.FileNotFoundException none) { /* servers.json or the catalog must exist then */ }
        java.util.List<Servers.Server> list = pool(upstream);
        if (list == null) {
            try (InputStream input = getAssets().open("servers.json")) {
                list = Servers.parse(Journal.read(input));
            } catch (java.io.FileNotFoundException none) {
                if (profile == null) throw new IllegalStateException("Neither servers.json nor client.json in assets");
                list = Servers.fromClient(profile);
            }
        }
        servers = list;
        // A new exit list starts from its first exit; the remembered one only counts for the same list.
        StringBuilder tags = new StringBuilder();
        for (Servers.Server server : list) tags.append(server.tag).append(',');
        android.content.SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!tags.toString().equals(prefs.getString("active_list", ""))) {
            prefs.edit().putString("active_list", tags.toString()).apply();
            active = "";
        }
        if (Servers.find(list, active) == null) active = list.get(0).tag;
        String pinned = Journal.pin();
        if (!pinned.isEmpty() && Servers.find(list, pinned) != null) active = pinned;
        else if (restricted) active = Whitelist.start(Whitelist.order(list), active);
        TunnelSession session = new TunnelSession(new NativePlatform(profile));
        try {
            if (!nativeReady) {
                Seq.setContext(getApplicationContext());
                byte[] key = new byte[32]; new SecureRandom().nextBytes(key);
                Libv2ray.initCoreEnv(getFilesDir().getAbsolutePath(),
                        Base64.encodeToString(key, Base64.NO_WRAP | Base64.NO_PADDING | Base64.URL_SAFE));
                nativeReady = true;
            }
            session.reconnect();
            return session;
        } catch (Exception | LinkageError failure) {
            try { session.close(); } catch (Exception cleanup) {
                Log.e(TAG, "setup cleanup failed: " + cleanup.getClass().getSimpleName());
            }
            // Core/config exceptions can contain profile fragments. Never log their text.
            throw new IllegalStateException("Native session setup failed", failure);
        }
    }

    /** Android side of TunnelSession: the VPN interface, the relay and the native core. */
    private final class NativePlatform implements TunnelSession.Platform {
        final String profile;
        final CoreConfig.Endpoint endpoint;
        NativePlatform(String profile) throws Exception {
            this.profile = profile; endpoint = profile == null ? null : CoreConfig.endpoint(profile);
        }

        @Override public TunnelSession.Tun establish() throws Exception {
            Set<String> installed = new HashSet<>();
            for (String name : RoutingPolicy.PACKAGES) if (installed(name)) installed.add(name);
            Set<String> targets = RoutingPolicy.targets(installed);
            Builder builder = new Builder().setSession(getString(R.string.app_name)).setMtu(1500)
                    .addAddress("172.19.0.1", 30).addAddress("fdfe:dcba:9876::1", 126)
                    .addDnsServer("1.1.1.1").addDnsServer("2606:4700:4700::1111")
                    .setConfigureIntent(PendingIntent.getActivity(ProxyVpnService.this, 0,
                            new Intent(ProxyVpnService.this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE));
            for (String name : targets) builder.addAllowedApplication(name);
            if (Build.VERSION.SDK_INT >= 33) {
                builder.addRoute("0.0.0.0", 0).addRoute("::", 0);
                java.util.List<String> local = new ArrayList<>(RoutingPolicy.LOCAL_V4);
                local.addAll(RoutingPolicy.LOCAL_V6);
                for (String prefix : local) {
                    String[] parts = prefix.split("/");
                    builder.excludeRoute(new IpPrefix(java.net.InetAddress.getByName(parts[0]),
                            Integer.parseInt(parts[1])));
                }
            } else {
                for (String prefix : RoutingPolicy.ipv4RoutesWithoutLocal()) {
                    String[] parts = prefix.split("/");
                    builder.addRoute(parts[0], Integer.parseInt(parts[1]));
                }
                builder.addRoute("2000::", 3);
            }
            Network selected = upstream;
            if (selected == null) throw new IllegalStateException("Network lost during setup");
            if (Build.VERSION.SDK_INT >= 29) {
                NetworkCapabilities caps = connectivity.getNetworkCapabilities(selected);
                builder.setMetered(caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED));
            }
            builder.setUnderlyingNetworks(new Network[]{selected});
            ParcelFileDescriptor tun = builder.establish();
            if (tun == null) throw new IllegalStateException("VPN consent revoked");
            return new TunnelSession.Tun() {
                @Override public int fd() { return tun.getFd(); }
                @Override public void close() throws Exception { tun.close(); }
            };
        }

        @Override public AutoCloseable startCore(int tunFd) throws Exception {
            Network selected = upstream;
            if (selected == null) throw new IllegalStateException("No physical network");
            java.util.List<Servers.Server> list = servers;
            // 0.11.1: a reconnect restarts only the core, so the pool is (re)chosen here too — 0.11.0 picked it
            // only when the tunnel opened, and repool kept restarting on the old list.
            java.util.List<Servers.Server> fresh = pool(selected);
            if (fresh != null && fresh != list) {
                list = fresh;
                servers = fresh;
                adopt(fresh);
            }
            String chosen = active;
            java.util.List<AutoCloseable> relays = new ArrayList<>();
            Map<String, Integer> ports = new LinkedHashMap<>();
            Map<String, Probe.Socks> socks = new LinkedHashMap<>();
            SecureRandom random = new SecureRandom();
            java.io.File diag = new java.io.File(getFilesDir(), "diag");
            //noinspection ResultOfMethodCallIgnored
            diag.mkdirs();
            CoreController core = null;
            try {
                for (Servers.Server server : list) {
                    java.net.InetSocketAddress remote = new java.net.InetSocketAddress(
                            selected.getAllByName(server.host)[0], server.port);
                    String tag = server.tag;
                    if (server.udp) {
                        UdpRelay relay = new UdpRelay(selected::bindSocket, remote, (up, down, ms, end) -> {
                            boolean bad = up > 0 && down == 0;
                            choice.live(tag, bad);
                            Journal.event("udp", "srv", tag, "up", up, "down", down, "dur", ms, "end", end);
                        });
                        relays.add(relay); ports.put(tag, relay.port());
                    } else {
                        SocketRelay relay = new SocketRelay(selected.getSocketFactory(), remote,
                                (connectMs, connectError, startNs, up, down) -> {
                                    long dur = (Math.max(up.endNs, down.endNs) - startNs) / 1_000_000;
                                    boolean bad = connectMs < 0 || (up.bytes > 0 && down.bytes < 5000 && dur > 2000);
                                    choice.live(tag, bad);
                                    Journal.event("conn", "srv", tag, "conn", connectMs, "cerr", connectError,
                                            "up", up.bytes, "down", down.bytes,
                                            "ttfb", down.firstNs == 0 ? -1 : (down.firstNs - startNs) / 1_000_000,
                                            "quiet", down.lastNs == 0 ? -1 : (Math.max(up.endNs, down.endNs) - down.lastNs) / 1_000_000,
                                            "dur", dur, "up_end", up.end, "down_end", down.end,
                                            "first", up.endNs != 0 && (down.endNs == 0 || up.endNs <= down.endNs) ? "app" : "server");
                                });
                        relays.add(relay); ports.put(tag, relay.port());
                    }
                    int socksPort;
                    try (java.net.ServerSocket probe = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
                        socksPort = probe.getLocalPort();
                    }
                    byte[] secret = new byte[18];
                    random.nextBytes(secret);
                    socks.put(tag, new Probe.Socks(socksPort, "p" + Integer.toHexString(random.nextInt()),
                            Base64.encodeToString(secret, Base64.NO_WRAP | Base64.NO_PADDING | Base64.URL_SAFE)));
                }
                core = Libv2ray.newCoreController(new CoreCallbackHandler() {
                    public long startup() { return 0; }
                    public long shutdown() { return 0; }
                    public long onEmitStatus(long code, String message) { return 0; }
                });
                // REALITY stays end-to-end: the relays only move encrypted bytes.
                core.startLoop(CoreConfig.multi(list, ports, socks, chosen,
                        new java.io.File(diag, "xray-access.log").getAbsolutePath(),
                        new java.io.File(diag, "xray-error.log").getAbsolutePath()), tunFd);
                if (!core.getIsRunning()) throw new IllegalStateException("Core did not start");
            } catch (Exception | LinkageError failure) {
                try { if (core != null) core.stopLoop(); } catch (Exception | LinkageError ignored) { /* best effort */ }
                for (AutoCloseable relay : relays) try { relay.close(); } catch (Exception ignored) { /* best effort */ }
                Journal.event("core", "ok", false, "active", chosen, "err", failure.getClass().getSimpleName());
                throw failure;
            }
            probeTargets = java.util.Collections.unmodifiableMap(socks);
            Journal.event("core", "ok", true, "active", chosen, "exits", ports.keySet().toString());
            CoreController running = core;
            // AndroidTun in the pinned Xray duplicates the TUN fd; stopping the core closes
            // that duplicate, so the VPN interface disappears once the parent fd is closed too.
            return () -> {
                probeTargets = java.util.Collections.emptyMap();
                Journal.event("core_stop", "active", chosen);
                try { running.stopLoop(); }
                catch (Exception | LinkageError problem) { throw new IllegalStateException("Core cleanup failed", problem); }
                finally { for (AutoCloseable relay : relays) try { relay.close(); } catch (Exception ignored) { /* best effort */ } }
            };
        }
    }

    // ---- smart proxy -------------------------------------------------------------------------

    private void scheduleSmart(long delaySeconds) {
        if (smartTask != null) smartTask.cancel(false);
        smartTask = SMART.schedule(this::smartRound, delaySeconds, java.util.concurrent.TimeUnit.SECONDS);
    }

    /** One health round: every exit is probed through the real tunnel, then the decision. */
    private void smartRound() {
        try {
            if (current != this || controller.state() != ConnectionController.State.RUNNING) return;
            Map<String, Probe.Socks> targets = probeTargets;
            java.util.List<Servers.Server> list = servers;
            if (targets.isEmpty() || list == null) return;
            boolean big = Journal.bulk() && round % 3 == 0;
            round++;
            String token = Journal.token();
            Map<String, java.util.concurrent.Future<Probe.Result[]>> pending = new LinkedHashMap<>();
            for (Map.Entry<String, Probe.Socks> entry : targets.entrySet()) {
                Probe.Socks socks = entry.getValue();
                // Every exit gets the small check; the 256 KB one only runs on the exit in use.
                boolean heavy = big && token != null && entry.getKey().equals(active);
                pending.put(entry.getKey(), PROBES.submit(() -> new Probe.Result[]{
                        Probe.get(javax.net.SocketFactory.getDefault(), null, 0, socks, "www.youtube.com",
                                "/generate_204", null, 4096, 8000),
                        heavy ? Probe.get(javax.net.SocketFactory.getDefault(), null, 0, socks,
                                Journal.blobHost(), Journal.blobPath(262144), token, 262144, 8000) : null}));
            }
            StringBuilder summary = new StringBuilder();
            Map<String, Long> working = new java.util.HashMap<>();
            for (Map.Entry<String, java.util.concurrent.Future<Probe.Result[]>> entry : pending.entrySet()) {
                String tag = entry.getKey();
                Probe.Result small, bulk;
                try {
                    Probe.Result[] results = entry.getValue().get(40, java.util.concurrent.TimeUnit.SECONDS);
                    small = results[0]; bulk = results[1];
                } catch (Exception timeout) {
                    entry.getValue().cancel(true);
                    small = new Probe.Result(); small.error = "timeout"; bulk = null;
                }
                boolean ok = small.status == 204 && small.error.isEmpty()
                        && (bulk == null || (bulk.complete && bulk.error.isEmpty() && bulk.status == 200));
                choice.record(tag, ok, small.firstByteMs >= 0 ? small.firstByteMs : small.totalMs,
                        bulk == null ? -1 : bulk.stallAfter,
                        !small.error.isEmpty() ? small.error : bulk != null ? bulk.error : "");
                Journal.event("probe", small.fields("yt", "via_" + tag));
                if (bulk != null) Journal.event("probe", bulk.fields("sb", "via_" + tag));
                if (ok) working.put(tag, small.firstByteMs >= 0 ? small.firstByteMs : small.totalMs);
                ServerChoice.Health h = choice.of(tag);
                summary.append(tag).append(ok ? ":ok " + h.latencyMs + "ms" : ":fail" + h.fails + " " + h.lastError).append(' ');
            }
            // A real network change (Wi-Fi ↔ LTE): healthy streaks start over before any return.
            Network up = upstream;
            String network = up == null ? "" : up.toString();
            if (probeNetwork != null && !probeNetwork.equals(network)) {
                choice.networkChanged();
                Journal.event("streaks_reset", "reason", "network_changed");
            }
            probeNetwork = network;
            String now = active;
            // 0.11.0: nothing passes for two rounds, or the catalog no longer has the exit in use
            // (its address moved): new catalog, new ping, new pool. At most every 5 min.
            allFailRounds = working.isEmpty() ? allFailRounds + 1 : 0;
            java.util.List<Servers.Server> catalog = Catalog.load(this);
            boolean gone = catalog != null && Servers.find(catalog, now) == null;
            boolean dead = allFailRounds >= 2;
            if ((gone || dead) && android.os.SystemClock.elapsedRealtime() - lastRepool > REPOOL_GAP_MS
                    && (catalog != null || Catalog.refresh(this))) {
                repool(gone ? "exit_left_catalog" : "all_failed", summary.toString().trim());
                return;
            }
            if (restricted) {
                // 0.10.0 whitelist mode: only LTE-entry exits; the first working one wins at once.
                java.util.List<String> lte = Whitelist.order(list);
                String next = Whitelist.pick(lte, now, working);
                choice.takeLive(now);
                Journal.event("health", "active", now, "next", next, "reason", "whitelist",
                        "lte_ok", working.keySet().stream().filter(lte::contains).sorted()
                                .collect(java.util.stream.Collectors.joining(",")),
                        "exits", summary.toString().trim());
                if (!next.equals(now)) main.post(() -> switchTo(next, "whitelist"));
                return;
            }
            int[] live = choice.takeLive(now);
            boolean broken = ServerChoice.liveLooksBroken(live);
            java.util.List<String> order = new ArrayList<>();
            for (Servers.Server server : list) order.add(server.tag);
            // Before a return to a primary exit: one 256 KB check through it (no collector — no returns).
            // 0.9.3: the check runs on the probe pool with a hard 40 s limit, so it can't hold the loop.
            java.util.function.Predicate<String> check = token == null ? null : tag -> {
                Probe.Socks socks = targets.get(tag);
                if (socks == null) return false;
                java.util.concurrent.Future<Probe.Result> pendingCheck = PROBES.submit(() -> Probe.get(
                        javax.net.SocketFactory.getDefault(), null, 0, socks,
                        Journal.blobHost(), Journal.blobPath(262144), token, 262144, 8000));
                try {
                    Probe.Result r = pendingCheck.get(40, java.util.concurrent.TimeUnit.SECONDS);
                    Journal.event("probe", r.fields("sb", "check_" + tag));
                    return r.complete && r.error.isEmpty() && r.status == 200;
                } catch (Exception timeout) {
                    pendingCheck.cancel(true);
                    Journal.event("check_timeout", "exit", tag, "err", timeout.getClass().getSimpleName());
                    return false;
                }
            };
            ServerChoice.Decision decision = choice.decide(now, order, Journal.pin(), broken, check);
            saveChoiceState();
            Journal.event("health", "active", now, "next", decision.next, "reason", decision.reason,
                    "live_good", live[0], "live_bad", live[1], "bulk", big, "exits", summary.toString().trim());
            if (decision.switches(now)) main.post(() -> switchTo(decision.next, decision.reason));
        } catch (RuntimeException failed) {
            Journal.event("smart_crash", "err", failed.getClass().getSimpleName());
        } finally {
            if (current == this && controller.state() == ConnectionController.State.RUNNING)
                scheduleSmart(choice.of(active).fails > 0 ? 15 : Journal.probeSeconds());   // look closer while failing
        }
    }

    /** Blocks and holds of the exit choice, valid only within the same boot (elapsedRealtime). */
    private void loadChoiceState() {
        android.content.SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        long boot = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime();
        int bootCount = bootCount();
        boolean sameBoot = Math.abs(prefs.getLong("choice_boot", 0) - boot) < 60_000
                && (bootCount < 0 || prefs.getInt("choice_boot_count", -1) == bootCount);
        if (sameBoot) choice.importState(prefs.getString("choice_state", ""));
    }

    private void saveChoiceState() {
        long boot = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime();
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString("choice_state", choice.exportState()).putLong("choice_boot", boot)
                .putInt("choice_boot_count", bootCount()).apply();
    }

    /** Settings.Global.BOOT_COUNT (API 24+): a reboot changes it even if the clocks happen to line up. */
    private int bootCount() {
        try { return android.provider.Settings.Global.getInt(getContentResolver(), android.provider.Settings.Global.BOOT_COUNT); }
        catch (Exception unavailable) { return -1; }
    }

    /** Moves the tunnel to another exit: the TUN stays, the core restarts with a new route. */
    private void switchTo(String tag, String reason) {
        if (current != this || tag.equals(active)) return;
        java.util.List<Servers.Server> list = servers;
        if (list == null || Servers.find(list, tag) == null) return;
        Journal.event("switch", "from", active, "to", tag, "reason", reason);
        active = tag;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("active", tag).apply();
        if (controller.wantsConnection()) controller.reconnect();
        changed();
    }

    private boolean installed(String name) {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return getPackageManager().getApplicationInfo(name,
                        PackageManager.ApplicationInfoFlags.of(0)).enabled;
            }
            return installedBefore33(name);
        } catch (PackageManager.NameNotFoundException missing) { return false; }
    }
    @SuppressWarnings("deprecation") // Remove when minSdk reaches 33.
    private boolean installedBefore33(String name) throws PackageManager.NameNotFoundException {
        return getPackageManager().getApplicationInfo(name, 0).enabled;
    }

    private Notification notification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL,
                getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW));
        return new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_power)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(statusText(controller.state(), waitingForNetwork()))
                        + (activeLabel().isEmpty() ? "" : " · " + activeLabel()))
                .setOngoing(true).setOnlyAlertOnce(true)
                .setContentIntent(PendingIntent.getActivity(this, 0,
                        new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE)).build();
    }
    private void changed() {
        if (current != this) return;
        String now = controller.state() + (waitingForNetwork() ? "/waiting" : "");
        if (!now.equals(lastLogged)) {
            lastLogged = now;
            boolean error = controller.state() == ConnectionController.State.ERROR;
            Journal.event("vpn", "state", now, "fail", error ? String.valueOf(controller.failureClass()) : "",
                    "why", error ? controller.failureWhy() : "", "whitelist", restricted);
        }
        if (controller.state() == ConnectionController.State.ERROR) {
            Log.e(TAG, "connection setup/cleanup failed: " + controller.failureClass());
            // Background promise: a failed start is retried on its own with backoff.
            // No network at all: nothing to retry on; the network callback restarts the tunnel when one appears.
            if (controller.wantsConnection() && !stopRequested && !retryPending && upstream != null) {
                retryPending = true;
                main.postDelayed(retry, RETRY_MS[Math.min(retries, RETRY_MS.length - 1)]);
                Journal.event("retry", "in_ms", RETRY_MS[Math.min(retries, RETRY_MS.length - 1)]);
                retries++;
            }
        } else if (controller.state() != ConnectionController.State.RUNNING) {
            lastSmartFor = "";             // the next RUNNING starts a fresh round chain
        }
        if (controller.state() == ConnectionController.State.RUNNING) {
            retries = 0;
            main.removeCallbacks(retry); retryPending = false;
            if (now.startsWith("RUNNING") && !lastSmartFor.equals(now + active)) {
                lastSmartFor = now + active;
                scheduleSmart(3);          // first round right after (re)start or a switch
            }
        }
        if (stopRequested && controller.state() == ConnectionController.State.STOPPED && !controller.wantsConnection()) {
            foreground = false;
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        } else if (foreground) getSystemService(NotificationManager.class).notify(NOTICE, notification());
    }
    @Override public void onRevoke() {
        Journal.event("revoked");
        stopRequested = true;
        main.removeCallbacks(retry); retryPending = false;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("enabled", false).apply();
        main.removeCallbacks(handover);
        controller.stop();
    }
    @Override public void onDestroy() {
        if (smartTask != null) smartTask.cancel(false);
        if (current == this) current = null;
        main.removeCallbacksAndMessages(null);
        if (watching) connectivity.unregisterNetworkCallback(callback);
        watching = false;
        controller.close();
        foreground = false;
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
