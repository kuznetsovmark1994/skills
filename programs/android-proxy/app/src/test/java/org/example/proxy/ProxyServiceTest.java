package org.example.proxy;

import static org.junit.Assert.*;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowVpnService;
import org.robolectric.shadows.ShadowNetworkCapabilities;
import android.app.Application;
import android.os.Looper;
import android.view.View;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class ProxyServiceTest {
    @Test public void initialNetworkSelectionMustNotStopANewlyStartingService() {
        ShadowVpnService.setPrepareResult(null);
        var lifecycle = Robolectric.buildService(ProxyVpnService.class).create();
        try {
            ProxyVpnService service = lifecycle.get();
            ConnectivityManager cm = service.getSystemService(ConnectivityManager.class);
            Network network = cm.getActiveNetwork(); assertNotNull(network);
            NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
            Shadows.shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            Shadows.shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            Shadows.shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR);
            Shadows.shadowOf(cm).setNetworkCapabilities(network, caps);
            service.onStartCommand(new Intent(service, ProxyVpnService.class).setAction(ProxyVpnService.START), 0, 1);
            assertFalse("Selecting the initial physical network must not call stopSelf",
                    Shadows.shadowOf(service).isStoppedBySelf());
            assertTrue(ProxyVpnService.enabled(service));
        } finally { lifecycle.destroy(); }
    }

    @Test public void errorScreenStillAllowsDisablingServiceAndAutostart() throws Exception {
        ShadowVpnService.setPrepareResult(null);
        var serviceLifecycle = Robolectric.buildService(ProxyVpnService.class).create();
        try {
            ProxyVpnService service = serviceLifecycle.get();
            ConnectivityManager cm = service.getSystemService(ConnectivityManager.class);
            NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
            Shadows.shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            Shadows.shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            Shadows.shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR);
            Shadows.shadowOf(cm).setNetworkCapabilities(cm.getActiveNetwork(), caps);
            service.onStartCommand(new Intent(service, ProxyVpnService.class).setAction(ProxyVpnService.START), 0, 1);
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
            while (ProxyVpnService.state() != ConnectionController.State.ERROR && System.nanoTime() < deadline)
                Thread.sleep(10);
            assertEquals(ConnectionController.State.ERROR, ProxyVpnService.state());
            try (var activityLifecycle = Robolectric.buildActivity(MainActivity.class).setup()) {
                MainActivity activity = activityLifecycle.get();
                View button = activity.findViewById(R.id.toggle);
                assertEquals("An error must not trap the background service in enabled state",
                        "Выключить", button.getContentDescription().toString());
                button.performClick();
                var shadowApp = Shadows.shadowOf((Application) activity.getApplication());
                Intent journal = shadowApp.getNextStartedService();
                assertEquals("The 0.5 test build starts its journal with the screen",
                        DiagService.class.getName(), journal.getComponent().getClassName());
                Intent command = shadowApp.getNextStartedService();
                assertEquals(ProxyVpnService.class.getName(), command.getComponent().getClassName());
                assertEquals(ProxyVpnService.STOP, command.getAction());
                service.onStartCommand(command, 0, 2);
                assertFalse(ProxyVpnService.enabled(service));
            }
        } finally { serviceLifecycle.destroy(); Shadows.shadowOf(Looper.getMainLooper()).idle(); }
    }

    @Test public void statusTextsForTheOwner() {
        var app = org.robolectric.RuntimeEnvironment.getApplication();
        assertEquals("Включено", app.getString(ProxyVpnService.statusText(ConnectionController.State.RUNNING, false)));
        assertEquals("Подключаю…", app.getString(ProxyVpnService.statusText(ConnectionController.State.STARTING, false)));
        assertEquals("Жду интернет", app.getString(ProxyVpnService.statusText(ConnectionController.State.RUNNING, true)));
        assertEquals("Нет связи. Пробую снова", app.getString(ProxyVpnService.statusText(ConnectionController.State.ERROR, false)));
        assertEquals("Выключено", app.getString(ProxyVpnService.statusText(ConnectionController.State.STOPPED, false)));
    }

    @Test public void lockdownWarningOnlyForAlwaysOnWithBlocking() {
        assertTrue(ProxyVpnService.lockdownRisk(34, true, true));
        assertFalse(ProxyVpnService.lockdownRisk(34, true, false));
        assertFalse(ProxyVpnService.lockdownRisk(34, false, false));
        assertFalse("API below 29 cannot report it", ProxyVpnService.lockdownRisk(28, true, true));
    }
}
