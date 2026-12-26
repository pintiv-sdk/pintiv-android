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
    implementation("com.pintiv:pintiv:0.6.1")
    // Jetpack Compose apps, also:
    implementation("com.pintiv:pintiv-compose:0.6.1")
}
```

Or in Groovy (`app/build.gradle`): `implementation 'com.pintiv:pintiv:0.6.1'`.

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

Releases follow [Semantic Versioning](https://semver.org) (`0.6.0`, `0.6.1`, …). Before 1.0.0 a
minor release (`0.6.0`) may change the public API; patch releases never do. Each release's changes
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
settings file off the main thread (the intro tour's state). Nothing is sent at launch: pintiv looks at
the saved feedback's folder (on a short-lived background thread) only once the app has been in the
foreground for 3 seconds, or when feedback opens, whichever comes first. Only when saved feedback waits does it watch the network (a
`ConnectivityManager` callback) and upload them. Until feedback opens, the only other work is what
the project's features ask for (see "Feedback experience"): the intro tour's tips, the screenshot
feedback prompt's callback (Android 14 and later) and the shake listener while an activity is resumed.
And "Is this fixed for you?": about 5 seconds into each session, a short background check (whether
the app identified someone, and one listing of `no_backup/pintiv/fix-mark`) and, only for an
identified person or an install that has sent feedback, one settings request (see "Privacy").
Calling it again replaces the key and the server.

`configure` also takes `haptics` (on by default): `Pintiv.configure(this, key, haptics = false)`
turns off pintiv's few haptic moments (a pin dropping, feedback sent, …). The phone's own
touch-feedback setting turns them off too.

And `usageAnalytics` (on by default): pintiv's anonymous counts of its own feedback flow (see "What
pintiv counts" under "Privacy"). `Pintiv.configure(this, key, usageAnalytics = false)` sends none.

And `diagnostics` (on by default): pintiv's error reports, when pintiv itself hits an error (see
"Error reports" under "Privacy"). `Pintiv.configure(this, key, diagnostics = false)` sends none; pintiv
still keeps its own errors inside pintiv. From Java, `configure(context, key, apiHost, haptics,
usageAnalytics, diagnostics)`.

A new pintiv project gets a sandbox key (`pk_test_...`) at once. Use it while you integrate;
screenshots sent with a sandbox key are deleted after 7 days.

The third parameter, `apiHost`, picks the server. It's an enum, so no other server can be set:

| `PintivApiHost` | Server | For |
| --- | --- | --- |
| `PRODUCTION` (the default) | `https://api.pintiv.com` | The builds people install from Google Play |
| `STAGING` | `https://staging.api.pintiv.com` | Internal builds (testers, internal tracks) |

> **A release build on `STAGING` is not a tester build by itself.** Only a debuggable app, or
> `build = PintivBuild.TESTING`, makes one (App Review's screen capture, features set to testers). A store
> release left on `STAGING` by mistake counts as a Google Play build. Mark the release builds you give
> testers with `build = PintivBuild.TESTING`.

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

### Testing builds on production

Google Play doesn't tell an app which track it was installed from. So by itself, pintiv counts a
release build on the production server as a Google Play build, even when testers installed it from
an internal or closed testing track. To send those builds to production and still have their
feedback show as "Play testing" in the Inbox (counted under tester builds), mark them with
`build = PintivBuild.TESTING`:

| `PintivBuild` | Debuggable app | Release build on `STAGING` | Release build on `PRODUCTION` |
| --- | --- | --- | --- |
| `AUTOMATIC` (the default) | Debug | Google Play | Google Play |
| `TESTING` | Debug | Play testing | Play testing |

Set it from a build type or flavor, for example a `beta` flavor you upload to Play's internal or
closed testing track:

```kotlin
// app/build.gradle.kts
android {
    buildFeatures { buildConfig = true }
    defaultConfig {
        buildConfigField("String", "PINTIV_KEY", "\"<your production project key>\"")
    }
    flavorDimensions += "track"
    productFlavors {
        create("beta") {
            dimension = "track"
            buildConfigField("boolean", "PINTIV_TESTING", "true")
        }
        create("store") {
            dimension = "track"
            buildConfigField("boolean", "PINTIV_TESTING", "false")
        }
    }
}
```

```kotlin
Pintiv.configure(
    this,
    BuildConfig.PINTIV_KEY, // your production project's key
    build = if (BuildConfig.PINTIV_TESTING) PintivBuild.TESTING else PintivBuild.AUTOMATIC,
)
```

From Java: `Pintiv.configure(this, key, PintivApiHost.PRODUCTION, BuildConfig.PINTIV_TESTING ?
PintivBuild.TESTING : PintivBuild.AUTOMATIC)`.

**Never set `TESTING` in the build you publish to everyone.** pintiv treats everyone using a
`TESTING` build as a tester, so they would get tester-only features: App Review's screen capture
and review pins (when App Review is on for the app), and every feature you set to testers only.

Like `apiHost`, each `configure` call says it: a call that leaves it out is `AUTOMATIC`. Calling
`configure` again with another value applies it from that call on: the key, the server, the session
and an open feedback flow stay, and the next settings request asks again for the new build. When
that makes the build start or stop being a tester's, App Review's recording stops until those
settings say otherwise.

## Send feedback buttons

Call `Pintiv.feedback()` from every "Send feedback" button in your app. What it does is set in pintiv's
dashboard (App settings › Buttons & triggers › Feedback buttons), with no app update: the app picks it up the
next time feedback opens.

```kotlin
sendFeedback.setOnClickListener { Pintiv.feedback(it) }                          // follows the default
settingsRow.setOnClickListener { Pintiv.feedback(it, placement = "settings") }  // a named button
```

From Java: `Pintiv.feedback(view)`, `Pintiv.feedback(view, "settings")`. With Compose,
`Modifier.pintivFeedbackButton("settings")` (`com.pintiv:pintiv-compose`) makes content a Send
feedback button; in a Material `Button`, call `Pintiv.feedback(placement = "settings")` from `onClick`.

`from` is the button: pin mode spreads from it, or pintiv's pin flies from it. `placement` is the
button's ID in pintiv (its developer ID: 1 to 40 letters, digits, `_`, `-` or `.`), so the dashboard
can set it apart. A button without a name follows the default, and so does a name that doesn't fit
(debug builds log a warning). The button's ID and what it opens are set in pintiv: a team can set a
button up there before the app uses it (Buttons & triggers › Set up another button), which gives its
developer ID and the one line to add. Names aren't personal data: never put a user's name, email or ID
in one. The dashboard asks two questions, for the default and for each named button:

- **Where are your buttons?** *On the screens people comment on*: the pin drops on the screen they're
  on, right away. Or *in a menu, tab bar or settings*: pintiv's pin follows them to the screen they
  want, and they tap it there.
- **Ask first?** A short menu before pointing: "Point out something" (which then does what the first
  answer says) and, with an Ideas board URL, the ideas board.

pintiv's floating button and shake always point at the screen the person is on, and never ask first.

## Open feedback

`Pintiv.feedback()` (above) opens feedback. Feedback mode captures the screen (masked, in memory), shows it frozen, and lets the user place a pin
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
is sent. The status bar stays as the app has it: × and "No screenshot" sit below it, or in its strip,
clear of the cutout, when the app hid it itself; they fade while a finger is down. Dragging the pin shows a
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
  feedback type) above a rounded field and a round Send. Enter adds a line; Send sends. ×
  keeps a typed comment and never asks (see "Continue your comment" below). Swiping the sheet down (or
  back) with something in it asks "Discard your comment?": Keep it keeps it for the next tap, Discard
  drops it and nothing is offered later.
- **Nudge the pin:** while the comment is written, the dropped pin can be held and dragged; the
  keyboard and the text stay, a dashed outline follows the element under the pin, and letting go keeps
  the new spot. TalkBack's "Move pin" steps it through the nearest elements.
- **Continue your comment:** a comment closed before Send (×, back once the sheet is down, another screen, the app going to
  the background or being ended) is kept for 24 hours, and the next time pin mode opens, "Continue your
  comment?" offers it back with its first line and its screen's name: Continue puts the pin and the
  field back on that screen (on another screen it says "Go to <screen> to continue" and keeps it; a
  dialog or sheet with no name of its own reads "a sheet on <screen>"),
  Discard deletes it. Only for the person who wrote it, under the same project key and server;
  `reset()`, another project or server, and identifying someone else drop it.
- **After a send** pin mode stays on: the sent pin stays on the frozen screen, and "Sent" shows with
  Undo while the comment is held, 5 seconds (20 with a screen reader on), before it uploads (the
  next pin, or removing the screenshot, sends it at once). Undo puts it back in the field and
  nothing is sent. A tap anywhere comments again, and × (top left) ends pin mode. With no screenshot
  (text-only), Send sends at once and feedback ends as before.
- **Removing the screenshot** asks first ("Send without the screenshot?"): Keep it (the default),
  Hide part, or Remove anyway.
- **Images:** up to 3 per comment, from the system Photo Picker (see "Images" under "Privacy").
- **Scroll in pin mode:** before a pin drops, a drag scrolls the app under pin mode, the way it
  would without pintiv (lists, pages, carousels, nested scrolling); a tap still drops a pin. The tint
  stays and the pins move with what they point at; the hint hides until the scroll settles, then the
  screen freezes again where it is, so the next pin and its screenshot are of what shows now. The
  app behind never moves when pin mode opens or closes. While a pin waits for its comment, a drag doesn't scroll.
  TalkBack's scroll actions scroll the app the same way.
- **Pins** (when the project turns them on): the pins already left on this screen show, numbered,
  with a ‹ n of N › stepper. Tapping one opens its thread card: the author, the comment, its images,
  its status and replies, with Reply at the bottom. Reactions (👍 👀 ❤️ 🎉 😂) show once given,
  yours outlined; 👍 is a reaction like the others, on the feedback too. The upvote is its own box
  at the right of the comment (an up chevron over the count, yours outlined): only the box upvotes,
  and its count is apart from the 👍 count. The stepper counts the pins top to bottom (at rest it shows the topmost pin on screen, "–" with none); ‹ and › scroll
  the app so the pin sits near the middle of the screen (at once with Remove animations on) and open its thread.
  Edge markers ("↑ 2 above", "↓ 1 below") count the pins scrolled off screen as the app scrolls, and a tap on one
  brings the nearest pin that way; Filters
  narrows them: Show (All or Mine), app version, when, status and type.
- **Drawing** (when the project turns it on): arrow, box, pen, highlight and hide, in four colors,
  with undo. Hide is painted black into the screenshot on the device.
- **Similar feedback, "Sounds like…"** (when the project turns it on): from 3 words, a band on top of
  the comment sheet shows the closest similar item from the same screen ("Sounds like", its first line,
  "▲ n · Upvote"). Upvote adds the person's vote instead of sending: the comment and its pin go,
  "Upvoted instead. Your text wasn't sent." shows with Undo for 5 seconds, and Undo takes the vote back
  and brings the comment back. Ignoring it and pressing Send works as before.

A dropped pin remembers the view it points at, so everyone's pins stay on the same views as the
layout or the scroll changes. Give the views people comment on (rows, buttons, cards) resource IDs,
or Compose test tags with `pintiv-compose`, for the best results.

### The floating button, turning pintiv off, and the theme

```kotlin
Pintiv.isFloatingButtonEnabled = true   // pintiv's draggable button on every screen; off by default
Pintiv.isEnabled = false                // pintiv stops: nothing more is sent, open feedback closes; true by default
Pintiv.holdsPrompts = true              // pintiv shows nothing on its own (see "Choose when pintiv may ask")
Pintiv.setTheme(PintivTheme(primary = 0xFF006A60.toInt())) // pintiv's colors, from the next open
```

From Java: `Pintiv.setFloatingButtonEnabled(true)` and `Pintiv.setEnabled(false)`. The floating
button hides on excluded screens, while feedback is open and when the project turns feedback off.

`isEnabled = false` is the way to withdraw consent, and it takes effect at once: from that moment the
SDK makes no request at all (no comment, reply, reaction, upvote, edit, similar-feedback text, error
report or usage count; the network layer refuses each one before it's made). Feedback that is open
closes, and so do a tip, the screenshot prompt and the chooser. A comment being written is kept on the
device (offered back as "Continue your comment?" once pintiv is on again), and comments already sent
but still held for Undo are saved on the device for their sender. Nothing saved is sent while it's
false. `feedback()` and `open()` do nothing until it's true again.
The feedback UI uses its own colors and never reads your app's theme; every `PintivTheme` color has
a default.

### Choose when pintiv may ask

pintiv shows a few things nobody opened: "Is this fixed for you?" (after a fix ships, to the person
who reported the problem), the tip pointing at your feedback button, the screenshot feedback prompt
and the "saved feedback sent" pill. Some screens shouldn't be interrupted. Hold them there:

```kotlin
Pintiv.holdsPrompts = true  // a purchase or onboarding screen opens
Pintiv.holdsPrompts = false // it's done: a held "Is this fixed for you?" shows a second later
```

From Java: `Pintiv.setHoldsPrompts(true)`. It's false by default and never kept: each launch starts
at false. While it's true, pintiv shows nothing on its own. What the person opens still opens, the
floating button stays, feedback and usage counts still go, and nothing is deleted. A card already
open stays open: a hold never closes it under someone's finger.

pintiv also waits by itself, with no code, while the app shows something over its screen or the
person is typing: one of the app's dialogs or bottom sheets (Views, Compose or React Native), or a
text field with the keyboard up. Another activity of the app is an ordinary screen; Google Play's
billing activity on top (its purchase flow) holds the ask until the app's own activity is back.
Once nothing holds it, the ask waits one more second and looks again, so it doesn't open between
two screens. A purchase or onboarding screen that is a plain screen, with none of these, is what
`holdsPrompts` is for.

Holding never uses an ask up. An ask that never showed isn't reported as shown, and the server
counts an ask only once it's shown (at most two showings, 24 hours apart): one held to the end of
the session is served again in a later session.

## Feedback experience

Each project turns these on in pintiv's dashboard (App settings › Feedback tools; the screenshot
feedback prompt and shake are in Buttons & triggers), for everyone, for testers
only, or not at all, with no app update. New projects start with drawing, My feedback and the
screenshot feedback prompt on, and similar feedback, pins and shake off. Testers are a debug build of the
app, a build configured with `PintivBuild.TESTING`, or a user whose identity token says
`"tester": true`. Until the settings are read, a feature is off; the screenshot feedback prompt and shake
listen only once settings read on this device (in this launch, or kept from the last one) have them on.

| Setting | What it turns on |
| --- | --- |
| Drawing | The drawing tools in pin mode. |
| Similar feedback | "Sounds like…": the closest similar item, from the same screen, above the comment field, with Upvote instead. |
| Pins | Everyone's pins in pin mode, their threads, upvotes, reactions, replies and filters. |
| My feedback | "My feedback" in the chooser: the person's own feedback, its status, the team's replies (a badge for new ones) and "Fixed in" a version. |
| Screenshot feedback prompt | Android 14 and later: after a system screenshot, a banner offers to send feedback for 6 seconds, with pintiv's own masked capture. The screenshot file is never read. |
| Shake | Shaking the device opens feedback, while an activity is resumed (no permission needed). Before this launch has read the settings, pintiv listens only when the settings kept from an earlier launch said on (never on a device that hasn't read them). |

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
and feedback goes text-only. A screen is written to disk only for feedback on its way or saved with
no connection (see "Offline feedback"), for an answer to "Is this fixed for you?" saved with no
connection, and for a comment kept for "Continue your comment?" (closed before Send, or open when the
app goes to the background; up to 24 hours), all masked as Screenshot privacy says (at "Hide nothing",
only password and one-time-code fields), and in tester builds for App Review's screens waiting to be
sent, always masked.

Masked without any code:

- password text fields: an `EditText` (or any `TextView`) with a password input type (text, number,
  web or visible password, so a password shown by a "show password" toggle stays hidden), or a
  `PasswordTransformationMethod`;
- password, one-time code and card fields: any view whose autofill hints (Android 8 and later) name
  a password, a one-time code, or a card's number, security code or expiry date
  (`View.AUTOFILL_HINT_PASSWORD`, `AUTOFILL_HINT_CREDIT_CARD_NUMBER`, AndroidX's
  `HintConstants.AUTOFILL_HINT_SMS_OTP` and the like, and AndroidX's per-box hints for a code with one box per
  digit, `smsOTPCode1` to `smsOTPCode8`). Android 7 has no autofill hints: there, mark a card or
  one-time-code field with `pintivMasked = true` (a password field is always covered, by its input type);
- every `WebView`, whole;
- Compose password fields (`TextField` with `PasswordVisualTransformation`, `SecureTextField`, or a
  field with a password, one-time code or card content type), with `pintiv-compose`. Without it,
  every Compose view is masked whole;
- Flutter views, whole.

**Password and one-time-code fields are always masked**, at every Screenshot privacy level,
"Hide nothing" included: password input types and `PasswordTransformationMethod`, views whose autofill
hints name a password or a one-time code, and, with `pintiv-compose`, Compose fields with the
`Password` semantics (`PasswordVisualTransformation`, `SecureTextField`) or a password or one-time
code content type. `pintivMasked = false` doesn't unmask them.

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
`pintivMask()` works in any order with other modifiers, `clearAndSetSemantics` included, and covers
what the element and its children draw outside its bounds (with `clearAndSetSemantics` on the same
element, only its own bounds). A password field whose "show password" toggle reveals the text stays
masked only if it declares a password content type; otherwise mark it with `pintivMask()`. A content
type pintiv can't read is masked. `clearAndSetSemantics` on a password, one-time-code or card field
removes what pintiv detects it by: add `pintivMask()` to it.

A child that draws outside a masked view (a parent that doesn't clip its children, as a peeking
carousel does) gets a box of its own. `SurfaceView` content (video, maps, camera, GL) stays black:
Android doesn't let an app see whether a surface is secure (`SurfaceView.setSecure`), so pintiv never
copies one on its own; opt one in with `surfaceView.pintivMasked = false` if it never shows the
user's data. `TextureView` content is copied: mark it private if it can show the user's data.

While the screen moves (a list still scrolling, the keyboard still sliding the screen up), pintiv
waits; if it doesn't settle in time there is no screenshot, never one with a mask in a guessed place.
Private content a View animation moves is covered over the whole area it can draw in. A view a
Transition fades out after its removal isn't seen (Android draws it from an overlay apps can't read). A pop-up window that can't be drawn (on Android 8, a dialog
showing an image only the GPU can draw) is covered whole, and the rest of the screen is kept.

### Screenshot privacy

What is masked is set per app in pintiv's dashboard (App settings › Privacy › Screenshot privacy),
with no app update and no code: the SDK reads it from the settings it fetches when feedback opens,
so a change applies the next time feedback opens.

- **Hide sensitive fields** (the default): passwords, card details and what your app marks private,
  everything above.
- **Hide passwords and card details only**: password, one-time code and card fields, web views (unless
  opted out) and views pintiv can't see into (Flutter, Compose without `pintiv-compose`).
  `pintivMasked = true` and `Modifier.pintivMask()` are ignored; a password field inside such a view
  is still masked.
- **Hide nothing**: pintiv masks only password and one-time-code fields (see above). Card fields, what
  your app marks private, web views, Flutter views and Compose views show as they are. A Compose
  view's password fields are found only with `pintiv-compose`, and those in a Flutter view or a
  web page only with pintiv's Flutter or Capacitor plugin: without it, they aren't masked at this
  level. Feedback saved offline (or on its way) then keeps that screenshot on the device until it is
  sent, and a comment kept for "Continue your comment?" for up to 24 hours.

**With pintiv's Flutter or Capacitor plugin**, the plugin tells the SDK where the password and
one-time-code fields are in its Flutter view or web view, and they are masked at every level. A
view whose plugin doesn't give a complete answer in time (it is busy, or the screen is still
moving) is covered whole, at every level, "Hide nothing" included. Likewise a Compose view that
`pintiv-compose` can't read.

An older server, or a value this version doesn't know, keeps the default. The person sending
feedback can always hide more with Hide, at every level. `PintivCapture.capture` always masks as the
default. No level bypasses `FLAG_SECURE`.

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

Names match activity class names or names given with `Pintiv.setScreen`. A name belongs to the
activity it was given for (from `onCreate`, the one about to resume), and stays that activity's: when
another activity comes in front and goes (a payment screen, an ad, pintiv's own photo picker), the
screen is named, and excluded, again as before. pintiv's own activities never take a name. Each call to
`excludeScreens` replaces the previous list; the project's settings on the server can exclude more
screens, and both lists apply. In a single-activity app, call `setScreen` when the destination
changes. The screen name is sent with the feedback as its screen ID.

The project's settings from the server (its off switch, the screens it excludes and its Screenshot
privacy) are kept on the device from the last time they were read, and apply from the app's first
moment, before this launch's settings arrive. On a device that has never read them (the first launch,
offline), only your app's own `excludeScreens` list applies: exclude sensitive screens in code too.

## Identify the user, and reset

If your app has its own signed-in users, identify them with a token your backend makes:

```kotlin
Pintiv.identify(token)
```

The token is a JWT signed with one of the project's identity secrets, living an hour at most. Make it
on your backend, never in the app. The SDK keeps it in memory only; `null` forgets it.

**Renew the token before it expires.** pintiv doesn't read the token's expiry: call `identify` again
with a new token before the old one runs out (for example when you refresh your own session, or when the
app comes back to the foreground). A new token for the same person (the same `sub`) closes nothing: an
open "Is this fixed for you?" sheet keeps its typed reply. Feedback sent with an expired token isn't
lost: the server's `401` sends `submitFailed` with `reason: identityToken`, the feedback is kept on the
device for the person who wrote it, and it sends as soon as `identify` gives a new token for that same
person (never with anyone else's).

**`sub` is text.** The token's `sub` must be a JSON string of 1 to 255 characters: write a numeric user
ID as text (`"sub": "12345"`, `sub: String(user.id)` in Node). pintiv's server refuses a token whose
`sub` is a number, empty or missing, so its feedback can't be sent as that person; a debug build logs a
warning from `identify` when the token has no text `sub`.

**Getting the identity secret.** In pintiv, open App settings › Privacy › User identification
and choose Generate identity secret (owners and admins). pintiv makes the secret (`pis_…`) and shows it
once: copy it to your server (for example as `PINTIV_IDENTITY_SECRET`), never into the app.
A token signed with it must carry `aud` set to your App ID, shown beside the secret (with
`jsonwebtoken` in Node: `jwt.sign({ sub: String(user.id), name: user.name, email: user.email },
process.env.PINTIV_IDENTITY_SECRET, { algorithm: "HS256", expiresIn: "1h", audience: "<App ID>" })`,
which sets `iat` and `exp` itself); without it the token is refused. To rotate, choose
Generate a new secret: tokens signed with either secret work until you remove the old one, so switch
your server to the new one first, then choose Remove old secret.

With a `name` claim in the token, other people in the app see that person's name on their pins,
threads and replies, as pintiv's dashboard sets it (Names on pins: first name and last initial by
default, the full name, or off), with a round avatar of its first letter. The server decides the
name; the SDK shows it as it comes. People the app doesn't identify show as "App user" (a reply's,
"Another app user"), and "You" and
the team's replies show as before.

With an `email` claim, update emails (the team's replies, a status change) go to that email with no
pintiv sign-in: the Updates switch above the comment field starts on, shown as "Updates ✓". A tap
shows where they go ("Updates go to <email>", "From your <app name> account. Tap to turn off."); a
tap on that turns updates off for this feedback, and a tap on Updates turns them back on. The SDK
asks for this with the token when feedback opens; the email is kept in memory only, for that person,
never logged and never in an event. Without an `email` claim, or for people the app doesn't
identify, pintiv's own sign-in for updates works as before.

`Pintiv.setContext(map)` adds key-value context to each new feedback: at most 20 entries, keys and
values at most 100 characters, anything beyond dropped. Kept in memory only. Put no secrets or
personal data in it.

Call `Pintiv.reset()` when the user signs out of your app. It separates the next person from this
one: it makes a new installation ID, so nothing sent afterwards links back to the user before,
clears the identity token (and where that person's updates went), the context, the feedback sign-in
session (also revoked on the server) and the pins' filters, closes an open feedback flow (its draft is dropped; the chooser, "Go to the
screen", My feedback and the screenshot feedback prompt close too), and starts the intro tour over.

Feedback saved on the device that hasn't been sent yet is kept, and so is a comment held for Undo
when `reset()` runs: each still sends as its sender. An anonymous one goes anonymously, with its own
installation ID; one made by an identified user goes for that user, once they're identified again
(or expires at 7 days); one made in a feedback sign-in goes with that session, or signed out of
pintiv. None is ever listed to the next person. The feedback sign-out keeps them too. To withdraw
consent, set `Pintiv.isEnabled = false`: nothing saved is sent while it's false.

`reset()` does nothing at all only when nothing was set since the last reset (no `identify` with a
token, no non-empty `setContext`, no feedback sign-in) and this install sent or saved no feedback
since (no feedback, pin reply, reaction or upvote): the installation ID, the tour and an open
feedback flow stay.

**Contact email: deprecated.** `PintivNetwork.setContactEmail(...)` is deprecated.
This version still sends the address as the submission's `contactEmail`, until the SDK's next
release; pintiv's server accepts the field and ignores it: it isn't stored, and your
team never sees it. To let your team reply, use an identity token with an `email` claim, or
pintiv's sign-in for updates.

## Sign-in for updates

With the comment field's Updates chip, people can sign in to get updates on their feedback (never
people your app identified with an `email` in the token: theirs go to that email), with the methods the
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
device) in `shared_prefs/pintiv_sdk.xml`. (pintiv's other files are either under `no_backup/pintiv`,
which Android never backs up, or small preference files with no personal data: see "What the SDK keeps
on the device".) A restored copy of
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
`emoji` (a fixed key such as `eyes` for pintiv's five reactions, or the emoji itself for any other:
only an emoji the server took as a reaction, never text a person typed). Never text.

## Privacy

### What is sent

All the SDK's own requests go over HTTPS to the server picked with `apiHost`, with no cookies and no
HTTP cache. Each carries the project key, the installation's random install ID, a `User-Agent` of
`pintiv-android/<version>` (instead of the platform's, which names the device; inside one of pintiv's
cross-platform packages, that package's name and version come first) and an `X-Pintiv-Build` header:
`debug` (a debuggable app), `internal` (`PintivBuild.TESTING`) or `store`. Two exceptions: the error reports
(below) carry only the project key and a fixed `User-Agent` of `pintiv-android/<version>`, even
inside a cross-platform package (no install ID, no `X-Pintiv-Build`), and
the thumbnail of "Is this fixed for you?" (below) carries none of these: only the `User-Agent`.

- **Project settings**: when feedback opens (kept 10 minutes); for the intro tour's words, at most
  once a launch from the second visit, when no anchor is set and none were read in the last day;
  on a system screenshot or a shake when none are in memory; and, while `usageAnalytics` is on and
  `isEnabled` is true, at most once a day in the background, once the app has been in the foreground
  for 3 seconds (never at launch itself), to learn whether "Where users may get stuck" is on (see
  below); when the floating button first shows in a launch, and on every return to the foreground once
  feedback was opened or with the floating button on; and on a return to the foreground when the device
  keeps settings from an earlier launch and none were read yet in this one (so a project turned back on,
  or a trigger turned on, in the dashboard reaches the app). While the app is in the foreground, one request
  is held open to the server's change signal (`GET /v1/sdk/config/changes`, with the project key and
  install ID and the headers every request carries, never the identity token or the sign-in session),
  cancelled when the app goes to the background. They send the platform (`android`), the SDK version, the app's package name, its version
  name and version code (`X-Pintiv-App-Version`, `X-Pintiv-App-Build`), and the identity token and
  the sign-in session when there are any (see "Is this fixed for you?" below). Nothing about the
  device or the OS version.
  When a named Send feedback button opened it (`feedback(from, placement)`), that request also
  carries the button's name and the current screen's name (from `setScreen`, or the activity's class
  name), which the server keeps as the button's last use (live keys only).
- **The feedback**, when the user sends (in pin mode, once the comment's Undo time is over; a
  comment undone, or deleted during that time, is never sent; one still held when `reset()` runs is
  sent later, as the person who wrote it):
  - the comment, and the feedback type when the user picked one;
  - the images the person added (up to 3; see "Images" below);
  - whether the person asked for updates on it, when they signed in for them;
  - the screen name (from `setScreen`, or the activity's class name), or null; on a dialog or bottom
    sheet with no name of its own, the screen's name and `/Dialog<…>` with the first resource ID, test
    tag or `testID` in it, or `/Dialog` alone when it has none (at most 100 characters in all; never its
    text). Similar feedback and the pins use the same key; on such a sheet, the pins of the screen under
    it are asked for too;
  - the app's version name and version code, the platform, the Android version, the device's
    manufacturer and model (for example `Google Pixel 8`), the SDK version and the locale;
  - the context from `setContext`, when set;
  - with a screenshot only: the masked JPEG, the pin's position, and the capture's size,
    orientation, scale, insets and whether the keyboard was up; the Screenshot privacy level it
    was masked at (counted by pintiv, not stored); the pin's anchor (the view's
    resource ID name, Compose test tag or view-tree path of class names and positions, its
    scrolling container's path and offset: never text or values, at most 1 KB); and the marks
    drawn (each tool, color and points). Hidden areas are painted into the JPEG, not sent apart;
  - the identity token from `identify` and the sign-in session, when there are any.
- **Similar feedback**, when the project turns it on: once the comment has 3 words, after a
  short pause, the comment typed so far and the screen name, to find similar items, even if the
  feedback is never sent. Not stored by the SDK.
- **Pins and My feedback**, when the project turns them on, only while pin mode is open or My
  feedback is: the screen name and the filters chosen, to list the screen's pins; opening a thread
  (the first three on screen are fetched when pin mode opens); an upvote; a reaction added or taken
  back (the emoji, on the feedback or a reply, and where it was picked: `chip`, `picker`, `frequent`,
  `search` or `long_press`); a reply's text; the list of the person's own feedback, its screenshots'
  thumbnails and the images on their own comments and replies (both from the API's own server only)
  and "seen" for an item.
- **Edit** on the person's own feedback, only when they pick Edit in its thread's ⋮ menu and tap Save:
  the new text (1 to 5,000 characters), with the identity token and the sign-in session when there are
  any.
- **Archive and Delete** on the person's own feedback, only when they pick them: the feedback's or
  reply's ID (and `from`: `menu`, `toast` or `my_feedback`); no text. My feedback also asks for the
  person's archived list. Deleting a just-sent pin whose feedback reached the server anyway deletes it
  there once it lands.
- The similar-feedback, pins and My feedback requests also carry the identity token and the
  sign-in session, when there are any: the server finds "Mine" and My feedback by them and the
  install ID.
- **Sign-in**, only when the user signs in: the email address and the code they type; for Google,
  the provider gives pintiv the email address and, when it has one, the person's name. Google's
  sign-in opens pintiv's server in a Custom Tab, with the project key and the install ID in the
  link: that page load is the browser's, with its own `User-Agent` and cookies.

- **"Is this fixed for you?"**: the settings request also carries the identity token and the
  sign-in session, when there are any, so the server can tell whether a fix reached someone who
  sent the feedback. So that the ask can arrive when the app opens, the SDK makes one settings
  request of its own each session, about 5 seconds after the app comes to the foreground, but only
  when the app has identified someone (`identify`) or this install has sent feedback before (a
  mark kept in `no_backup/pintiv/fix-mark`: one empty file named by a one-way hash of the project,
  server and install ID, deleted by `reset()`); never while `isEnabled` is false, at most once a
  session, within the settings requests' usual bounds. For everyone else nothing is sent until
  feedback opens, as before. The mark starts with this version: feedback sent with an earlier
  version of the SDK doesn't set it (an identified person still gets the request). An ask (`fixAsk`) holds its ID, the feedback's ID, the start of their
  own comment and the version the fix shipped in. To show it the SDK reads the person's own My
  feedback list and that feedback's thumbnail, from the API's own server. When the ask shows, the
  SDK says so (`POST /v1/sdk/fix-asks/{id}/shown`, no body). The answer
  (`POST /v1/sdk/fix-asks/{id}/answer`) is `fixed`, `still_happening` or `not_now`; with Still
  happening, the text they typed (optional, at most 1,000 characters) and, when "Attach this
  screen" is on, the current screen masked on the device as a feedback screenshot is (Screenshot
  privacy, never a `FLAG_SECURE` window or a screen excluded from screenshots). Each carries the
  app's version name, the identity token and the session, when there are any. An answer made with
  no connection is saved in `no_backup/pintiv/fix-answers` (app-private, never backed up: the ask's
  ID, the answer, its text, the masked screen and a one-way hash of the project, server and person, at most
  10 answers and 10 MB, deleted after 7 days, after 20 tries the server asked to wait for, and by
  `reset()`) and sent later, only as the person who answered. The ask
  and its thumbnail stay in memory only.
- **App Review**, only in tester builds (a debuggable build, or one configured with
  `PintivBuild.TESTING`; never any other release build, on either server), only once feedback was asked to open in that
  launch, and only while the app's App Review setting in pintiv's web app is on: for each screen
  people open, once per build, its key (the `setScreen` name, else the activity's class name and the
  fragment on show; never text read from the screen) and the build (platform, version name, version
  code, `debug` or `internal`); and, only when the server asks for it because the build has none yet,
  the screen's JPEG, masked on the device at least at "Hide sensitive fields", whatever Screenshot privacy says (never a `FLAG_SECURE` window, an excluded screen
  or the keyboard), at most 1,600 pixels on its longest edge. Also the taps between screens: the
  tapped area as fractions of the window and the next screen's key. These screens and taps carry
  the identity token when there is one, never the sign-in session. Nothing while Data Saver is on or
  `isEnabled` is false.
- **Review pins**, in tester builds with App Review on, while pin mode is open: the screen name and
  the build, to list the team's review pins on the screen; a tester's reply text and their reactions
  (the emoji, on the pin or a reply). Each with the identity token and the sign-in session when there
  are any, as the pins requests do.
- **Where users may get stuck**, only when the project's plan includes it, `usageAnalytics` is on and
  `isEnabled` is true: once a day (`POST /v1/sdk/stuck-signals`), for each finished UTC day, the day,
  the app's version name and version code, the day's session count and up to 100 screens, each with
  its counts of rage taps, taps with no response, repeated backtracking and sessions, and up to 5
  elements by their resource ID name or Compose test tag (else their class or role). **Counts only:**
  never a screenshot, a recording, text, a content description, a tap's position or a user ID; no
  identity token or session. Never offline, or with Data Saver on over a metered network.
- **Anonymous counts** of the feedback flow (unless `usageAnalytics = false`): see "What pintiv
  counts" below.
- **Error reports**, only when pintiv itself hits an error, unless the app passes
  `diagnostics = false` (`POST /v1/sdk/diagnostics`): one report per error per app process, at most
  10 a process, 3 seconds after the first time, on pintiv's own background thread; never retried
  (offline, refused or failed, it's dropped) and never stored. It holds only the platform
  (`android`, or the cross-platform package's), the SDK version (or the package's), the OS name and
  Android version, the error's class (a platform or pintiv class: never one of your app's or another
  library's, which is named by its nearest platform superclass), the part of pintiv it happened in,
  pintiv's own code lines (at most 20), how many times it happened before it was sent (`count`), and
  `severity` `crash` (it turned feedback off). Never a message, your app's code, a user, install, device or advertising ID, or anything
  about the person. An exception thrown by your own code (your `onEvent` listeners) is never
  reported.

The user can hide more areas of the screenshot before sending, or remove it and send text only.

### Images

The images on a comment come from the system Photo Picker: on Android 13 and later, Google Play
services' backport of it on older versions, or else the system's document picker for images. None
needs a storage permission: the app gets the images the person chose, and nothing else. Each is
shrunk to at most 1280 px on its long side and re-encoded as a JPEG on pintiv's background thread,
which leaves out every metadata block (EXIF, GPS), and is held in memory until it's sent (or saved
with offline feedback).

### Offline feedback

With no connection, Send saves the feedback on the device, in `no_backup/pintiv/outbox`
(app-private, never backed up): the request as it was first sent (the comment, the pin, the
context), the masked screenshot and the images, with its idempotency key, when it was made, the
project key, the server, the install ID, and one-way hashes (HMAC-SHA256, with a key kept in the
Android Keystore) of the identified user and of who signed in for updates; never a token. It sends
itself when the connection is back, as the person who sent it, and is deleted once sent. My
feedback lists the waiting ones under "Waiting to send", with Discard, only to the person who sent
them.

At most 10 pieces of feedback or 50 MB are kept (the oldest goes first), each for 7 days at most. They are
also deleted on Discard. Neither `reset()` nor the feedback sign-out deletes them: each still sends
as its sender (one made in a sign-in that ended goes signed out of pintiv), and none is listed to
the next person. Feedback saved for another server with the same project key is deleted at the
next send. One saved with another project key is sent only if the app uses that key again;
otherwise it goes after 7 days. They send while the app's process runs: no WorkManager and no
background job.

### What pintiv counts

Unless the app opts out, the SDK sends pintiv anonymous counts of its own feedback flow, so pintiv
can see where people stop and how long each step takes (`POST /v1/sdk/events`, to the `apiHost`
server). Nothing is sent at `configure`, and nothing at all while `isEnabled` is false.

- **Which steps:** the events `onEvent` gives the app (feedback opened, pin placed, comment field
  opened, Send tapped, sent, undone, cancelled, an image attached, a thread opened, a reaction, a
  piece of feedback saved offline, a tour tip shown, …), each with the
  time it happened. While feedback is open, each also says how many milliseconds since it opened,
  how it was opened (`button` for `feedback()` without a name, `open()` and the floating button, `placement` for a named button (never its name), `shake`, `pin_here`,
  `point_out` or `other`) and whether it has a screenshot (`0` or `1` screens). Cancel and Discard
  say the step feedback was left at (`pin`, `comment`, `draw` or `sending`). A few events carry a
  count or a fixed value: the pins shown, the drawing tool, the tour tip, how long saved feedback
  waited, why one was deleted, a sent comment's length as a bucket (`1-19` to `200+`, never the
  text), how many images it had and whether the screenshot was kept, the images attached, a
  reaction (its fixed key, or the emoji itself, what it was on and where it was picked), how many
  emoji a search in the emoji picker found (never the text searched for), and "Is this fixed for
  you?" shown, answered (`fixed` or `still_happening`, never the text) or dismissed.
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

- Unmasked pixels: masks are painted in memory before the screenshot is shown, kept or sent, at the
  level Screenshot privacy sets (at "Hide nothing", which the team chooses in pintiv's dashboard,
  only password and one-time-code fields are masked in feedback's screenshot; App Review's screens are always
  masked). If drawing or
  masking fails, there is no screenshot.
- `FLAG_SECURE` windows, pintiv's own UI, and excluded screens. (App Review may ask the server about a
  `FLAG_SECURE` screen's key, but never sends an image of it.)
- For Where users may get stuck: screenshots, recordings, text, tap positions and user IDs.
- The system screenshot the screenshot feedback prompt follows: pintiv learns only that one was taken.
  On Android 14 and later, while the prompt is listening, Android itself tells the person that your
  app detected their screenshot ("<your app> detected this screenshot"). pintiv listens only when the
  project's settings, as the device last read them, have the screenshot prompt on: never on a device
  that hasn't read them yet, never while `isEnabled` is false, and it stops when the setting is turned
  off. To never listen, remove the permission (below).
- Files, photos, contacts, location, the clipboard, the advertising ID or `ANDROID_ID`: the SDK
  uses none of these APIs. The only images it reads are the ones the person picks for a comment in
  the system Photo Picker. Shake reads the accelerometer, on the device only, and only while the
  project's settings, as the device last read them, have shake on (never before they were read).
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
  - the pintiv pin's side and height, and whether the project's settings last said shake is off;
  - whether anything was set or sent since the last `reset()`.
  `reset()` deletes the session, replaces the ID and starts the tour over (unless nothing was set or
  sent since the last one); the pin's place and the shake answer stay.
- **`no_backup/pintiv/outbox`**: each piece of feedback from the moment Send starts until its send
  ends, and feedback that couldn't be sent (no connection, or a busy server), with its screenshot
  (masked as Screenshot privacy says) and images, until it is sent (see "Offline feedback"): at most
  10 or 50 MB, 7 days each. Their hashing key stays in the Android Keystore; `reset()` keeps both, so
  each still sends as its sender.
- **`no_backup/pintiv/outbox.withdrawn`**: the idempotency keys of just-sent feedback the person
  deleted before it landed, with when (so a relaunch never sends it), and, for one that landed
  anyway, its feedback ID and the project key and server until the server deleted it. At most 50
  keys, 7 days each. No text. `reset()` keeps it.
- **`no_backup/pintiv/fix-mark`**: whether this install has sent feedback (one empty file per project, server
  and install ID, named by a SHA-256 of them; at most 8), so "Is this fixed for you?" can ask for the settings
  once a session. `reset()` deletes it.
- **`no_backup/pintiv/fix-answers`**: answers to "Is this fixed for you?" made with no connection (the
  answer, the text typed and the attached screen, masked as Screenshot privacy says), until they are sent; at most
  10 answers and 10 MB, 7 days or 20 tries. `reset()` deletes them.
- **`no_backup/pintiv/build-review`** (tester builds with App Review on only): App Review's screens that
  couldn't be sent yet (no connection, the server asked to wait, or the key was refused; one already
  waiting stays if the setting is turned off, as it may come back): each
  screen's JPEG, always masked at least at "Hide sensitive fields",
  and its build, screen key, when it was saved and a SHA-256 of the project key and server. At most 20
  screens and 10 MB, 7 days each (older ones are deleted the next time App Review runs); `reset()`
  deletes them. The taps between screens stay in memory only.
- **`no_backup/pintiv/stuck-signals/counts.json`** (only while Where users may get stuck counts): per
  UTC day, app version and project (a SHA-256 of the project key and server), each screen's counts and
  its elements' names, the day's sessions and the send's state. No text, positions, times of day or
  user IDs. At most 8 days. Deleted once sent, when a day is older than 7 days or failed 5 times,
  when a send is refused or gets no answer, when the app ended while it was being sent, when
  `usageAnalytics` or `isEnabled` turns off, when the settings or the server say it's off, with
  another project key or server, and by a full
  `reset()` (not one that does nothing).
- **`shared_prefs/pintiv_stuck_signals.xml`**: the last project settings' `stuckSignals` (on or off),
  the day they were read, the project's excluded screens, and a SHA-256 of the project key and server.
  Project settings only, no personal data; written by settings requests, whatever the plan (at most
  once a UTC day, or when the answer changes), and when a stuck-signal send is refused (`403`);
  deleted, file and all, by a full `reset()` (not one that does nothing).
- **`shared_prefs/pintiv_branding.xml`**: the last project settings' Branding (the theme, light or dark or
  auto, and the two accent colors as `#RRGGBB`) and a SHA-256 of the project key and server they belong to,
  so the floating button shows the project's colors at the next launch before the settings are fetched.
  Project settings only, nothing about the person or their session. Replaced by each settings answer
  (written only when it changed, off the main thread); deleted, file and all, by every `reset()`.
- **`shared_prefs/dev.pintiv.review_ask.xml`** (tester builds): the builds whose App Review tip was
  closed with "Got it" (at most 20). `reset()` clears it.
- **`shared_prefs/dev.pintiv.emoji.xml`**: the emoji picker's Frequently used (at most 16 emoji) and
  skin tone. Emoji only; `reset()` clears it.
- **`no_backup/pintiv/draft`**: at most one comment closed before Send, or still being written when the
  app went to the background, for "Continue your comment?", 24 hours from when it was kept: its text,
  type and screen name, the pin and what it points at, the drawing's marks, whether updates were asked
  for, the Screenshot privacy level and the capture's geometry, where the app's masks are (as boxes, no
  pixels), the feedback's idempotency key, the project key and server, and a one-way hash of the identified person (the outbox's
  key) or `anon`, never a token or email (`draft.json`); its screenshot with every mask painted in, never
  an unmasked one (`draft.jpg`); and up to 3 images, already shrunk and stripped (`draft.<n>.img`).
  Written and read off the main thread, and read only when pin mode opens. Deleted when it is sent or
  discarded, after 24 hours (also at the app's first moment in the foreground of a later launch),
  by `reset()`, with another project key or server, and when another person is identified (or nobody).
- **Two Android Keystore keys**, which never leave the device: one encrypts the sign-in session, the
  other makes the outbox's one-way hashes. Only when an app's own tests turn on pintiv's fake network
  (`PintivDebug`): its stand-in outbox, `no_backup/pintiv/outbox-debug-fake`, with a key of its own.
- **In memory only**: the screenshot, the images picked, the unsent draft while it is written (one
  closed before Send, or open when the app goes to the background, is also in `no_backup/pintiv/draft`
  above; once Send starts it is in the outbox
  above), a comment set aside by "Upvoted instead" until its Undo ends, a sent comment and its images
  for the session (so its pin's thread opens at once), the emoji list while the picker is open, the
  email update emails go to for a person your app identified (from the settings request's answer,
  forgotten with that person's token), the identity token, the context, the cached project settings and the pins' filters (also in
  the activity's saved state, so they survive the app being stopped in the background).

The SDK's manifest adds the `INTERNET` permission, `DETECT_SCREEN_CAPTURE` (a normal permission,
granted at install, for the screenshot feedback prompt: an app that doesn't want Android's "detected
this screenshot" message at all may remove it with `tools:node="remove"`, and the prompt then never
shows) and `ACCESS_NETWORK_STATE` (a normal permission,
granted at install, for the offline note above Send and for saved feedback sending itself when
the network comes back). It also declares the activity that holds the Photo Picker
(`dev.pintiv.feedback.ui.PintivImagePickerActivity`: not exported, translucent, never shown). There
is nothing else your app must declare. An app may remove `ACCESS_NETWORK_STATE` with
`tools:node="remove"`: the SDK copes without it (the offline note never shows), and saved feedback
still sends once the app has been in the foreground for 3 seconds and when feedback opens.

### Google Play Data safety

For the error reports ("Error reports" under "What is sent"), declare **App info and performance ›
Diagnostics**: collected, not shared, for **App functionality**, processed ephemerally: no (pintiv
keeps the reports), and encrypted in transit (HTTPS). They're not linked to the user: a report carries
no user, install, device or advertising ID. An app that passes `diagnostics = false` leaves this out.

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
