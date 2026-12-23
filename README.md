# capacitor-media-session

Capacitor plugin for Media Sessions on Web, Android and iOS. Just like the [Media Session Web API](https://w3c.github.io/mediasession/) this enables
- customizable media playback notifications (including controls) on iOS, Android and some browsers
- media control using hardware media keys (e.g. on headsets, remote controls, etc.)
- setting media metadata that can be used by the platform UI

This plugin is necessary for Capacitor apps because the Android WebView does not support the Media Session Web API (if you don't need Android support you could just use the Web API directly on Web and iOS). On Web and iOS this plugin is actually just a very thin wrapper around the Web API and uses it directly, only Android needs a native implementation.

Another problem with audio playback (using web standards, e.g. an `<audio>` element) in Capacitor apps on Android is that it does not work reliably in the background. If your app is in the background Android will force your app to go to sleep even if audio is currently playing in the WebView. This plugin also tries to solve this problem by starting a [foreground service](https://developer.android.com/guide/components/foreground-services) for active Media Sessions enabling background playback.

## Install

If you are using Capacitor 6 or 7 just install the latest 4.x version of this plugin using

```bash
npm install @jofr/capacitor-media-session
npx cap sync
```

For Capacitor 5 you can install the 3.x version (`npm install @jofr/capacitor-media-session@3`) instead, for Capacitor 4 you can install the 2.x version of this plugin (`npm install @jofr/capacitor-media-session@2`) and for Capacitor 3 the 1.x version of this plugin (`npm install @jofr/capacitor-media-session@1`).

### Android

The Android implementation is built on [AndroidX Media3](https://developer.android.com/media/media3): the plugin hosts an `androidx.media3.session.MediaSessionService` with a proxy `Player` that mirrors the playback state of the WebView, and Media3 takes care of the media notification, lock screen and Bluetooth controls, hardware media keys and the foreground service lifecycle. The plugin manifest already requests the `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_MEDIA_PLAYBACK` permissions (the latter is required since Android 14), so no additional setup is needed in your app.

## Usage

The API of this plugin is modeled after the [already widely supported](https://developer.mozilla.org/en-US/docs/Web/API/Media_Session_API#browser_compatibility) Media Session Web API. That way most available documentation for this web standard should be easily adaptable to this Capacitor plugin and it should be easy to use if you are already familiar with it. If your are not yet familiar with the concepts you can [read more about that on MDN](https://developer.mozilla.org/en-US/docs/Web/API/Media_Session_API) or [on web.dev](https://web.dev/media-session/).

__There is one notable difference compared to the Web API__: You have to explicitly set the playback state to `"playing"` (using [`setPlaybackState()`](#setplaybackstate)) for the notification to start showing. You also have to explicitly set action handlers for play/pause (using [`setActionHandler()`](#setactionhandler)) for the controls in the notification to show up and work. For simple cases on the Web platform (e.g. playing audio using an `<audio>` element) the browser detects playback and wires simple actions like play/pause automatically up. Using this plugin you have to wire up the `<audio>` element manually because the plugin cannot detect audio playback in the WebView on Android automatically. There is an example app included in the repository [that shows how to do that](https://github.com/jofr/capacitor-media-session/blob/main/example/src/js/media-session.js).

## Features

* **Standard Media Session actions** — `play`, `pause`, `seekto`, `seekforward`, `seekbackward`, `previoustrack`, `nexttrack` and `stop`, plus **arbitrary custom actions** (Android) registered with any non-standard action string.
* **Custom action options** (Android) — `label`, `icon` (built-in Media3 icons), `iconUri` (a custom drawable URI) and `enabled` per custom-action button.
* **Read-back getters** — `getMetadata()`, `getPlaybackState()` and `getPositionState()` return the last values you set from the plugin's own cache.
* **Listeners** — `addListener('action', …)` fires for every action (standard *and* custom, including the `data` payload), `addListener('artworkload', …)` reports the artwork load outcome, `addListener('sessionunavailable', …)` reports (Android) that the media session could not be created, and `addListener('interruption', …)` reports phone calls and other audio interruptions (see below).
* **Audio focus and phone calls** (Android, opt-in) — `setAudioFocusPolicy({ mode: 'owned' })` pauses/resumes your audio around calls and other apps; see [Phone calls and other interruptions](#phone-calls-and-other-interruptions-android).
* **Async, size-aware artwork** — `http(s)://` and `data:` URIs; a single best-fit image is selected by size, downsampled and capped at 8&nbsp;MB; `http <-> https` cross-protocol redirects are followed (bounded hop count).
* **Service lifecycle config** — the Android `foregroundService` key chooses `'always'` (started at load) vs. during-playback only.
* **Notification opens the app** (Android) — a tap on the media notification, or on the system media controls, brings the app to the front; see [The media notification](#the-media-notification-android).
* **Graceful Web/iOS degradation** — Web and iOS map onto `navigator.mediaSession`; custom actions are a silent no-op there.

### Custom actions (Android)

Besides the standard Media Session actions you can register a *custom action* by passing any non-standard action string together with a `label` (and optional `icon`). A common pattern is a toggle that re-registers itself from inside its own handler to flip the label and icon:

```typescript
let liked = false;
const registerLike = () => {
  MediaSession.setActionHandler(
    { action: 'like', label: liked ? 'Unlike' : 'Like', icon: liked ? 'heart-filled' : 'heart' },
    () => { liked = !liked; registerLike(); }
  );
};
registerLike();
```

On Android custom actions render as extra Media3 custom-layout buttons in the media notification; on Web and iOS they are a silent no-op (only the standard actions are supported there).

### Listening for actions and reading state back

In addition to registering a per-action handler with `setActionHandler`, you can listen for **every** action (standard *and* custom) with `addListener('action', ...)`. Unlike `setActionHandler` (whose promise is kept alive on Android), this resolves with a `PluginListenerHandle` you can `await` and later `remove()`. On Android the custom-action arguments are surfaced as `details.data`:

```typescript
const handle = await MediaSession.addListener('action', (details) => {
  console.log('action fired:', details.action, details.data);
});
// later: handle.remove();
```

You can also read the last values you set back from the plugin's own cache (not a live system read) with `getMetadata()`, `getPlaybackState()` and `getPositionState()`:

```typescript
const { playbackState } = await MediaSession.getPlaybackState();
```

### Phone calls and other interruptions (Android)

Android tells an app about phone calls only through **audio focus**. The Android WebView requests focus for `<audio>`/`<video>` elements, but not for Web Audio or for native audio such as text-to-speech, so apps playing those keep talking over calls. Opt in with `setAudioFocusPolicy` and the plugin requests focus whenever you report `'playing'`, then tells you when to pause and when to resume:

```typescript
await MediaSession.setAudioFocusPolicy({ mode: 'owned' });
await MediaSession.addListener('interruption', ({ phase, reason, shouldResume }) => {
  if (phase === 'began') {
    pauseMyAudio();               // then setPlaybackState({ playbackState: 'paused' })
  } else if (shouldResume && !userPausedMeanwhile) {
    resumeMyAudio();              // then setPlaybackState({ playbackState: 'playing' })
  }
});
```

* A call (temporary focus loss, or on Android 12+ the audio mode entering a call mode) sends `began` with `shouldResume: true`. While it lasts, the media notification and foreground service stay up even though you report `'paused'`, so playback can restart from the background after a long call.
* The end of the call sends `ended` with `shouldResume: true`, once the phone is back in normal audio mode (so Pixel call screening does not resume playback mid-call).
* Another app taking over playback sends `began` with reason `'loss'` and `shouldResume: false`; unplugging headphones sends reason `'noisy'`. A pause from the notification during a call cancels the resume (`ended`, reason `'cancelled'`). An interruption longer than 10 minutes expires.
* "May duck" losses (notification sounds, navigation prompts) are left to Android's automatic ducking unless you pass `pauseWhenDucked: true`.

Do not combine `'owned'` with audio played through an `<audio>` element: Chromium requests focus for that element too, and the two requests take focus from each other. On Web and iOS `setAudioFocusPolicy` is a no-op.

### The media notification (Android)

The notification is shown while the playback state is `'playing'` or `'paused'` and removed on `'none'`. Tapping it, or the media controls in the quick settings and on the lock screen, opens the app's launcher activity.

The audio comes from the WebView, so the notification is only useful while that WebView is alive. The plugin removes it when nothing could act on it any more:

* when the app is swiped away from the recent apps while not playing;
* when the page reloads (the session returns to `'none'` until the new page sets it; register your action handlers and set the state again from the new page);
* when the app next starts, if the system killed the app's process while playback was paused. Until then such a leftover notification can stay on screen; tapping it opens the app.

### Configuration (Android)

On Android the plugin reads an optional `foregroundService` key from the `MediaSession` plugin block of your Capacitor configuration. It controls when the underlying media service (and therefore the `MediaSession` and its notification) is started:

* `'always'` — the service and `MediaSession` are started at plugin load and kept alive regardless of playback state. The session and its notification are present *before* the first `setPlaybackState('playing')`.
* default (key absent or any other value) — *during-playback only*: the service starts on the first `'playing'`/`'paused'` state and is stopped shortly after playback settles to a non-playing state. A brief settle delay is applied before teardown so a momentary `'none'` between tracks (immediately followed by `'playing'`) does not churn the service binding.

```json
{
  "plugins": {
    "MediaSession": {
      "foregroundService": "always"
    }
  }
}
```

## API

<docgen-index>

* [`setMetadata(...)`](#setmetadata)
* [`setPlaybackState(...)`](#setplaybackstate)
* [`setActionHandler(...)`](#setactionhandler)
* [`getMetadata()`](#getmetadata)
* [`getPlaybackState()`](#getplaybackstate)
* [`getPositionState()`](#getpositionstate)
* [`addListener('action', ...)`](#addlisteneraction)
* [`addListener('artworkload', ...)`](#addlistenerartworkload)
* [`addListener('sessionunavailable', ...)`](#addlistenersessionunavailable)
* [`addListener('interruption', ...)`](#addlistenerinterruption)
* [`setAudioFocusPolicy(...)`](#setaudiofocuspolicy)
* [`setPositionState(...)`](#setpositionstate)
* [Interfaces](#interfaces)
* [Type Aliases](#type-aliases)

</docgen-index>

<docgen-api>
<!--Update the source file JSDoc comments and rerun docgen to update the docs below-->

### setMetadata(...)

```typescript
setMetadata(options: MetadataOptions) => Promise<void>
```

Sets metadata of the currently playing media. Analogue to setting the
[metadata property of the MediaSession
interface](https://developer.mozilla.org/en-US/docs/Web/API/MediaSession/metadata)
when using the Media Session API directly.

Omitted fields **preserve** their previously set values on every platform
(partial updates merge): `setMetadata({ artist: 'X' })` keeps the earlier
`title` and cover artwork in the system UI.

On Android, artwork handling differs from the Web API: only a **single**
`artwork` entry is fetched, selected by its `sizes` (the smallest image at
least ~512px, otherwise the largest available). Fetching is
**asynchronous** — the returned promise resolves before the image has
loaded, and the artwork appears shortly afterwards. Supplying an `artwork`
array whose selected image fails to load **clears** any previously shown
cover, whereas omitting the `artwork` property entirely **preserves** it.
The selected artwork `src` may be an `http(s)://` URL (fetched, with large
images downsampled) or a `data:` URI (base64 or percent-encoded); `blob:`
URLs are not supported on Android. Encoded artwork payloads are capped at
8 MB (HTTP and `data:` alike); anything larger is treated as a failed
load.

| Param         | Type                                                        |
| ------------- | ----------------------------------------------------------- |
| **`options`** | <code><a href="#metadataoptions">MetadataOptions</a></code> |

--------------------


### setPlaybackState(...)

```typescript
setPlaybackState(options: PlaybackStateOptions) => Promise<void>
```

Indicate whether media is playing or not. Analogue to setting the
[playbackState property of the MediaSession
interface](https://developer.mozilla.org/en-US/docs/Web/API/MediaSession/playbackState)
when using the Media Session API directly.

The promise **rejects** for values other than `'none'`, `'paused'` or
`'playing'` on every platform (browsers throw a `TypeError`; Android
validates for parity).

| Param         | Type                                                                  |
| ------------- | --------------------------------------------------------------------- |
| **`options`** | <code><a href="#playbackstateoptions">PlaybackStateOptions</a></code> |

--------------------


### setActionHandler(...)

```typescript
setActionHandler(options: ActionHandlerOptions, handler: ActionHandler | null) => Promise<void>
```

Sets handler for media session actions (e.g. initiated via onscreen media
controls or physical buttons). Analogue to calling [setActionHandler() of
the MediaSession
interface](https://developer.mozilla.org/en-US/docs/Web/API/MediaSession/setActionHandler)
when using the Media Session API directly.

Passing `null` as the handler removes a previously registered handler for
that action.

In addition to the standard Media Session actions, an arbitrary action
string may be passed to register a *custom action*. On Android a custom
action is published as an extra button in the media notification / session
custom layout; the `label` (required for the button to render) and `icon`
options control its appearance. Re-registering the same custom action
replaces the button, and passing `null` removes it. Custom actions are a
silent no-op on Web and iOS, where only the standard actions are
supported.

**Android promise behaviour:** the returned promise does **not** settle on
registration — the underlying call is kept alive to deliver every tap to
`handler`. Do **not** `await` it on Android (it would hang). If you only
want to know an action fired (rather than registering a per-action
handler), prefer `addListener('action', ...)`, whose promise settles
idiomatically.

| Param         | Type                                                                  |
| ------------- | --------------------------------------------------------------------- |
| **`options`** | <code><a href="#actionhandleroptions">ActionHandlerOptions</a></code> |
| **`handler`** | <code><a href="#actionhandler">ActionHandler</a> \| null</code>       |

--------------------


### getMetadata()

```typescript
getMetadata() => Promise<MetadataOptions>
```

Returns the last metadata set via `setMetadata`. This is a read-back of
the plugin's own cached value (the most recently set fields), **not** a
live read of the underlying system media session.

On Web the cache is enriched from `navigator.mediaSession.metadata` when
available. On Android the **text** fields (`title`, `artist`, `album`) are
returned along with the original `artwork` array returned **verbatim** from
the cache (the array as supplied to `setMetadata`, not a re-encoding of the
decoded image bytes); the `artwork` key is omitted only when no artwork has
ever been set.

This returns what you **set**, not necessarily what is **displayed**: the
returned `artwork` array is the raw array supplied to `setMetadata`. On
Android, if the selected image later fails to fetch/decode the displayed
cover is cleared, yet `getMetadata` still returns the supplied array. For
the actual artwork load outcome, listen to the `artworkload` event.

**Returns:** <code>Promise&lt;<a href="#metadataoptions">MetadataOptions</a>&gt;</code>

--------------------


### getPlaybackState()

```typescript
getPlaybackState() => Promise<PlaybackStateOptions>
```

Returns the last playback state set via `setPlaybackState` (defaults to
`"none"`). This is a read-back of the plugin's own cached value, **not** a
live read of the underlying system media session. On Web the value falls
back to `navigator.mediaSession.playbackState` when no value has been set
yet.

**Returns:** <code>Promise&lt;<a href="#playbackstateoptions">PlaybackStateOptions</a>&gt;</code>

--------------------


### getPositionState()

```typescript
getPositionState() => Promise<PositionStateOptions>
```

Returns the last position state set via `setPositionState` (`duration`,
`position`, `playbackRate`). This is a read-back of the plugin's own
cached value, **not** a live read of the underlying system media session.

**Returns:** <code>Promise&lt;<a href="#positionstateoptions">PositionStateOptions</a>&gt;</code>

--------------------


### addListener('action', ...)

```typescript
addListener(eventName: 'action', listenerFunc: (details: ActionDetails) => void) => Promise<PluginListenerHandle>
```

Adds a listener that fires on **every** media action (standard *and*
custom) the user triggers — system media controls, hardware media buttons
or a custom-action button. This fires **in addition to** any handler
registered for the same action via `setActionHandler`; both are invoked.

Unlike `setActionHandler` (whose promise is kept alive on Android), the
promise returned here settles idiomatically with a `PluginListenerHandle`
you can `await` and later `remove()`. The listener receives the same
`ActionDetails` shape as a handler, including the custom-action `data`
payload.

| Param              | Type                                                                          |
| ------------------ | ----------------------------------------------------------------------------- |
| **`eventName`**    | <code>'action'</code>                                                         |
| **`listenerFunc`** | <code>(details: <a href="#actiondetails">ActionDetails</a>) =&gt; void</code> |

**Returns:** <code>Promise&lt;<a href="#pluginlistenerhandle">PluginListenerHandle</a>&gt;</code>

--------------------


### addListener('artworkload', ...)

```typescript
addListener(eventName: 'artworkload', listenerFunc: (event: ArtworkLoadEvent) => void) => Promise<PluginListenerHandle>
```

Adds a listener that fires after a `setMetadata` artwork **outcome**,
reporting whether the cover artwork actually loaded.

On Android it fires once the artwork update settles:
`loaded: false` means the selected image failed to fetch/decode (the
displayed cover is cleared) OR the supplied `artwork` array had no usable
`src`; `loaded: true` carries the `src` that succeeded. It does **not**
fire when the `artwork` key is omitted from `setMetadata` (which preserves
the previous cover). On Web it fires `loaded: true` (with the first
artwork `src`) right after the metadata is handed off to
`navigator.mediaSession`, and likewise only when an `artwork` array was
supplied.

Use this to learn the real load outcome — `getMetadata` returns what you
**set**, not necessarily what is **displayed**.

| Param              | Type                                                                              |
| ------------------ | --------------------------------------------------------------------------------- |
| **`eventName`**    | <code>'artworkload'</code>                                                        |
| **`listenerFunc`** | <code>(event: <a href="#artworkloadevent">ArtworkLoadEvent</a>) =&gt; void</code> |

**Returns:** <code>Promise&lt;<a href="#pluginlistenerhandle">PluginListenerHandle</a>&gt;</code>

--------------------


### addListener('sessionunavailable', ...)

```typescript
addListener(eventName: 'sessionunavailable', listenerFunc: (event: SessionUnavailableEvent) => void) => Promise<PluginListenerHandle>
```

Adds a listener that fires when the Android media session could not be
created, so this run has **no media notification and no lock-screen or
hardware-media-button controls**. Audio produced by your app keeps
playing; only the system-side session is missing.

The plugin retries session creation once before reporting this, and
reports it instead of throwing — the service is created inside
`Service.onCreate`, where an exception would kill the whole app process on
launch. Use it to tell the user their lock-screen controls are gone for
this session, or to log it.

Android only; it never fires on Web. The event is retained until a
listener consumes it, because the service binds at plugin-load time —
well before the web app can register a listener — so a listener added
later still receives it.

| Param              | Type                                                                                            |
| ------------------ | ----------------------------------------------------------------------------------------------- |
| **`eventName`**    | <code>'sessionunavailable'</code>                                                               |
| **`listenerFunc`** | <code>(event: <a href="#sessionunavailableevent">SessionUnavailableEvent</a>) =&gt; void</code> |

**Returns:** <code>Promise&lt;<a href="#pluginlistenerhandle">PluginListenerHandle</a>&gt;</code>

--------------------


### addListener('interruption', ...)

```typescript
addListener(eventName: 'interruption', listenerFunc: (event: InterruptionEvent) => void) => Promise<PluginListenerHandle>
```

Listen for audio interruptions (Android, with `setAudioFocusPolicy({ mode: 'owned' })`).

On `'began'` with `shouldResume: true` (a phone call), pause your audio
and keep reporting `'paused'`: the plugin keeps the media notification and
foreground service alive through the call. On `'ended'` with
`shouldResume: true`, restart playback and report `'playing'`. The plugin
waits until the phone is back in normal audio mode before sending it.

Never fires on Web.

| Param              | Type                                                                                |
| ------------------ | ----------------------------------------------------------------------------------- |
| **`eventName`**    | <code>'interruption'</code>                                                         |
| **`listenerFunc`** | <code>(event: <a href="#interruptionevent">InterruptionEvent</a>) =&gt; void</code> |

**Returns:** <code>Promise&lt;<a href="#pluginlistenerhandle">PluginListenerHandle</a>&gt;</code>

--------------------


### setAudioFocusPolicy(...)

```typescript
setAudioFocusPolicy(options: AudioFocusPolicyOptions) => Promise<void>
```

Opt in to native Android audio focus, so phone calls and other apps can
pause and resume your playback (see `addListener('interruption', ...)`).
No-op on Web and iOS.

| Param         | Type                                                                        |
| ------------- | --------------------------------------------------------------------------- |
| **`options`** | <code><a href="#audiofocuspolicyoptions">AudioFocusPolicyOptions</a></code> |

--------------------


### setPositionState(...)

```typescript
setPositionState(options: PositionStateOptions) => Promise<void>
```

Update current media playback position, duration and speed. Analogue to
calling [setPositionState() of the MediaSession
interface](https://developer.mozilla.org/en-US/docs/Web/API/MediaSession/setPositionState)
when using the Media Session API directly.

Omitting `duration`, `position` or `playbackRate` **preserves** the
previously set value for that field on every platform (so a position-only
update per tick is fine); pass `0` / `0` / `1` explicitly to reset them.

Non-finite values (e.g. `Infinity` for live media) cannot cross the
native JSON bridge: on Android they behave like omitted fields, and the
native layer additionally guards its timeline against non-finite input
(a never-set duration renders as an indeterminate timeline). On Web,
`Infinity` is handed to the browser unchanged.

| Param         | Type                                                                  |
| ------------- | --------------------------------------------------------------------- |
| **`options`** | <code><a href="#positionstateoptions">PositionStateOptions</a></code> |

--------------------


### Interfaces


#### MetadataOptions

| Prop          | Type                      |
| ------------- | ------------------------- |
| **`album`**   | <code>string</code>       |
| **`artist`**  | <code>string</code>       |
| **`artwork`** | <code>MediaImage[]</code> |
| **`title`**   | <code>string</code>       |


#### MediaImage

A single artwork image for a <a href="#metadataoptions">`MetadataOptions.artwork`</a> entry. Mirrors the
[`MediaImage`](https://w3c.github.io/mediasession/#dictdef-mediaimage)
dictionary of the Media Session Web API. Declared locally (rather than
relying on the ambient `lib.dom` type) so the generated documentation renders
the concrete shape instead of `any`.

| Prop        | Type                | Description                                                                                                                                                                                  |
| ----------- | ------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **`src`**   | <code>string</code> | URL of the image. May be an `http(s)://` URL or a `data:` URI (Android also supports `data:`; `blob:` is unsupported on Android).                                                            |
| **`sizes`** | <code>string</code> | Space-separated list of `WxH` sizes the image is available in (e.g. `"96x96 512x512"`), or `"any"` for scalable artwork. Used on Android to pick the most appropriate single image to fetch. |
| **`type`**  | <code>string</code> | MIME type of the image (e.g. `"image/png"`).                                                                                                                                                 |


#### PlaybackStateOptions

| Prop                | Type                                                                            |
| ------------------- | ------------------------------------------------------------------------------- |
| **`playbackState`** | <code><a href="#mediasessionplaybackstate">MediaSessionPlaybackState</a></code> |


#### ActionHandlerOptions

| Prop          | Type                                                                      | Description                                                                                                                                                                                                                                                                                                                                                                                  |
| ------------- | ------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **`action`**  | <code>string</code>                                                       | The action to handle. In addition to the standard [MediaSessionAction](https://developer.mozilla.org/en-US/docs/Web/API/MediaSession/setActionHandler) values, any arbitrary string may be passed to register a *custom action*. Custom actions are only surfaced on Android (as an extra button in the media notification / session custom layout); on Web and iOS they are a silent no-op. |
| **`label`**   | <code>string</code>                                                       | Display label for a *custom action*. Android only. A custom action button is only rendered when a `label` is provided; standard actions ignore this field.                                                                                                                                                                                                                                   |
| **`icon`**    | <code><a href="#mediasessionactionicon">MediaSessionActionIcon</a></code> | Icon for a *custom action* button. Android only. Maps to one of Media3's built-in `CommandButton` icons; an unknown or missing value falls back to an undefined icon. Standard actions ignore this field.                                                                                                                                                                                    |
| **`iconUri`** | <code>string</code>                                                       | URI of a custom drawable for a *custom action* button (e.g. a `content://`, `android.resource://` or `file://` URI). Android only; a no-op on Web and iOS. When provided, `iconUri` takes precedence over `icon` for the button's appearance — the `icon` constant is still kept as a fallback. Standard actions ignore this field.                                                          |
| **`enabled`** | <code>boolean</code>                                                      | Whether a *custom action* button is enabled. Android only; a no-op on Web and iOS. Defaults to `true`. A disabled button is rendered greyed out and non-interactive while its layout slot is preserved. Standard actions ignore this field.                                                                                                                                                  |


#### ActionDetails

| Prop             | Type                                                         | Description                                                                                                                                                                                                                                                                                                                                         |
| ---------------- | ------------------------------------------------------------ | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **`action`**     | <code>string</code>                                          |                                                                                                                                                                                                                                                                                                                                                     |
| **`seekOffset`** | <code>number \| null</code>                                  |                                                                                                                                                                                                                                                                                                                                                     |
| **`seekTime`**   | <code>number \| null</code>                                  |                                                                                                                                                                                                                                                                                                                                                     |
| **`data`**       | <code>{ [key: string]: string \| number \| boolean; }</code> | Extra per-tap data for the action. On Android this carries the *custom action* arguments/extras: the `Bundle` passed by the controller for a custom command (and any `customExtras` configured on the command) is marshalled into this object (string/boolean/number values). Standard actions do not populate this field; on Web/iOS it is unused. |


#### PositionStateOptions

| Prop               | Type                |
| ------------------ | ------------------- |
| **`duration`**     | <code>number</code> |
| **`playbackRate`** | <code>number</code> |
| **`position`**     | <code>number</code> |


#### PluginListenerHandle

| Prop         | Type                                      |
| ------------ | ----------------------------------------- |
| **`remove`** | <code>() =&gt; Promise&lt;void&gt;</code> |


#### ArtworkLoadEvent

Payload of the `artworkload` event, reporting the OUTCOME of an artwork
update from `setMetadata` (see `addListener('artworkload', ...)`).

| Prop         | Type                 | Description                                                                                                                                                                                                                                                       |
| ------------ | -------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **`loaded`** | <code>boolean</code> | Whether the cover artwork was successfully loaded. `false` means the selected image failed to fetch/decode (the displayed cover is cleared) or the supplied `artwork` array had no usable `src`. `true` means an image was loaded and is now the displayed cover. |
| **`src`**    | <code>string</code>  | The artwork `src` the outcome refers to. When `loaded` is `true` this is the `src` that succeeded; when `false` it is the `src` that was attempted (omitted entirely when the array had no usable `src` to attempt).                                              |


#### SessionUnavailableEvent

Payload of the `sessionunavailable` event, reporting that the Android media
session could not be created (see `addListener('sessionunavailable', ...)`).

| Prop         | Type                | Description                                                                                                                                                                                                                           |
| ------------ | ------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **`reason`** | <code>string</code> | Why the media session could not be created, as `ExceptionClassName: message` — e.g. `IllegalStateException: Session ID must be unique. ID=MediaSession-0`. Diagnostic text, not a stable API: match on the event, not on this string. |


#### InterruptionEvent

Payload of the `interruption` event (Android, policy `'owned'` only).

| Prop               | Type                                                                                             | Description                                                                                                                                                                                                                                                                                                                                                                                                                 |
| ------------------ | ------------------------------------------------------------------------------------------------ | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **`phase`**        | <code>'began' \| 'ended'</code>                                                                  | `'began'`: pause now. `'ended'`: the interruption is over.                                                                                                                                                                                                                                                                                                                                                                  |
| **`reason`**       | <code>'transient' \| 'call' \| 'delayed' \| 'loss' \| 'noisy' \| 'expired' \| 'cancelled'</code> | Why: `'transient'` (temporary focus loss, e.g. a call), `'call'` (the audio mode entered a call mode, Android 12+), `'delayed'` (playback was started during a call), `'loss'` (another app took over playback), `'noisy'` (the audio output went away, e.g. headphones unplugged), `'expired'` (the interruption lasted over 10 minutes), `'cancelled'` (the user paused from a media controller during the interruption). |
| **`shouldResume`** | <code>boolean</code>                                                                             | On `'began'`: whether playback is expected to resume when it ends. On `'ended'`: whether to resume now (only if the user did not pause or start something else meanwhile — the app decides).                                                                                                                                                                                                                                |


#### AudioFocusPolicyOptions

Options for `setAudioFocusPolicy`.

| Prop                  | Type                           | Description                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                            |
| --------------------- | ------------------------------ | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **`mode`**            | <code>'none' \| 'owned'</code> | `'owned'`: the plugin requests Android audio focus whenever playback starts and reports interruptions (phone calls, another app taking over, headphones unplugged) through the `interruption` event. `'none'` (the default): no focus request, no events, behaviour unchanged. Only use `'owned'` when the WebView does not request focus for the same audio itself. An `&lt;audio&gt;`/`&lt;video&gt;` element does (Chromium requests focus for it), so the two requests would take focus from each other; Web Audio and native audio such as text-to-speech do not. |
| **`pauseWhenDucked`** | <code>boolean</code>           | Treat "may duck" focus losses (notification sounds, navigation prompts) like a call and pause. Default `false`: Android ducks the app's own audio.                                                                                                                                                                                                                                                                                                                                                                                                                     |


### Type Aliases


#### MediaSessionPlaybackState

The media playback state, mirroring the
[Media Session Web API](https://w3c.github.io/mediasession/#enumdef-mediasessionplaybackstate).
Declared locally so the generated documentation renders the concrete union
instead of `any`.

<code>'none' | 'paused' | 'playing'</code>


#### MediaSessionAction

The eight standard actions defined by the
[Media Session Web API](https://w3c.github.io/mediasession/#enumdef-mediasessionaction).
Declared locally so the generated documentation renders the concrete union
instead of `any`. A `setActionHandler` / <a href="#actiondetails">`ActionDetails.action`</a> may also carry
an arbitrary string (a *custom action*, Android only).

<code>'play' | 'pause' | 'seekto' | 'seekforward' | 'seekbackward' | 'nexttrack' | 'previoustrack' | 'stop'</code>


#### MediaSessionActionIcon

Built-in icon for a custom action button (Android only). Each value maps to a
Media3 `CommandButton.ICON_*` constant. Any other/missing value falls back to
`CommandButton.ICON_UNDEFINED`.

<code>'play' | 'pause' | 'stop' | 'next' | 'previous' | 'fast-forward' | 'rewind' | 'skip-forward' | 'skip-back' | 'heart' | 'heart-filled' | 'star' | 'star-filled' | 'thumb-up' | 'thumb-up-filled' | 'thumb-down' | 'thumb-down-filled' | 'shuffle' | 'shuffle-on' | 'repeat' | 'bookmark' | 'bookmark-filled' | 'plus' | 'minus'</code>


#### ActionHandler

<code>(details: <a href="#actiondetails">ActionDetails</a>): void</code>

</docgen-api>
