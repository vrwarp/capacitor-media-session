package io.github.jofr.capacitor.mediasessionplugin;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.core.app.NotificationChannelCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.app.ServiceCompat;
import androidx.media3.common.Player;
import androidx.media3.common.util.Util;
import androidx.media3.session.CommandButton;
import androidx.media3.session.DefaultMediaNotificationProvider;
import androidx.media3.session.MediaSession;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionCommands;
import androidx.media3.session.SessionResult;

import com.getcapacitor.JSObject;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.jofr.capacitor.mediasessionplugin.CustomActions.CustomActionSpec;

/**
 * Foreground service hosting the Media3 {@link MediaSession}. Media3 takes care of the media
 * notification, media button handling and foreground service lifecycle based on the state of
 * the attached {@link WebViewProxyPlayer}.
 *
 * Besides the Media3/media browser binding handled by the superclass, the service supports a
 * local binding (an intent without action, used by {@link MediaSessionPlugin}) that hands out
 * direct access to the service so the plugin can push state into the proxy player.
 */
public class MediaSessionService extends androidx.media3.session.MediaSessionService {
    private static final String TAG = "MediaSessionService";

    // Media3 requires every live MediaSession in the process to have a unique id; the default is
    // the empty string, which collides ("Session ID must be unique") if a second service instance
    // builds a session before the previous one is released — a service-recreate race on device,
    // and routine across unit tests sharing a JVM.
    private static final AtomicInteger SESSION_COUNTER = new AtomicInteger(0);

    /**
     * Id of the media notification. The service uses Media3's default notification provider, so
     * this is the id Media3 posts under, in this process and in every earlier one.
     */
    static final int MEDIA_NOTIFICATION_ID = DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID;

    @Nullable
    private MediaSession mediaSession;
    @Nullable
    private WebViewProxyPlayer player;

    /** Back-reference to the plugin so custom-command taps can be routed to its JS handlers. */
    @Nullable
    private MediaSessionPlugin plugin;

    /**
     * Why this service came up without a {@link MediaSession}, or {@code null} when it has one.
     * Read by the plugin when it binds, to report the degradation to JS.
     */
    @Nullable
    private String sessionFailureReason;

    /**
     * Current ordered custom-action buttons published in the session's custom layout. Kept so a
     * newly connecting controller (via {@link CustomActionsCallback#onConnect}) can be granted the
     * matching session commands and layout. Only mutated on the main looper.
     */
    private ImmutableList<CommandButton> customButtons = ImmutableList.of();

    /**
     * Whether a local client is bound: the plugin, and with it the WebView that produces the audio.
     * False in a process the system started for this service alone. Only touched on the main
     * looper, by the binding callbacks.
     */
    private boolean localClientBound = false;

    /** Session mutation must happen on the app/main looper, mirroring the proxy-player discipline. */
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    /** The session callback, retained so tests can drive onConnect/onCustomCommand directly. */
    private final CustomActionsCallback sessionCallback = new CustomActionsCallback();

    private final IBinder localBinder = new LocalBinder();

    public final class LocalBinder extends Binder {
        MediaSessionService getService() {
            return MediaSessionService.this;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();

        // Make the silently-swallowed Android 12+ foreground-service-start denial visible. Media3
        // catches ForegroundServiceStartNotAllowedException internally and (with no listener) posts
        // NOTHING — so "no notification" and "FGS denied" look identical in logcat without this hook.
        setListener(new Listener() {
            @Override
            public void onForegroundServiceStartNotAllowedException() {
                Log.e(TAG, "FGS-DENIED: Android 12+ refused startForegroundService (background start). "
                        + "The media notification will NOT appear. "
                        + "playbackState=" + (player != null ? player.getPlaybackState() : -1)
                        + " playWhenReady=" + (player != null && player.getPlayWhenReady()));
            }
        });

        // Top cause on Android 13+: POST_NOTIFICATIONS not granted -> the FGS notification is
        // suppressed even though startForeground succeeds. Logged once so it is not a silent cause.
        Log.i(TAG, "onCreate: notificationsEnabled="
                + NotificationManagerCompat.from(this).areNotificationsEnabled());

        // When playback pauses Media3 detaches the notification from this service
        // (STOP_FOREGROUND_DETACH), so it outlives a process the system kills while paused, with a
        // dead session behind it: its buttons do nothing. This service has not posted anything
        // yet, so whatever is showing under the id is such a leftover.
        NotificationManagerCompat.from(this).cancel(MEDIA_NOTIFICATION_ID);

        player = new WebViewProxyPlayer();

        // Retry once with a fresh id before giving up: the known failure is the
        // "Session ID must be unique" collision against a previous session that has not finished
        // releasing, which a second attempt an instant later usually clears.
        mediaSession = buildAndAddSession(nextSessionId());
        if (mediaSession == null) {
            mediaSession = buildAndAddSession(nextSessionId());
        }

        if (mediaSession == null) {
            // Deliberately NOT rethrown. This runs inside Service.onCreate, and the plugin binds
            // the service at bridge-load time whenever foregroundService is "always" — so throwing
            // here killed the whole app process on launch, with no crash dialog and nothing to
            // distinguish it from the app simply vanishing. Starting sessionless costs the media
            // notification and lock-screen controls for this run; playback itself is produced by
            // the WebView and keeps working. The reason is surfaced to JS as `sessionunavailable`
            // once the plugin binds.
            Log.e(TAG, "onCreate: no MediaSession after retry — starting DEGRADED (no media "
                    + "notification, no lock-screen controls) instead of taking the app down. "
                    + "reason=" + sessionFailureReason);
        } else {
            sessionFailureReason = null;
        }
    }

    private String nextSessionId() {
        return "MediaSession-" + SESSION_COUNTER.getAndIncrement();
    }

    /**
     * Builds a session under {@code sessionId} and registers it, returning {@code null} (rather
     * than throwing) when either step fails.
     *
     * Registration is explicit because the session is otherwise only registered lazily through
     * {@link #onGetSession} when a Media3 controller connects, and the plugin connects through the
     * local binder instead. Without it Media3's MediaNotificationManager would never attach, so the
     * service would never show the media notification or promote itself to a foreground service.
     */
    @Nullable
    private MediaSession buildAndAddSession(String sessionId) {
        MediaSession session = null;
        try {
            session = createSession(sessionId);
            addSession(session);
            Log.i(TAG, "onCreate: built and added MediaSession id=" + sessionId);
            return session;
        } catch (RuntimeException e) {
            // Broad by design: every RuntimeException out of Service.onCreate is an app-wide
            // process kill, and none of them is worth that. IllegalStateException
            // ("Session ID must be unique") is the one we know about.
            Log.e(TAG, "onCreate: building/adding MediaSession id=" + sessionId + " FAILED", e);
            sessionFailureReason = e.getClass().getSimpleName()
                    + (e.getMessage() != null ? ": " + e.getMessage() : "");
            if (session != null) {
                // build() succeeded and addSession() threw: release it, or its id stays taken and
                // the retry collides on the very same thing.
                try {
                    session.release();
                } catch (RuntimeException releaseError) {
                    Log.w(TAG, "onCreate: releasing the half-registered session failed", releaseError);
                }
            }
            return null;
        }
    }

    /**
     * The raw Media3 session construction. Package-private and isolated so tests can drive the
     * failure/retry paths without provoking a real id collision.
     */
    @VisibleForTesting
    MediaSession createSession(String sessionId) {
        MediaSession.Builder builder = new MediaSession.Builder(this, player)
                .setId(sessionId)
                .setCallback(sessionCallback);
        // Without a session activity the notification has no content intent, and tapping it (or
        // the media controls in the quick settings and on the lock screen) does nothing.
        PendingIntent sessionActivity = buildSessionActivity();
        if (sessionActivity != null) {
            builder.setSessionActivity(sessionActivity);
        }
        return builder
                // While an audio interruption (a phone call) suppresses playback, keep reporting
                // PLAYING to the system rather than PAUSED, so the platform's inactive-media timer
                // does not reclaim the session during a long call. The only suppression this
                // player ever reports is the plugin's opt-in audio-focus interruption.
                .setShowPlayButtonIfPlaybackIsSuppressed(false)
                .build();
    }

    /**
     * Media3 calls this whenever it (re)posts or updates the foreground media notification — the
     * actual "the notification was posted" signal (complements FGS-DENIED, which is the failure
     * side). If getState looks correct but no notification appears and this never logs, the post
     * itself was suppressed (channel/POST_NOTIFICATIONS/OEM).
     */
    @Override
    public void onUpdateNotification(MediaSession session, boolean startInForegroundRequired) {
        Log.i(TAG, "onUpdateNotification: posting media notification (startInForegroundRequired="
                + startInForegroundRequired + ")");
        super.onUpdateNotification(session, startInForegroundRequired);
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        final String action = intent != null ? intent.getAction() : null;
        if (!localClientBound) {
            // Nothing can act on this start: playback is produced by the WebView, and none is
            // attached. This is what a media button, or a tap on a notification that outlived the
            // process that posted it, gets when it brings the service up in a fresh process.
            Log.w(TAG, "onStartCommand: action=" + action + " startId=" + startId
                    + " but no WebView is attached — nothing can play; removing the notification"
                    + " and stopping");
            stopWithoutWebView();
            return START_NOT_STICKY;
        }
        // Preserve Media3's media-button / foreground handling, but do not let the OS resurrect a
        // sessionless zombie: this proxy mirrors WebView-produced audio and has no native resume
        // path, so a restarted service would only sit idle.
        Log.i(TAG, "onStartCommand: action=" + action
                + " flags=" + flags + " startId=" + startId + " -> START_NOT_STICKY");
        super.onStartCommand(intent, flags, startId);
        return START_NOT_STICKY;
    }

    /**
     * Ends a start that arrived while no WebView is attached. Media3 builds the notification's
     * play action with {@code PendingIntent.getForegroundService}, and a service started that way
     * crashes the app if it stops (or lets ten seconds pass) before calling
     * {@code startForeground}, so the service enters the foreground for an instant first.
     */
    private void stopWithoutWebView() {
        try {
            Util.setForegroundServiceNotification(this, MEDIA_NOTIFICATION_ID,
                    buildPlaceholderNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, "mediaPlayback");
        } catch (RuntimeException e) {
            // Refused, as for a plain startService() from the background. Such a start has no
            // foreground promise to keep.
            Log.i(TAG, "stopWithoutWebView: could not enter the foreground: " + e);
        }
        removeMediaNotification("no WebView is attached");
        stopSelf();
    }

    /** A notification to enter the foreground with for an instant, in Media3's own channel. */
    private Notification buildPlaceholderNotification() {
        NotificationManagerCompat.from(this).createNotificationChannel(
                new NotificationChannelCompat.Builder(
                        DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID,
                        NotificationManagerCompat.IMPORTANCE_LOW)
                        .setName(getString(DefaultMediaNotificationProvider.DEFAULT_CHANNEL_NAME_RESOURCE_ID))
                        .build());
        return new NotificationCompat.Builder(this, DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID)
                .setSmallIcon(androidx.media3.session.R.drawable.media3_notification_small_icon)
                .setContentTitle(getApplicationInfo().loadLabel(getPackageManager()))
                .setSilent(true)
                .build();
    }

    /**
     * Takes the service out of the foreground and cancels the media notification, now. Media3
     * cancels it too once the session is released, but only on a later turn of the main looper,
     * and it leaves a paused notification detached from the service. Where the process may not
     * live that long (the task was swiped away, the service is going down) the notification would
     * stay on screen with nothing behind it.
     */
    private void removeMediaNotification(String why) {
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
            NotificationManagerCompat.from(this).cancel(MEDIA_NOTIFICATION_ID);
            Log.i(TAG, "removeMediaNotification: " + why);
        } catch (RuntimeException e) {
            Log.w(TAG, "removeMediaNotification (" + why + ") failed", e);
        }
    }

    /**
     * The activity a tap on the media notification opens: the app's launcher activity, with the
     * intent a launcher icon sends, so a running task is brought forward as it is rather than a
     * second activity started on top of it. {@code null} if the app has no launcher activity.
     */
    @Nullable
    private PendingIntent buildSessionActivity() {
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
            if (launch == null) {
                Log.w(TAG, "buildSessionActivity: no launcher activity — tapping the media"
                        + " notification will not open the app");
                return null;
            }
            launch.setPackage(null);
            launch.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            return PendingIntent.getActivity(this, 0, launch, flags);
        } catch (RuntimeException e) {
            Log.w(TAG, "buildSessionActivity: could not build the launch intent", e);
            return null;
        }
    }

    @Override
    public void onTaskRemoved(@Nullable Intent rootIntent) {
        // WebView-produced audio cannot resume from a backgrounded/killed service, so when the task
        // is swiped away and we are not actively playing, stop the service rather than leaving a
        // dead notification behind.
        final boolean stopping = player == null
                || player.getPlaybackState() == Player.STATE_IDLE
                || !player.getPlayWhenReady();
        Log.i(TAG, "onTaskRemoved: playbackState=" + (player != null ? player.getPlaybackState() : -1)
                + " playWhenReady=" + (player != null && player.getPlayWhenReady())
                + " -> " + (stopping ? "stopSelf()" : "keep running"));
        if (stopping) {
            // The system usually kills the process right after this callback, before the service
            // is destroyed, so the notification has to go here.
            removeMediaNotification("task removed while not playing");
            stopSelf();
        }
        super.onTaskRemoved(rootIntent);
    }

    @Nullable
    @Override
    public IBinder onBind(@Nullable Intent intent) {
        final String action = intent != null ? intent.getAction() : null;
        if (action == null) {
            Log.i(TAG, "onBind: actionless intent -> LocalBinder");
            localClientBound = true;
            return localBinder;
        }
        // Media3 controllers (androidx.media3.session.MediaSessionService action) and legacy
        // media browsers (android.media.browse.MediaBrowserService action) are handled by the
        // superclass.
        Log.i(TAG, "onBind: action=" + action + " -> super (Media3/media browser)");
        return super.onBind(intent);
    }

    @Override
    public boolean onUnbind(@Nullable Intent intent) {
        if (intent == null || intent.getAction() == null) {
            Log.i(TAG, "onUnbind: last local client gone");
            localClientBound = false;
            // true, so that the next local bind is reported through onRebind: onBind is only
            // called for the first one.
            return true;
        }
        return super.onUnbind(intent);
    }

    @Override
    public void onRebind(@Nullable Intent intent) {
        if (intent == null || intent.getAction() == null) {
            Log.i(TAG, "onRebind: local client bound again");
            localClientBound = true;
        }
        super.onRebind(intent);
    }

    @Nullable
    @Override
    public MediaSession onGetSession(MediaSession.ControllerInfo controllerInfo) {
        return mediaSession;
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "onDestroy: releasing media session");
        clearListener();
        if (mediaSession != null) {
            mediaSession.getPlayer().release();
            mediaSession.release();
            mediaSession = null;
        } else if (player != null) {
            // Degraded start: no session ever owned the player, so release it here rather than
            // leaking it for the lifetime of the process.
            player.release();
        }
        player = null;
        removeMediaNotification("service destroyed");
        super.onDestroy();
    }

    @Nullable
    public WebViewProxyPlayer getPlayer() {
        return player;
    }

    @Nullable
    MediaSession getMediaSession() {
        return mediaSession;
    }

    /** Test accessor for the session callback so onConnect/onCustomCommand can be driven directly. */
    MediaSession.Callback getSessionCallback() {
        return sessionCallback;
    }

    /** Registers the plugin so custom-command taps can be routed back to its JS handlers. */
    public void setPlugin(@Nullable MediaSessionPlugin plugin) {
        this.plugin = plugin;
    }

    /**
     * Non-null when this service started WITHOUT a media session — the media notification and
     * lock-screen controls are unavailable for its lifetime, but the app was not killed. The
     * plugin reads this when it binds and reports it to JS as {@code sessionunavailable}.
     */
    @Nullable
    public String getSessionFailureReason() {
        return sessionFailureReason;
    }

    /**
     * Marshals a custom-command {@link Bundle} into a {@link JSObject} so the per-tap arguments reach
     * JS as {@code ActionDetails.data}. Each key is copied via the matching {@code JSObject.put}
     * overload (String, boolean, int/long, double/float); null values are skipped and any other type
     * falls back to {@code String.valueOf(...)}. A null/empty bundle yields an empty object.
     */
    static JSObject bundleToJSObject(@Nullable Bundle args) {
        JSObject obj = new JSObject();
        if (args == null) {
            return obj;
        }
        for (String key : args.keySet()) {
            Object value = args.get(key);
            if (value == null) {
                continue;
            }
            if (value instanceof String) {
                obj.put(key, (String) value);
            } else if (value instanceof Boolean) {
                obj.put(key, (Boolean) value);
            } else if (value instanceof Integer) {
                obj.put(key, (Integer) value);
            } else if (value instanceof Long) {
                obj.put(key, (Long) value);
            } else if (value instanceof Double) {
                obj.put(key, (Double) value);
            } else if (value instanceof Float) {
                obj.put(key, (Float) value);
            } else {
                obj.put(key, String.valueOf(value));
            }
        }
        return obj;
    }

    /**
     * Fallback icon resource for a custom-action button that supplies an {@code iconUri} but no
     * built-in icon constant. Media3's legacy {@code PlaybackStateCompat.CustomAction} path requires
     * a non-zero {@code iconResId}; a button with only an {@code iconUri} would otherwise have
     * {@code iconResId == 0} and throw when commands are granted to a legacy controller. A neutral
     * system drawable keeps the legacy path valid while the {@code iconUri} drives the appearance on
     * modern controllers.
     */
    private static final int FALLBACK_CUSTOM_ICON_RES_ID = android.R.drawable.ic_menu_more;

    /**
     * Builds a Media3 {@link CommandButton} for one custom action. The icon is passed as a built-in
     * {@link CommandButton} {@code ICON_*} constant (Media3 resolves the bundled drawable); an
     * {@code ICON_UNDEFINED} spec yields a button without a built-in icon. When the spec carries a
     * non-empty {@code iconUri}, a custom drawable URI is layered on top via {@code setIconUri}
     * (taking precedence over the icon constant, which is retained as a fallback). If no icon constant
     * was supplied alongside the {@code iconUri}, a neutral fallback {@code iconResId} is set so the
     * legacy {@code PlaybackStateCompat} path stays valid (see {@link #FALLBACK_CUSTOM_ICON_RES_ID}).
     * The button's enabled state mirrors {@code spec.enabled}.
     */
    private static CommandButton buildButton(CustomActionSpec spec) {
        CommandButton.Builder builder = (spec.iconConstant != CommandButton.ICON_UNDEFINED)
                ? new CommandButton.Builder(spec.iconConstant)
                : new CommandButton.Builder();
        if (spec.iconUri != null && !spec.iconUri.isEmpty()) {
            builder.setIconUri(Uri.parse(spec.iconUri));
            if (spec.iconConstant == CommandButton.ICON_UNDEFINED) {
                // No built-in icon constant to derive a legacy iconResId from; supply a neutral one so
                // an iconUri-only button does not crash the legacy custom-action build.
                builder.setCustomIconResId(FALLBACK_CUSTOM_ICON_RES_ID);
            }
        }
        return builder
                .setSessionCommand(new SessionCommand(spec.id, Bundle.EMPTY))
                .setDisplayName(spec.label != null ? spec.label : "")
                .setEnabled(spec.enabled)
                .build();
    }

    /**
     * Builds a {@link SessionCommands} containing the default session commands plus one custom
     * {@link SessionCommand} per registered custom action. Used both for newly connecting
     * controllers ({@link CustomActionsCallback#onConnect}) and for re-granting commands to
     * already-connected controllers when actions change mid-session.
     */
    private static SessionCommands sessionCommandsFor(Collection<CommandButton> buttons) {
        SessionCommands.Builder builder = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon();
        for (CommandButton button : buttons) {
            if (button.sessionCommand != null) {
                builder.add(button.sessionCommand);
            }
        }
        return builder.build();
    }

    /**
     * Rebuilds the custom layout from the current ordered custom-action specs and publishes it to
     * the session, re-granting the matching session commands to every already-connected controller
     * so mid-session additions take effect immediately. Posts to the main looper; all session
     * mutation happens there.
     */
    public void updateCustomActions(List<CustomActionSpec> specs) {
        final List<CustomActionSpec> snapshot = new ArrayList<>(specs);
        mainHandler.post(() -> {
            MediaSession session = this.mediaSession;
            if (session == null) {
                Log.w(TAG, "updateCustomActions: no media session — dropping " + snapshot.size() + " custom action(s)");
                return;
            }

            List<CommandButton> buttons = new ArrayList<>(snapshot.size());
            for (CustomActionSpec spec : snapshot) {
                buttons.add(buildButton(spec));
            }
            customButtons = ImmutableList.copyOf(buttons);

            session.setCustomLayout(customButtons);

            // Already-connected controllers were granted their command set at connect time, so
            // re-grant it now to include any newly registered custom commands.
            SessionCommands sessionCommands = sessionCommandsFor(customButtons);
            for (MediaSession.ControllerInfo controller : session.getConnectedControllers()) {
                session.setAvailableCommands(controller, sessionCommands,
                        MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS);
            }
            Log.d(TAG, "updateCustomActions: published " + customButtons.size() + " custom button(s)");
        });
    }

    /**
     * {@link MediaSession.Callback} that grants the custom session commands on connect and routes
     * custom-command taps back to the plugin's JS handlers.
     */
    private final class CustomActionsCallback implements MediaSession.Callback {
        @Override
        @NonNull
        public MediaSession.ConnectionResult onConnect(
                @NonNull MediaSession session,
                @NonNull MediaSession.ControllerInfo controller) {
            // Seed from the defaults so standard transport controls are not dropped, then add a
            // session command per currently-registered custom action and publish the layout.
            SessionCommands sessionCommands = sessionCommandsFor(customButtons);
            return new MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands)
                    .setCustomLayout(customButtons)
                    .build();
        }

        @Override
        @NonNull
        public ListenableFuture<SessionResult> onCustomCommand(
                @NonNull MediaSession session,
                @NonNull MediaSession.ControllerInfo controller,
                @NonNull SessionCommand sessionCommand,
                @NonNull Bundle args) {
            MediaSessionPlugin plugin = MediaSessionService.this.plugin;
            if (plugin != null && sessionCommand.customAction != null && !sessionCommand.customAction.isEmpty()) {
                // Marshal the controller-supplied args bundle (and any extras baked into the
                // command) into the per-tap data payload that surfaces as ActionDetails.data in JS.
                JSObject data = bundleToJSObject(args);
                Bundle extras = sessionCommand.customExtras;
                if (extras != null && !extras.isEmpty()) {
                    JSObject extrasData = bundleToJSObject(extras);
                    for (java.util.Iterator<String> it = extrasData.keys(); it.hasNext(); ) {
                        String key = it.next();
                        // The controller args bundle takes precedence over the command's seed extras.
                        if (!data.has(key)) {
                            data.put(key, extrasData.opt(key));
                        }
                    }
                }
                plugin.actionCallback(sessionCommand.customAction, data);
            } else {
                Log.w(TAG, "onCustomCommand: no plugin or empty customAction — dropping '"
                        + sessionCommand.customAction + "'");
            }
            return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_SUCCESS));
        }
    }
}
