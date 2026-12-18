package org.example.proxy;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.util.Log;

public final class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) return;
        Journal.init(context);
        Journal.event("boot", "action", action);
        DiagService.start(context);   // test build: the journal runs with or without the tunnel
        if (!ProxyVpnService.enabled(context) || VpnService.prepare(context) != null) return;
        try {
            context.startForegroundService(new Intent(context, ProxyVpnService.class).setAction(ProxyVpnService.START));
        } catch (IllegalStateException | SecurityException blocked) {
            Log.e("SelectiveProxy", "boot start blocked: " + blocked.getClass().getSimpleName());
        }
    }
}
