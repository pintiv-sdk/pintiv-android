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
    implementation("com.pintiv:pintiv:0.4.0")
    // Jetpack Compose apps, also:
    implementation("com.pintiv:pintiv-compose:0.4.0")
}
```

Or in Groovy (`app/build.gradle`): `implementation 'com.pintiv:pintiv:0.4.0'`.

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

Releases follow [Semantic Versioning](https://semver.org) (`0.4.0`, `0.4.1`, …). Before 1.0.0 a
minor release (`0.5.0`) may change the public API; patch releases never do. Each release's changes
are in [CHANGELOG.md](CHANGELOG.md). A version on Maven Central never changes.

## Quick start

Call `Pintiv.configure` once, from `Application.onCreate`:

```kotlin
import android.app.Application
import dev.pintiv.feedback.Pintiv

class ExampleApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Pintiv.configure(this, "pk_test_...") // stores settings: no network, file or thread in the call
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
sendFeedbackButton.setOnClickListener { Pintiv.feedback(it) }
Pintiv.isFloatingButtonEnabled = true // or pintiv's own button (off by default)
```

Every `Pintiv` method may be called from any thread, never throws and never crashes your app: a
failure is dropped (debug builds log it).

## Configure

`configure` stores the project key and the server, and registers activity lifecycle callbacks:
no network, no file and no thread in the call. On the main thread's next turn, pintiv reads its small
settings file off the main thread (the intro tour's state), and looks at the offline reports' folder
on a short-lived background thread. Only when reports wait does it watch the network (a
`ConnectivityManager` callback) and upload them. Until feedback opens, the only other work is what
the project's features ask for (see "In-app features"): the intro tour's tips, the screenshot
prompt's callback (Android 14 and later) and the shake listener while an activity is resumed.
Calling it again replaces the key and the server.

`configure` also takes `haptics` (on by default): `Pintiv.configure(this, key, haptics = false)`
turns off pintiv's few haptic moments (a pin dropping, feedback sent, …). The phone's own
touch-feedback setting turns them off too.

And `usageAnalytics` (on by default): pintiv's anonymous counts of its own feedback flow (see "What
pintiv counts" under "Privacy"). `Pintiv.configure(this, key, usageAnalytics = false)` sends none.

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

Call `Pintiv.feedback()` from every "Send feedback" button in your app. What it does is set in pintiv's
dashboard (Settings › General › Send feedback buttons), with no app update: the app picks it up the
next time feedback opens.

```kotlin
sendFeedback.setOnClickListener { Pintiv.feedback(it) }                          // follows the default
settingsRow.setOnClickListener { Pintiv.feedback(it, placement = "settings") }  // a named button
```

From Java: `Pintiv.feedback(view)`, `Pintiv.feedback(view, "settings")`. With Compose,
`Modifier.pintivFeedbackButton("settings")` (`com.pintiv:pintiv-compose`) makes content a Send
feedback button; in a Material `Button`, call `Pintiv.feedback(placement = "settings")` from `onClick`.

`from` is the button: pin mode spreads from it, or pintiv's pin flies from it. `placement` names the
button (1 to 40 letters, digits, `_`, `-` or `.`), so the dashboard can set it apart. A button without
a name follows the default, and so does a name that doesn't fit (debug builds log a warning). The
dashboard asks two questions, for the default and for each named button:

- **Where are your buttons?** *On the screens people comment on*: the pin drops on the screen they're
  on, right away. Or *in a menu, tab bar or settings*: pintiv's pin follows them to the screen they
  want, and they tap it there.
- **Ask first?** A short menu before pointing: "Point out something" (which then does what the first
  answer says) and, with an ideas board link, the ideas board.

pintiv's floating button and shake always point at the screen the person is on, and never ask first.

Feedback mode captures the screen (masked, in memory), shows it frozen, and lets the user place a pin
and write a comment. On an excluded screen, or when no screenshot can be taken, feedback is text-only.

The first `feedback()` fetches the project's settings from the server (waiting up to 3 seconds). Every
later one asks for them again, so a change made in pintiv's settings shows the next time feedback
opens: it waits up to 600 ms for the answer, then opens with the settings it has (an answer that comes
later is used by the next open). The app coming back to the foreground asks again for settings a
minute old or more, in the background. The requests are bounded (none within 5 seconds of the last,
60 an hour at most, one at a time, each dropped after 10 seconds), and a failure keeps the settings in
use. A named button's open sends its name, and the current screen's name, on that same request. When
the project turns feedback off there, `feedback()` does nothing and the floating button hides. It also
does nothing when pintiv isn't configured, is turned off, or no activity is resumed.

In feedback mode the screenshot keeps its true colors under a light pintiv tint, framed by a pintiv
border; both come from the project's settings and are drawn on screen only, never in the image that
is sent. The status bar hides while the frozen screen shows (Android 11 and later), so × and "No
screenshot" sit in its strip, and they fade while a finger is down. Dragging the pin shows a
magnifier (1.6×) above the finger.

### The menu (Ask first)

With Ask first on, a bottom sheet shows first. "Point out something" either starts feedback mode on
this screen, or shows pintiv's pin with a hint ("Go to the screen"): the person goes to the screen
they want (the app stays usable) and taps the pin, which opens feedback mode there. The pin can be
dragged to either side and stays until its ✕: it comes back after each send, and while it waits, a
Send feedback button is a tap on it. Turning pintiv off, `reset()` or another key also ends it. "My
feedback" (when the project turns it on) lists the person's own feedback. "Explore ideas" opens the
project's ideas board (an `https` link) in a Custom Tab, or the browser, with nothing added to the
link. A tap outside, swiping down, Close and back close the sheet.

The sheets and the comment field follow the system's font size, and the system's dark theme (the
comment field only while the app keeps pintiv's default colors).

### The other calls

| Call | What it opens |
| --- | --- |
| `Pintiv.open()` | `Pintiv.feedback()`: no button, no name. |
| `Pintiv.pinHere(from = view)` | Fixed: use `feedback` to let the dashboard decide. Pin mode on this screen straight away, spreading from `view`. |
| `Pintiv.pointOut(from = view)` | Fixed: use `feedback` to let the dashboard decide. "Go to the screen" straight away, with no sheet: pintiv's pin flies from `view` (or fades in). |

When the project has pins off, `pinHere` and `pointOut` open feedback as the project's older "Send
feedback button" setting says; so does `pinHere` on an excluded screen. With a pintiv server older than
Send feedback buttons, `feedback()` follows that setting too.

### In pin mode

- **The comment field** rides on the keyboard: a tap drops the pin and opens it, with chips for the
  screenshot, images and updates (and Draw, when the project turns drawing on, and ⋯ for the
  feedback type) above a rounded field and a round Send. Enter adds a line; Send sends. × and back
  ask before discarding a typed comment.
- **After a send** pin mode stays on: the sent pin stays on the frozen screen, and "Sent" shows with
  Undo while the comment is held, 5 seconds (20 with a screen reader on), before it uploads (the
  next pin, or removing the screenshot, sends it at once). Undo puts it back in the field and
  nothing is sent. Done ends pin mode ("Tap anywhere to comment again"). With no screenshot
  (text-only), Send sends at once and feedback ends as before.
- **Removing the screenshot** asks first ("Send without the screenshot?"): Keep it (the default),
  Hide part, or Remove anyway.
- **Images:** up to 3 per comment, from the system Photo Picker (see "Images" under "Privacy").
- **Drag to scroll:** a drag before the pin drops hands the screen back, so the person can scroll
  first and then tap pintiv's pin.
- **Pins** (when the project turns them on): the pins already left on this screen show, numbered,
  with a ‹ n of N › stepper. Tapping one opens its thread card: the author, the comment, its images,
  its status and replies, with Reply at the bottom. Reactions (👍 👀 ❤️ 🎉 😂) show once given,
  yours outlined; 👍 is the upvote. Edge markers ("↑ 2 above", "↓ 1 below") lead to pins scrolled off screen, and Filters
  narrows them: Show (All or Mine), app version, when, status and type.
- **Drawing** (when the project turns it on): arrow, box, pen, highlight and hide, in four colors,
  with undo. Hide is painted black into the screenshot on the device.
- **Similar feedback** (when the project turns it on): from 12 characters, a line above the comment
  field shows the closest similar item from the same screen, which the person can upvote instead of
  sending.

A dropped pin remembers the view it points at, so everyone's pins stay on the same views as the
layout or the scroll changes. Give the views people comment on (rows, buttons, cards) resource IDs,
or Compose test tags with `pintiv-compose`, for the best results.

### The floating button, turning pintiv off, and the theme

```kotlin
Pintiv.isFloatingButtonEnabled = true   // pintiv's draggable button on every screen; off by default
Pintiv.isEnabled = false                // feedback() does nothing and the button hides; true by default
Pintiv.setTheme(PintivTheme(primary = 0xFF006A60.toInt())) // pintiv's colors, from the next open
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
| Similar feedback | The closest similar item, from the same screen, above the comment field. |
| Pins | Everyone's pins in pin mode, their threads, upvotes, reactions, replies and filters. |
| My feedback | "My feedback" in the chooser: the person's own feedback, its status, the team's replies (a badge for new ones) and "Fixed in" a version. |
| Screenshot prompt | Android 14 and later: after a system screenshot, a banner offers to send feedback for 6 seconds, with pintiv's own masked capture. The screenshot file is never read. |
| Shake | Shaking the device opens feedback, while an activity is resumed (no permission needed). Before this launch has read the settings, pintiv listens unless an earlier launch's settings said off. |

The project's settings can also turn off the intro tour and "Powered by pintiv" (a line under the
chooser, the comment field and My feedback).

## The intro tour

A few tips, once per install: from the third visit (a launch, or a return after 30 minutes away),
where to find Send feedback in your app; then, the first times, how pin mode works. Point the first
tip at your own Send feedback button:

```kotlin
Pintiv.tour.anchor(sendFeedbackButton)       // Views; held weakly, null clears it
Button(onClick = { Pintiv.feedback() }, modifier = Modifier.pintivTourAnchor()) { Text("Send feedback") } // Compose
```

Without an anchor, the tip shows the words the project's settings give (for example "Profile › Send
feedback"), if any. `Pintiv.tour.show()` shows the pin mode tips again.

## Masking

Masking is on by default. pintiv paints a solid box over private content in memory, before the
screenshot is shown, kept or sent. If the masks can't be worked out safely, there is no screenshot
and feedback goes text-only. The screenshot is written to disk only masked, and only for a report
saved with no connection (see "Offline reports").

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
context, the feedback sign-in session (also revoked on the server), any unsent draft, the reports
saved offline (and the key that hashes the user for them) and the pins' filters, closes an open
feedback flow (and the chooser, "Go to the screen", My feedback and the screenshot prompt), starts the intro tour over, and makes a new installation ID, so nothing sent
afterwards links back to the user before.

## Sign-in for updates

With the comment field's Updates chip, people can sign in to get updates on their feedback, with the methods the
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
device) in `shared_prefs/pintiv_sdk.xml`. (The only other files pintiv writes, the reports saved
offline, are in `no_backup/pintiv/outbox`, which Android never backs up.) A restored copy of
`pintiv_sdk.xml` can't be decrypted on another device and is discarded, but it's cleaner to leave
it out:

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
or the comment's text. New events may be added, so give a `when` an `else` branch (0.4.0 added
16; see the CHANGELOG).

```kotlin
Pintiv.onEvent { event -> Log.i("ExampleApp", "pintiv event ${event.eventName}") }
Pintiv.onEventWithProperties { event, properties -> Log.i("ExampleApp", "${event.eventName} ${properties.entry}") }
```

`onEventWithProperties` gets the same events with their `PintivEventProperties`: counts and short
labels only, such as `entry` (how feedback opened: `open`, `point_out`, `pin_here` or `placement`,
a named Send feedback button, with `placementNamed` true; never its name), `tool`, the tour's
`tip`, a sent comment's `charsBucket` (its length as a bucket) and `imagesCount`, or a reaction's
`emoji` (a fixed key such as `eyes`). Never text.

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
  When a named Send feedback button opened it (`feedback(from, placement)`), that request also
  carries the button's name and the current screen's name (from `setScreen`, or the activity's class
  name), which the server keeps as the button's last use (live keys only).
- **A submission**, when the user sends (in pin mode, once the comment's Undo time is over; a
  comment undone is never sent):
  - the comment, and the feedback type when the user picked one;
  - the images the person added (up to 3; see "Images" below);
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
  to list the screen's pins; opening a thread, an upvote, a reaction added or taken back, a reply's
  text; the list of the person's own feedback, its screenshots' thumbnails and the images on their
  own comments and replies (both from the API's own server only) and "seen" for an item.
- The similar-feedback, pins and My feedback requests also carry the identity token and the
  sign-in session, when there are any: the server finds "Mine" and My feedback by them and the
  install ID.
- **Sign-in**, only when the user signs in: the email address and the code they type; for Google,
  the provider gives pintiv the email address and, when it has one, the person's name. Google's
  sign-in opens pintiv's server in a Custom Tab, with the project key and the install ID in the
  link: that page load is the browser's, with its own `User-Agent` and cookies.

- **Anonymous counts** of the feedback flow (unless `usageAnalytics = false`): see "What pintiv
  counts" below.

The user can hide more areas of the screenshot before sending, or remove it and send text only.

### Images

The images on a comment come from the system Photo Picker: on Android 13 and later, Google Play
services' backport of it on older versions, or else the system's document picker for images. None
needs a storage permission: the app gets the images the person chose, and nothing else. Each is
shrunk to at most 1280 px on its long side and re-encoded as a JPEG on pintiv's background thread,
which leaves out every metadata block (EXIF, GPS), and is held in memory until it's sent (or saved
with an offline report).

### Offline reports

With no connection, Send saves the report on the device, in `no_backup/pintiv/outbox`
(app-private, never backed up): the request as it was first sent (the comment, the pin, the
context), the masked screenshot and the images, with its idempotency key, when it was made, the
project key, the server, the install ID, and one-way hashes (HMAC-SHA256, with a key kept in the
Android Keystore) of the identified user and of who signed in for updates; never a token. It sends
itself when the connection is back, only for the same user, and is deleted once sent. My feedback
lists the waiting ones under "Waiting to send", with Discard.

At most 10 reports or 50 MB are kept (the oldest goes first), each for 7 days at most. They are
also deleted on Discard, on `reset()` and the feedback sign-out. A report saved for another server
with the same project key is deleted at the next send. One saved with another project key is sent
only if the app uses that key again; otherwise it goes after 7 days, on `reset()` or the feedback
sign-out. They send while the app's process runs: no WorkManager and no background job.

### What pintiv counts

Unless the app opts out, the SDK sends pintiv anonymous counts of its own feedback flow, so pintiv
can see where people stop and how long each step takes (`POST /v1/sdk/events`, to the `apiHost`
server). Nothing is sent at `configure`, and nothing at all while `isEnabled` is false.

- **Which steps:** the events `onEvent` gives the app (feedback opened, pin placed, comment field
  opened, Send tapped, sent, undone, cancelled, an image attached, a thread opened, a reaction, a
  report saved offline, a tour tip shown, …), each with the
  time it happened. While feedback is open, each also says how many milliseconds since it opened,
  how it was opened (`button` for `feedback()` without a name, `open()` and the floating button, `placement` for a named button (never its name), `shake`, `pin_here`,
  `point_out` or `other`) and whether it has a screenshot (`0` or `1` screens). Cancel and Discard
  say the step feedback was left at (`pin`, `comment`, `draw` or `sending`). A few events carry a
  count or a fixed value: the pins shown, the drawing tool, the tour tip, how long a saved report
  waited, why one was deleted, a sent comment's length as a bucket (`1-19` to `200+`, never the
  text), how many images it had and whether the screenshot was kept, the images attached, a
  reaction's fixed key.
- **The random install ID:** each batch carries the project key, the platform, the SDK version, the
  app's package name and the same random install ID as every other request (a UUID made by the
  SDK, not a device or advertising identifier). pintiv's analytics get only a one-way hash of it
  with the app's ID, so one installation's counts can be grouped without saying whose they are; no
  IP address or location is passed on. `reset()` gives the install a new ID and drops the counts
  not yet sent.
- **Never:** comment or reply text, screenshots, images, screen names, the context, user IDs, the identity
  token, the sign-in session, email addresses or names.
- **How:** kept in memory only (at most 100 waiting; past that the oldest go; nothing on disk),
  sent on pintiv's own background thread in batches of at most 50: every 10 seconds while some
  wait, when feedback closes and when the app goes to the background. While feedback is open they
  wait for it to close, so one flow goes as one batch; before anything asked feedback to open in
  this launch they wait too (no request at app launch). A batch that fails is tried once more,
  then dropped. At most 60 requests an hour, and the server's `Retry-After` is honored. No new
  permission, no WorkManager.
- **The opt-out:** `Pintiv.configure(this, key, usageAnalytics = false)` sends none (from Java:
  `Pintiv.configure(this, key, PintivApiHost.PRODUCTION, true, false)`). On by default. Another key
  or server drops the counts not yet sent.

### What is never sent

- Unmasked pixels: masks are painted in memory before the screenshot is shown, kept or sent. If
  drawing or masking fails, there is no screenshot.
- `FLAG_SECURE` windows, pintiv's own UI, and excluded screens.
- The system screenshot the screenshot prompt follows: pintiv learns only that one was taken.
- Files, photos, contacts, location, the clipboard, the advertising ID or `ANDROID_ID`: the SDK
  uses none of these APIs. The only images it reads are the ones the person picks for a comment in
  the system Photo Picker. Shake reads the accelerometer, on the device only.
- Anything in `onEvent` beyond the event's kind and its counts. pintiv has no tracking or
  advertising code.
- Anything to the ideas board: its link opens in a Custom Tab exactly as set in the dashboard.
  pintiv adds no parameters, cookies or data. Like any web page, the board's site sees what a
  browser sends.

### What the SDK keeps on the device

- **`shared_prefs/pintiv_sdk.xml`**:
  - the sign-in session (its token, the sign-in method and the signed-in email address),
    encrypted, only after the user signs in, and the random install ID (one per server; not a
    device or advertising identifier);
  - the intro tour's state: the visits counted, the tips seen, and the project's tour settings
    (with the project key and server they belong to);
  - the pintiv pin's side and height, and whether the project's settings last said shake is off.
  `reset()` deletes the session, replaces the ID and starts the tour over; the pin's place and the
  shake answer stay.
- **`no_backup/pintiv/outbox`**, the only other files pintiv writes: reports sent with no
  connection, with their masked screenshot and images, until they are sent (see "Offline
  reports"). Their hashing key stays in the Android Keystore; `reset()` deletes both.
- **In memory only**: the screenshot, the images picked, the unsent draft (until it is sent,
  discarded or 24 hours old), a sent comment while Undo shows, the identity token, the context, the cached project settings and the pins' filters (also in
  the activity's saved state, so they survive the app being stopped in the background).

The SDK's manifest adds the `INTERNET` permission, `DETECT_SCREEN_CAPTURE` (a normal permission,
granted at install, for the screenshot prompt) and `ACCESS_NETWORK_STATE` (a normal permission,
granted at install, for the offline note above Send and for saved reports sending themselves when
the network comes back). It also declares the activity that holds the Photo Picker
(`dev.pintiv.feedback.ui.PintivImagePickerActivity`: not exported, translucent, never shown). There
is nothing else your app must declare. An app may remove `ACCESS_NETWORK_STATE` with
`tools:node="remove"`: the SDK copes without it (the offline note never shows), and saved reports
still send at `configure`, when the app comes to the foreground and when feedback opens.

### Google Play Data safety

For the anonymous counts ("What pintiv counts"), declare **App activity › App interactions**:
collected, not shared, for **Analytics**, not linked to the user's identity (pintiv gets only a
random install ID, hashed), processed ephemerally: no (pintiv keeps the counts), and encrypted in
transit (HTTPS). An app that passes `usageAnalytics = false` leaves this out. What feedback itself
sends (the comment, the masked screenshot, the images, the device facts; see "What is sent") is declared
separately, as the app's own use of pintiv requires.

## Support

Questions and problems: support@pintiv.com.

## License

Copyright 2026 pintiv. Licensed under the Apache License, Version 2.0: see [LICENSE](LICENSE) and
[NOTICE](NOTICE).
