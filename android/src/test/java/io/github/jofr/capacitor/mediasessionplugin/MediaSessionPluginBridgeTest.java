package io.github.jofr.capacitor.mediasessionplugin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.robolectric.Shadows.shadowOf;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;

import androidx.test.core.app.ApplicationProvider;

import com.getcapacitor.Bridge;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginHandle;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowApplication;
import org.robolectric.shadows.ShadowWebView;

import java.lang.reflect.Field;

/**
 * The plugin inside a bridge that Capacitor built itself, the way an app's activity builds it.
 * The other suites hand the plugin a mock bridge and never call {@code load()}, so nothing there
 * exercises what the plugin does at load against the real startup order.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class MediaSessionPluginBridgeTest {
    /** A Capacitor activity with only this plugin registered. */
    public static class TestActivity extends BridgeActivity {
        @Override
        protected void onCreate(Bundle savedInstanceState) {
            registerPlugin(MediaSessionPlugin.class);
            super.onCreate(savedInstanceState);
        }
    }

    private ServiceController<MediaSessionService> serviceController;
    private ActivityController<TestActivity> activityController;
    private Bridge bridge;
    private MediaSessionPlugin plugin;

    @Before
    public void setUp() {
        Context context = ApplicationProvider.getApplicationContext();
        // The bridge refuses to load its page without an installed WebView package.
        PackageInfo webViewPackage = new PackageInfo();
        webViewPackage.packageName = "com.google.android.webview";
        webViewPackage.versionName = "120.0.0.0";
        ShadowWebView.setCurrentWebViewPackage(webViewPackage);
        // Give bindService() the real local binder; Robolectric's default is a null one.
        serviceController = Robolectric.buildService(MediaSessionService.class).create();
        IBinder binder = serviceController.get().onBind(new Intent(context, MediaSessionService.class));
        ShadowApplication.getInstance().setComponentNameAndServiceForBindService(
                new ComponentName(context, MediaSessionService.class), binder);

        activityController = Robolectric.buildActivity(TestActivity.class).setup();
        bridge = activityController.get().getBridge();
        assertNotNull("the activity should have built a bridge", bridge);
        PluginHandle handle = bridge.getPlugin("MediaSession");
        assertNotNull("the plugin should be registered with the bridge", handle);
        plugin = (MediaSessionPlugin) handle.getInstance();
        shadowOf(Looper.getMainLooper()).idle();
    }

    @After
    public void tearDown() {
        if (activityController != null) {
            activityController.pause().stop().destroy();
        }
        if (serviceController != null) {
            serviceController.destroy();
        }
    }

    private String playbackState() throws Exception {
        Field field = MediaSessionPlugin.class.getDeclaredField("playbackState");
        field.setAccessible(true);
        return (String) field.get(plugin);
    }

    /** The reset hops to the bridge's handler thread and back, so give it a moment to land. */
    private void awaitPlaybackState(String expected) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (System.currentTimeMillis() < deadline && !expected.equals(playbackState())) {
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(10L);
        }
        assertEquals(expected, playbackState());
    }

    @Test
    public void aPageLoadReachesThePluginAndClearsTheSession() throws Exception {
        PluginCall call = mock(PluginCall.class);
        when(call.getString("playbackState")).thenReturn("paused");
        plugin.setPlaybackState(call);
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals("paused", playbackState());

        // What the WebView reports when it starts loading a page. Capacitor replaces the bridge's
        // listener list after the plugins have loaded, so a listener added during load() is not
        // in the list this walks.
        bridge.getWebViewClient().onPageStarted(bridge.getWebView(), "https://localhost/", null);

        awaitPlaybackState("none");
    }
}
