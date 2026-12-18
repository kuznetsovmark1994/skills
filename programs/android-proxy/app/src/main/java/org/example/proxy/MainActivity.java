package org.example.proxy;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

/** One screen, one button: on or off. */
public final class MainActivity extends Activity {
    enum Look { OFF, BUSY, ON, PROBLEM }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        public void run() { render(); main.postDelayed(this, 1000); }
    };
    private View power;
    private View glow;
    private ImageView glyph;
    private TextView status;
    private TextView lockdown;
    private TextView journal;
    private TextView via;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.main);
        power = findViewById(R.id.toggle);
        glow = findViewById(R.id.glow);
        glyph = findViewById(R.id.glyph);
        status = findViewById(R.id.status);
        lockdown = findViewById(R.id.lockdown);
        journal = findViewById(R.id.journal);
        via = findViewById(R.id.via);
        Journal.init(this);
        DiagService.start(this);
        power.setOnClickListener(v -> toggle());
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2);
        render();
    }
    @Override protected void onStart() { super.onStart(); main.post(tick); }
    @Override protected void onStop() { main.removeCallbacks(tick); super.onStop(); }

    private void toggle() {
        if (ProxyVpnService.managedByAndroid()) {
            startActivity(new Intent(Settings.ACTION_VPN_SETTINGS));
            return;
        }
        if (ProxyVpnService.connectionRequested()) {
            send(ProxyVpnService.STOP);
            return;
        }
        Intent consent = VpnService.prepare(this);
        if (consent == null) { send(ProxyVpnService.START); askBatteryOnce(); }
        else requestVpnConsent(consent);
    }
    @SuppressWarnings("deprecation") // System VPN consent has a result; replace with AndroidX if introduced.
    private void requestVpnConsent(Intent intent) { startActivityForResult(intent, 1); }
    @Override @SuppressWarnings("deprecation")
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == 1 && result == RESULT_OK) { send(ProxyVpnService.START); askBatteryOnce(); }
    }
    // Samsung puts background apps to sleep; one system question keeps the connection alive.
    private void askBatteryOnce() {
        var prefs = getSharedPreferences(ProxyVpnService.PREFS, MODE_PRIVATE);
        PowerManager powerManager = getSystemService(PowerManager.class);
        if (prefs.getBoolean("battery_asked", false) || powerManager == null
                || powerManager.isIgnoringBatteryOptimizations(getPackageName())) return;
        prefs.edit().putBoolean("battery_asked", true).apply();
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (RuntimeException unavailable) { /* Optional system screen. */ }
    }
    private void send(String action) {
        try {
            startForegroundService(new Intent(this, ProxyVpnService.class).setAction(action));
        } catch (IllegalStateException | SecurityException blocked) {
            Toast.makeText(this, R.string.failed, Toast.LENGTH_LONG).show();
        }
        render();
    }

    private void render() {
        journal.setText(DiagService.journalText(this));
        String label = ProxyVpnService.activeLabel();
        via.setText(label.isEmpty() ? "" : getString(R.string.via, label));
        via.setVisibility(label.isEmpty() ? View.GONE : View.VISIBLE);
        show(ProxyVpnService.state(), ProxyVpnService.waitingForNetwork(), ProxyVpnService.connectionRequested(),
                ProxyVpnService.managedByAndroid(), ProxyVpnService.lockdownEnabled());
    }

    static Look look(ConnectionController.State state, boolean waiting, boolean requested) {
        if (state == ConnectionController.State.ERROR) return requested ? Look.PROBLEM : Look.OFF;
        if (state == ConnectionController.State.RUNNING && !waiting) return Look.ON;
        if (state == ConnectionController.State.STOPPED && !requested) return Look.OFF;
        return Look.BUSY;
    }

    /** Package-private for the screen tests and the preview screenshots. */
    void show(ConnectionController.State state, boolean waiting, boolean requested, boolean managed,
              boolean lockdownOn) {
        Look look = look(state, waiting, requested);
        status.setText(ProxyVpnService.statusText(state, waiting));
        int ring, face, icon, text;
        float halo;
        switch (look) {
            case ON: ring = face = R.color.yellow; icon = R.color.slate; text = R.color.yellow; halo = 1f; break;
            case BUSY: ring = R.color.yellow; face = R.color.card; icon = R.color.yellow; text = R.color.paper; halo = .45f; break;
            case PROBLEM: ring = R.color.problem; face = R.color.card; icon = R.color.problem; text = R.color.problem; halo = 0f; break;
            default: ring = R.color.line; face = R.color.card; icon = R.color.muted; text = R.color.paper; halo = 0f;
        }
        android.graphics.drawable.GradientDrawable circle = new android.graphics.drawable.GradientDrawable();
        circle.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        circle.setColor(getColor(face));
        circle.setStroke(Math.round(3 * getResources().getDisplayMetrics().density), getColor(ring));
        power.setBackground(circle);
        glyph.setImageTintList(ColorStateList.valueOf(getColor(icon)));
        glow.setAlpha(halo);
        glow.setVisibility(halo > 0 ? View.VISIBLE : View.INVISIBLE);
        status.setTextColor(getColor(text));
        power.setContentDescription(getString(managed ? R.string.system_control
                : requested ? R.string.turn_off : R.string.turn_on));
        lockdown.setVisibility(lockdownOn ? View.VISIBLE : View.GONE);
    }
}
