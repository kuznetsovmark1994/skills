package org.example.proxy;

import static org.junit.Assert.*;
import android.view.View;
import android.widget.TextView;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.example.proxy.ConnectionController.State;
import org.example.proxy.MainActivity.Look;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class MainActivityTest {
    @Test public void initialScreenIsStoppedAndDoesNotStartVpnWithoutConsent() {
        try (var lifecycle = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = lifecycle.get();
            assertEquals("Выключено", ((TextView) activity.findViewById(R.id.status)).getText().toString());
            assertEquals("Включить", activity.findViewById(R.id.toggle).getContentDescription().toString());
            assertFalse(ProxyVpnService.enabled(activity));
            assertEquals(State.STOPPED, ProxyVpnService.state());
        }
    }

    @Test public void theScreenHasOnlyTheOnOffButton() {
        try (var lifecycle = Robolectric.buildActivity(MainActivity.class).setup()) {
            View root = lifecycle.get().findViewById(android.R.id.content);
            java.util.List<View> clickable = new java.util.ArrayList<>();
            collectClickable(root, clickable);
            assertEquals(1, clickable.size());
            assertEquals(R.id.toggle, clickable.get(0).getId());
        }
    }

    private static void collectClickable(View view, java.util.List<View> out) {
        if (view.isClickable()) out.add(view);
        if (view instanceof android.view.ViewGroup group)
            for (int i = 0; i < group.getChildCount(); i++) collectClickable(group.getChildAt(i), out);
    }

    @Test public void looksFollowTheConnection() {
        assertEquals(Look.OFF, MainActivity.look(State.STOPPED, false, false));
        assertEquals(Look.BUSY, MainActivity.look(State.STARTING, false, true));
        assertEquals(Look.ON, MainActivity.look(State.RUNNING, false, true));
        assertEquals("Lost network while on", Look.BUSY, MainActivity.look(State.RUNNING, true, true));
        assertEquals(Look.PROBLEM, MainActivity.look(State.ERROR, false, true));
        assertEquals(Look.OFF, MainActivity.look(State.ERROR, false, false));
    }

    @Test public void buttonSaysTurnOffWhileOnOrRetrying() {
        try (var lifecycle = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = lifecycle.get();
            activity.show(State.RUNNING, false, true, false, false);
            assertEquals("Выключить", activity.findViewById(R.id.toggle).getContentDescription().toString());
            assertEquals("Включено", ((TextView) activity.findViewById(R.id.status)).getText().toString());
            assertEquals(View.VISIBLE, activity.findViewById(R.id.glow).getVisibility());
            activity.show(State.ERROR, false, true, false, false);
            assertEquals("Выключить", activity.findViewById(R.id.toggle).getContentDescription().toString());
            assertEquals(View.INVISIBLE, activity.findViewById(R.id.glow).getVisibility());
        }
    }

    @Test public void lockdownWarningOnlyWhenAndroidBlocksOtherApps() {
        try (var lifecycle = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = lifecycle.get();
            assertEquals(View.GONE, activity.findViewById(R.id.lockdown).getVisibility());
            activity.show(State.RUNNING, false, true, true, true);
            assertEquals(View.VISIBLE, activity.findViewById(R.id.lockdown).getVisibility());
            assertEquals("Управлять подключением", activity.findViewById(R.id.toggle).getContentDescription().toString());
        }
    }
}
