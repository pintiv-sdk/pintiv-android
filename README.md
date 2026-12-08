# pintiv Android SDK

pintiv lets the people who use your app send visual feedback: they tap "Send feedback", drop a pin
on a screenshot of the app (with private views masked), draw on it if they like, and write a
comment. pintiv delivers it to your team. They can also see the pins others left on a screen, upvote
and reply, and follow their own feedback in the app.

- Android 7 (API 24) or later. Kotlin and Java apps, with Android Views or Jetpack Compose.
- On Maven Central as `com.pintiv:pintiv`. No third-party runtime dependency: the Android framework
  and the Kotlin standard library only.
- Licensed under the [Apache License 2.0](LICENSE).

## Install

pintiv is on Maven Central, which every new Android project already lists. If yours doesn't, add
`mavenCentral()` to the repositories in `settings.gradle.kts`:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
```

Then add pintiv to your app module:

```kotlin
// app/build.gradle.kts
dependencies {
    implementation("com.pintiv:pintiv:0.3.0")
    // Jetpack Compose apps, also:
    implementation("com.pintiv:pintiv-compose:0.3.0")
}
```

Or in Groovy (`app/build.gradle`): `implementation 'com.pintiv:pintiv:0.3.0'`.

Your app's `minSdk` must be 24 or more.

| Artifact | What it is |
| --- | --- |
| `com.pintiv:pintiv` | The `Pintiv` entry point and the feedback UI. The one artifact every app adds. |
| `com.pintiv:pintiv-compose` | For Compose apps: `Modifier.pintivMask()` and masks inside Compose content. Needs Compose UI 1.8 or later, and adds no Compose dependency of its own. |
| `com.pintiv:pintiv-core` | Capture and masking. Comes with `com.pintiv:pintiv`, so `View.pintivMasked` is there without adding it. |
| `com.pintiv:pintiv-net` | pintiv's API client. Comes with `com.pintiv:pintiv`; apps call `Pintiv`, never this artifact. |

Every artifact of a release has the same version: give `pintiv` and `pintiv-compose` the same one.

### R8 and ProGuard

Nothing to add. Each artifact carries its own consumer rules, which R8 applies when your release
build is minified.

### Versions

Releases follow [Semantic Versioning](https://semver.org) (`0.3.0`, `0.3.1`, …). Before 1.0.0 a
minor release (`0.4.0`) may change the public API; patch releases never do. Each release's changes
are in [CHANGELOG.md](CHANGELOG.md). A version on Maven Central never changes.

## Quick start

Call `Pintiv.configure` once, from `Application.onCreate`:

```kotlin
import android.app.Application
import dev.pintiv.feedback.Pintiv

class ExampleApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Pintiv.configure(this, "pk_test_...") // stores settings only: safe at launch
    }
}
```

```java
public class ExampleApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        Pintiv.configure(this, "pk_test_...");
    }
}
```

Register the class in your manifest with `android:name=".ExampleApp"` on `<application>`, if your
app doesn't have one yet. Then open feedback from your own control, or turn on pintiv's floating
button:

```kotlin
sendFeedbackButton.setOnClickListener { Pintiv.open() }
Pintiv.isFloatingButtonEnabled = true // or pintiv's own button (off by default)
```

Every `Pintiv` method may be called from any thread, never throws and never crashes your app: a
failure is dropped (debug builds log it).

## Configure

`configure` stores the project key and the server, and registers activity lifecycle callbacks:
no network, no file and no thread in the call. On the main thread's next turn, pintiv reads its small
settings file off the main thread (the intro tour's state). Until feedback opens, the only other
work is what the project's features ask for (see "In-app features"): the intro tour's tips, the
screenshot prompt's callback (Android 14 and later) and the shake listener while an activity is
resumed. Calling it again replaces the key and the server.

`configure` also takes `haptics` (on by default): `Pintiv.configure(this, key, haptics = false)`
turns off pintiv's few haptic moments (a pin dropping, feedback sent, …). The phone's own
touch-feedback setting turns them off too.

A new pintiv project gets a sandbox key (`pk_test_...`) at once. Use it while you integrate;
screenshots sent with a sandbox key are deleted after 7 days.

The third parameter, `apiHost`, picks the server. It's an enum, so no other server can be set:

| `PintivApiHost` | Server | For |
| --- | --- | --- |
| `PRODUCTION` (the default) | `https://api.pintiv.com` | The builds people install from Google Play |
| `STAGING` | `https://staging.api.pintiv.com` | Internal builds (testers, internal tracks) |

Each server has its own projects and keys: pass the key of a project on the server you pick. One way
to pick per build type is a `BuildConfig` field:

```kotlin
// app/build.gradle.kts
android {
    buildFeatures { buildConfig = true }
    buildTypes {
        debug {
            buildConfigField("boolean", "PINTIV_STAGING", "true")
            buildConfigField("String", "PINTIV_KEY", "\"<your staging project key>\"")
        }
        release {
            buildConfigField("boolean", "PINTIV_STAGING", "false")
            buildConfigField("String", "PINTIV_KEY", "\"<your production project key>\"")
        }
    }
}
```

```kotlin
Pintiv.configure(
    this,
    BuildConfig.PINTIV_KEY,
    apiHost = if (BuildConfig.PINTIV_STAGING) PintivApiHost.STAGING else PintivApiHost.PRODUCTION,
)
```

With product flavors, put the two `buildConfigField` lines in each flavor instead. From Java:
`Pintiv.configure(this, key, PintivApiHost.STAGING)`.

Each server keeps its own sign-in session and installation ID. Configuring another key or server
closes an open feedback flow and starts over: nothing of one server is sent to the other.

## Open feedback

`Pintiv.open()` captures the resumed activity's screen (masked, in memory), shows it frozen, and lets
the user place a pin and write a comment. On an excluded screen, or when no screenshot can be taken,
feedback is text-only.

The first `open()` fetches the project's settings from the server (kept in memory for 10 minutes).
When the project turns feedback off there, `open()` does nothing and the floating button hides.
`open()` also does nothing when pintiv isn't configured, is turned off, or no activity is resumed.

In feedback mode the screenshot keeps its true colors under a light pintiv tint, framed by a pintiv
border; both come from the project's settings and are drawn on screen only, never in the image that
is sent. The status bar hides while the frozen screen shows (Android 11 and later), so × and "No
screenshot" sit in its strip, and they fade while a finger is down. Dragging the pin shows a
magnifier (1.6×) above the finger.

### The "Send feedback button" setting

What `open()` does first is set per app in pintiv's dashboard, and the SDK picks it up with the
project's settings, with no app update and no code:

- **Point at the screen** (the default): feedback mode opens right away on the current screen.
- **Let them choose**: a bottom sheet asks first. "Point out something" either starts feedback mode
  on this screen, or shows pintiv's pin with a hint ("Go to the screen"): the person goes to the
  screen they mean (the app stays usable) and taps the pin, which opens feedback mode there. The pin
  can be dragged to either side and stays until its ✕: it comes back after each send, and while it
  waits, `open()` is a tap on it. Turning pintiv off, `reset()` or another key also ends it. "My feedback" (when the project turns it on) lists the person's
  own feedback. "Explore ideas" opens the project's ideas board (an `https` link) in a Custom Tab,
  or the browser, with nothing added to the link. A tap outside, swiping down, Close and back close
  the sheet.

The sheets follow the system's font size, and the system's dark theme (the comment sheet only while
the app keeps pintiv's default colors).

### Three ways to open feedback

pintiv draws nothing for your buttons; each picks how feedback opens with one call. All three make
the same checks as `open()`.

| Call | What your button opens |
| --- | --- |
| `Pintiv.open()` | Feedback, as the "Send feedback button" setting says. |
| `Pintiv.pointOut(from = view)` | "Go to the screen" straight away, with no sheet: pintiv's pin flies from `view` (or fades in). |
| `Pintiv.pinHere(from = view)` | Pin mode on this screen straight away, spreading from `view`. |

```kotlin
pinThisScreen.setOnClickListener { Pintiv.pinHere(it) }
pointOutSomething.setOnClickListener { Pintiv.pointOut(it) }
```

From Java: `Pintiv.pointOut(view)`, `Pintiv.pinHere()`. When the project has pins off, both do what
`open()` does; so does `pinHere` on an excluded screen.

### In pin mode

- **The comment sheet** lowers to a bar (drag its handle down) to show the whole screen and move the
  pin. × asks before discarding a typed comment.
- **Drag to scroll:** a drag before the pin drops hands the screen back, so the person can scroll
  first and then tap pintiv's pin.
- **Pins** (when the project turns them on): the pins already left on this screen show, numbered,
  with a ‹ n of N › stepper. Tapping one opens its thread: the comment, its status, upvotes and
  replies. Edge markers ("↑ 2 above", "↓ 1 below") lead to pins scrolled off screen, and Filters
  narrows them: Show (All or Mine), app version, when, status and type.
- **Drawing** (when the project turns it on): arrow, box, pen, highlight and hide, in four colors,
  with undo. Hide is painted black into the screenshot on the device.
- **Similar feedback** (when the project turns it on): from 12 characters, the comment sheet shows
  up to 3 similar items from the same screen, which the person can upvote instead of sending.

A dropped pin remembers the view it points at, so everyone's pins stay on the same views as the
layout or the scroll changes. Give the views people comment on (rows, buttons, cards) resource IDs,
or Compose test tags with `pintiv-compose`, for the best results.

### The floating button, turning pintiv off, and the theme

```kotlin
Pintiv.isFloatingButtonEnabled = true   // pintiv's draggable button on every screen; off by default
Pintiv.isEnabled = false                // open() does nothing and the button hides; true by default
Pintiv.setTheme(PintivTheme(primary = 0xFF006A60.toInt())) // pintiv's colors, from the next open()
```

From Java: `Pintiv.setFloatingButtonEnabled(true)` and `Pintiv.setEnabled(false)`. The floating
button hides on excluded screens, while feedback is open and when the project turns feedback off.
The feedback UI uses its own colors and never reads your app's theme; every `PintivTheme` color has
a default.

## In-app features

Each project turns these on in pintiv's dashboard (In-app features), for everyone, for testers
only, or not at all, with no app update. New projects start with drawing, My feedback and the
screenshot prompt on, and similar feedback, pins and shake off. Testers are a debug build of the
app, a build configured with `PintivApiHost.STAGING`, or a user whose identity token says
`"tester": true`. Until the settings are read, a feature is off; the screenshot prompt and shake
read them when they fire.

| Setting | What it turns on |
| --- | --- |
| Drawing | The drawing tools in pin mode. |
| Similar feedback | Similar items under the comment, from the same screen. |
| Pins | Everyone's pins in pin mode, their threads, upvotes, replies and filters. |
| My feedback | "My feedback" in the chooser: the person's own feedback, its status, the team's replies (a badge for new ones) and "Fixed in" a version. |
| Screenshot prompt | Android 14 and later: after a system screenshot, a banner offers to send feedback for 6 seconds, with pintiv's own masked capture. The screenshot file is never read. |
| Shake | Shaking the device opens feedback, while an activity is resumed (no permission needed). Before this launch has read the settings, pintiv listens unless an earlier launch's settings said off. |

The project's settings can also turn off the intro tour and "Powered by pintiv" (a line under the
chooser, the comment sheet and My feedback).

## The intro tour

A few tips, once per install: from the third visit (a launch, or a return after 30 minutes away),
where to find Send feedback in your app; then, the first times, how pin mode works. Point the first
tip at your own Send feedback button:

```kotlin
Pintiv.tour.anchor(sendFeedbackButton)       // Views; held weakly, null clears it
Button(onClick = { Pintiv.open() }, modifier = Modifier.pintivTourAnchor()) { Text("Send feedback") } // Compose
```

Without an anchor, the tip shows the words the project's settings give (for example "Profile › Send
feedback"), if any. `Pintiv.tour.show()` shows the pin mode tips again.

## Masking

Masking is on by default. pintiv paints a solid box over private content in memory, before the
screenshot is shown, kept or sent. If the masks can't be worked out safely, there is no screenshot
and feedback goes text-only. The screenshot is never written to disk.

Masked without any code:

- password text fields: an `EditText` (or any `TextView`) with a password input type, or a
  `PasswordTransformationMethod`;
- every `WebView`, whole;
- Compose password fields (`TextField` with `PasswordVisualTransformation`, `SecureTextField`, or a
  field with a password content type), with `pintiv-compose`. Without it, every Compose view is
  masked whole;
- Flutter views, whole.

A window with `FLAG_SECURE` is never captured: feedback there is text-only. pintiv never bypasses it.

Mark other views private:

```kotlin
import dev.pintiv.feedback.core.pintivMasked

accountCard.pintivMasked = true   // the view and everything inside it, in every capture
helpWebView.pintivMasked = false  // opts a web view out of the default mask; nothing else
```

```java
PintivMasking.setPintivMasked(accountCard, true);
```

In Compose, with `pintiv-compose`:

```kotlin
import dev.pintiv.feedback.compose.pintivMask

Card(modifier = Modifier.fillMaxWidth().pintivMask()) {
    Text(accountNumber)
}
```

`pintivMask(masked = false)` adds no mask, for a mask that is conditional; it unmasks nothing.
A password field whose "show password" toggle reveals the text stays masked only if it declares a
password content type; otherwise mark it with `pintivMask()`. `SurfaceView` and `TextureView`
content (video, maps, GL) is copied separately: mark it private if it can show the user's data.

To turn screenshots off everywhere, set `PintivSettings.isCaptureEnabled = false`
(`dev.pintiv.feedback.core`): feedback then goes on text-only.

### Excluding screens

On an excluded screen pintiv never captures: feedback there is text-only, and the floating button
hides.

```kotlin
Pintiv.excludeScreens("CheckoutActivity", "settings")

override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    Pintiv.setScreen("settings")
}
```

Names match activity class names or names given with `Pintiv.setScreen`. Each call to
`excludeScreens` replaces the previous list; the project's settings on the server can exclude more
screens, and both lists apply. In a single-activity app, call `setScreen` when the destination
changes. The screen name is sent with the feedback as its screen ID.

## Identify the user, and reset

If your app has its own signed-in users, identify them with a token your backend makes:

```kotlin
Pintiv.identify(token)
```

The token is a JWT signed with one of the project's identity secrets, living an hour at most. Make it
on your backend, never in the app. The SDK keeps it in memory only; `null` forgets it.

`Pintiv.setContext(map)` adds key-value context to each new feedback: at most 20 entries, keys and
values at most 100 characters, anything beyond dropped. Kept in memory only. Put no secrets or
personal data in it.

Call `Pintiv.reset()` when the user signs out of your app. It clears the identity token, the
context, the feedback sign-in session (also revoked on the server), any unsent draft and the pins'
filters, closes an open feedback flow (and the chooser, "Go to the screen", My feedback and the
screenshot prompt), starts the intro tour over, and makes a new installation ID, so nothing sent
afterwards links back to the user before.

## Sign-in for updates

In the feedback composer, people can sign in to get updates on their feedback, with the methods the
project turns on: an emailed code needs nothing from your app. Google opens a Custom Tab, and the
browser comes back to your project's return URL (set in pintiv's dashboard, for example
`com.example.app://pintiv-auth`). pintiv declares the activity that receives it, unexported and with
no intent filter; add the filter for your return URL in your app's manifest:

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">
    <application ...>
        <activity
            android:name="dev.pintiv.feedback.net.PintivAuthRedirectActivity"
            android:exported="true"
            tools:replace="android:exported">
            <intent-filter>
                <action android:name="android.intent.action.VIEW" />
                <category android:name="android.intent.category.DEFAULT" />
                <category android:name="android.intent.category.BROWSABLE" />
                <data android:scheme="com.example.app" android:host="pintiv-auth" />
            </intent-filter>
        </activity>
    </application>
</manifest>
```

pintiv offers Google only when the project's settings name the return URL's scheme and your manifest
routes `<scheme>://pintiv-auth` to this activity; otherwise it offers email only (debug builds log
why). An `https` return URL can't be checked this way, so Google isn't offered for it.

### Keep pintiv's file out of backups

The session token is kept encrypted (AES-GCM, with an Android Keystore key that never leaves the
device) in `shared_prefs/pintiv_sdk.xml`, the only file pintiv writes. A restored copy can't be
decrypted on another device and is discarded, but it's cleaner to leave it out:

```xml
<!-- res/xml/data_extraction_rules.xml (Android 12 and later) -->
<data-extraction-rules>
    <cloud-backup>
        <exclude domain="sharedpref" path="pintiv_sdk.xml" />
    </cloud-backup>
    <device-transfer>
        <exclude domain="sharedpref" path="pintiv_sdk.xml" />
    </device-transfer>
</data-extraction-rules>
```

```xml
<!-- res/xml/backup_rules.xml (Android 11 and earlier) -->
<full-backup-content>
    <exclude domain="sharedpref" path="pintiv_sdk.xml" />
</full-backup-content>
```

```xml
<application
    android:dataExtractionRules="@xml/data_extraction_rules"
    android:fullBackupContent="@xml/backup_rules"
    ... >
```

If your app already has these files, add the `exclude` lines to them.

## Events

`Pintiv.onEvent` sets one handler for pintiv's events (`PintivEvent`), called on the main thread.
Events are counts only: an event carries its kind and nothing about the user, the screen's content
or the comment. New events may be added, so give a `when` an `else` branch.

```kotlin
Pintiv.onEvent { event -> Log.i("ExampleApp", "pintiv event ${event.eventName}") }
Pintiv.onEventWithProperties { event, properties -> Log.i("ExampleApp", "${event.eventName} ${properties.entry}") }
```

`onEventWithProperties` gets the same events with their `PintivEventProperties`: counts and short
labels only, such as `entry` (how feedback opened: `open`, `point_out` or `pin_here`), `tool` or the
tour's `tip`. Never text.

## Privacy

### What is sent

All the SDK's own requests go over HTTPS to the server picked with `apiHost`, with no cookies and no
HTTP cache. Each carries the project key, the installation's random install ID, a `User-Agent` of
`pintiv-android/<version>` (instead of the platform's, which names the device) and an
`X-Pintiv-Build` header: `debug` (a debuggable app), `internal` (`STAGING`) or `store`.

- **Project settings**: when feedback opens (kept 10 minutes); for the intro tour's words, at most
  once a launch from the second visit, when no anchor is set and none were read in the last day;
  and on a system screenshot or a shake when none are in memory. They send the platform
  (`android`), the SDK version and the app's package name. Nothing about the device, the OS version
  or the user.
- **A submission**, when the user sends:
  - the comment, and the feedback type when the user picked one;
  - whether the person asked for updates on it, when they signed in for them;
  - the screen name (from `setScreen`, or the activity's class name), or null;
  - the app's version name and version code, the platform, the Android version, the device's
    manufacturer and model (for example `Google Pixel 8`), the SDK version and the locale;
  - the context from `setContext`, when set;
  - with a screenshot only: the masked JPEG, the pin's position, and the capture's size,
    orientation, scale, insets and whether the keyboard was up; the pin's anchor (the view's
    resource ID name, Compose test tag or view-tree path of class names and positions, its
    scrolling container's path and offset: never text or values, at most 1 KB); and the marks
    drawn (each tool, color and points). Hidden areas are painted into the JPEG, not sent apart;
  - the identity token from `identify` and the sign-in session, when there are any.
- **Similar feedback**, when the project turns it on: once the comment has 12 characters, after a
  short pause, the comment typed so far and the screen name, to find similar items, even if the
  feedback is never sent. Not stored by the SDK.
- **Pins and My feedback**, when the project turns them on: the screen name and the filters chosen,
  to list the screen's pins; opening a thread, an upvote, a reply's text; the list of the person's
  own feedback, its screenshots' thumbnails (from the API's own server only) and "seen" for an
  item.
- The similar-feedback, pins and My feedback requests also carry the identity token and the
  sign-in session, when there are any: the server finds "Mine" and My feedback by them and the
  install ID.
- **Sign-in**, only when the user signs in: the email address and the code they type; for Google,
  the provider gives pintiv the email address and, when it has one, the person's name. Google's
  sign-in opens pintiv's server in a Custom Tab, with the project key and the install ID in the
  link: that page load is the browser's, with its own `User-Agent` and cookies.

The user can hide more areas of the screenshot before sending, or remove it and send text only.

### What is never sent

- Unmasked pixels: masks are painted in memory before the screenshot is shown, kept or sent. If
  drawing or masking fails, there is no screenshot.
- `FLAG_SECURE` windows, pintiv's own UI, and excluded screens.
- The system screenshot the screenshot prompt follows: pintiv learns only that one was taken.
- Files, photos, contacts, location, the clipboard, the advertising ID or `ANDROID_ID`: the SDK
  uses none of these APIs. Shake reads the accelerometer, on the device only.
- Anything in `onEvent` beyond the event's kind. pintiv has no tracking or advertising code.
- Anything to the ideas board: its link opens in a Custom Tab exactly as set in the dashboard.
  pintiv adds no parameters, cookies or data. Like any web page, the board's site sees what a
  browser sends.

### What the SDK keeps on the device

- **`shared_prefs/pintiv_sdk.xml`**, the only file pintiv writes:
  - the sign-in session (its token, the sign-in method and the signed-in email address),
    encrypted, only after the user signs in, and the random install ID (one per server; not a
    device or advertising identifier);
  - the intro tour's state: the visits counted, the tips seen, and the project's tour settings
    (with the project key and server they belong to);
  - the pintiv pin's side and height, and whether the project's settings last said shake is off.
  `reset()` deletes the session, replaces the ID and starts the tour over; the pin's place and the
  shake answer stay.
- **In memory only**: the screenshot, the unsent draft (until it is sent, discarded or 24 hours
  old), the identity token, the context, the cached project settings and the pins' filters (also in
  the activity's saved state, so they survive the app being stopped in the background).

The SDK's manifest adds the `INTERNET` permission and `DETECT_SCREEN_CAPTURE` (a normal permission,
granted at install, for the screenshot prompt), and nothing else your app must declare.

## Support

Questions and problems: support@pintiv.com.

## License

Copyright 2026 pintiv. Licensed under the Apache License, Version 2.0: see [LICENSE](LICENSE) and
[NOTICE](NOTICE).
