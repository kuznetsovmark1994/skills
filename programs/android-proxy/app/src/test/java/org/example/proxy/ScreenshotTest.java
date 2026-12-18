package org.example.proxy;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.view.View;
import java.io.File;
import java.io.FileOutputStream;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.example.proxy.ConnectionController.State;

/** Preview images for the owner: run with -Pscreenshots=/some/dir, skipped otherwise. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class ScreenshotTest {
    private static String dir() {
        String dir = System.getProperty("proxy.screenshots", "");
        Assume.assumeFalse(dir.isEmpty());
        new File(dir).mkdirs();
        return dir;
    }

    @Test @Config(sdk = 34, qualifiers = "w370dp-h860dp-xxhdpi")
    public void coverScreen() throws Exception { screens("cover"); }

    @Test @Config(sdk = 34, qualifiers = "w700dp-h820dp-xxhdpi")
    public void mainScreen() throws Exception { screens("main"); }

    @Test @Config(sdk = 34, qualifiers = "xxhdpi")
    public void launcherIcon() throws Exception {
        String dir = dir();
        Drawable icon = RuntimeEnvironment.getApplication().getDrawable(R.mipmap.ic_launcher);
        Bitmap bitmap = Bitmap.createBitmap(432, 432, Bitmap.Config.ARGB_8888);
        icon.setBounds(0, 0, 432, 432);
        icon.draw(new Canvas(bitmap));
        save(bitmap, new File(dir, "icon.png"));
    }

    private void screens(String name) throws Exception {
        String dir = dir();
        try (var lifecycle = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = lifecycle.get();
            shot(activity, State.STOPPED, false, new File(dir, name + "-off.png"));
            shot(activity, State.STARTING, true, new File(dir, name + "-starting.png"));
            shot(activity, State.RUNNING, true, new File(dir, name + "-on.png"));
            shot(activity, State.ERROR, true, new File(dir, name + "-problem.png"));
        }
    }

    private static void shot(MainActivity activity, State state, boolean requested, File out) throws Exception {
        activity.show(state, false, requested, false, false);
        View root = activity.getWindow().getDecorView();
        var metrics = activity.getResources().getDisplayMetrics();
        int width = metrics.widthPixels, height = metrics.heightPixels;
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, width, height);
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        root.draw(new Canvas(bitmap));
        save(bitmap, out);
    }

    private static void save(Bitmap bitmap, File out) throws Exception {
        try (FileOutputStream stream = new FileOutputStream(out)) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream);
        }
    }
}
