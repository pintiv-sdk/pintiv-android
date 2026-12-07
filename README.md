# pintiv Android SDK

pintiv lets the people who use your app send visual feedback: they tap "Send feedback", drop a pin
on a screenshot of the app (with private views masked) and write a comment. pintiv delivers it to
your team.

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
    implementation("com.pintiv:pintiv:0.2.0")
    // Jetpack Compose apps, also:
    implementation("com.pintiv:pintiv-compose:0.2.0")
}
```

Or in Groovy (`app/build.gradle`): `implementation 'com.pintiv:pintiv:0.2.0'`.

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

Releases follow [Semantic Versioning](https://semver.org) (`0.2.0`, `0.2.1`, …). Before 1.0.0 a
minor release (`0.3.0`) may change the public API; patch releases never do. Each release's changes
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

`configure` stores the project key and the server, and registers activity lifecycle callbacks.
Nothing else runs until feedback opens: no network, no file, no thread. Calling it again replaces the
key and the server.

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
  on this screen, or shows pintiv's pin with a hint: the person goes to the screen they mean (the
  app stays usable) and taps the pin, which opens feedback mode there. The pin's ✕, `open()` again,
  or 10 minutes without a tap removes it. "Explore ideas" opens the project's ideas board (an
  `https` link) in a Custom Tab, or the browser, with nothing added to the link. A tap outside,
  swiping down, Close and back close the sheet.

The sheets follow the system's font size, and the system's dark theme (the comment sheet only while
the app keeps pintiv's default colors).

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
context, the feedback sign-in session (also revoked on the server) and any unsent draft, closes an
open feedback flow, and makes a new installation ID, so nothing sent afterwards links back to the
user before.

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
```

## Privacy

### What is sent

All requests go over HTTPS to the server picked with `apiHost`, with no cookies and no HTTP cache.
Every request carries the project key, the installation's random install ID and a `User-Agent` of
`pintiv-android/<version>` (instead of the platform's, which names the device).

- **Project settings**, when feedback opens: the platform (`android`), the SDK version and the app's
  package name. Nothing about the device, the OS version or the user.
- **A submission**, when the user sends:
  - the comment, and the feedback type when the user picked one;
  - whether the person asked for updates on it, when they signed in for them;
  - the screen name (from `setScreen`, or the activity's class name), or null;
  - the app's version name and version code, the platform, the Android version, the device's
    manufacturer and model (for example `Google Pixel 8`), the SDK version and the locale;
  - the context from `setContext`, when set;
  - with a screenshot only: the masked JPEG, the pin's position, and the capture's size,
    orientation, scale, insets and whether the keyboard was up;
  - the identity token from `identify` and the sign-in session, when there are any.
- **Sign-in**, only when the user signs in: the email address and the code they type; for Google,
  the provider gives pintiv the email address and, when it has one, the person's name.

The user can hide more areas of the screenshot before sending, or remove it and send text only.

### What is never sent

- Unmasked pixels: masks are painted in memory before the screenshot is shown, kept or sent. If
  drawing or masking fails, there is no screenshot.
- `FLAG_SECURE` windows, pintiv's own UI, and excluded screens.
- Files, photos, contacts, location, the clipboard, the advertising ID or `ANDROID_ID`: the SDK
  uses none of these APIs.
- Anything in `onEvent` beyond the event's kind. pintiv has no tracking or advertising code.
- Anything to the ideas board: its link opens in a Custom Tab exactly as set in the dashboard.
  pintiv adds no parameters, cookies or data. Like any web page, the board's site sees what a
  browser sends.

### What the SDK keeps on the device

- **`shared_prefs/pintiv_sdk.xml`**: the sign-in session token, encrypted, only after the user signs
  in, and the random install ID (one per server; not a device or advertising identifier). `reset()`
  deletes the session and replaces the ID.
- **In memory only**: the screenshot, the unsent draft (until it is sent, discarded or 24 hours
  old), the identity token, the context and the cached project settings.

The SDK's manifest adds the `INTERNET` permission, and nothing else your app must declare.

## Support

Questions and problems: support@pintiv.com.

## License

Copyright 2026 pintiv. Licensed under the Apache License, Version 2.0: see [LICENSE](LICENSE) and
[NOTICE](NOTICE).
