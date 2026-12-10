# Changelog

All notable changes to the pintiv Android SDK. Versions follow [Semantic Versioning](https://semver.org);
before 1.0.0, a minor version may change the public API.

## [0.4.0] - 2026-12-10

Commenting on the keyboard, images on a comment, threads with reactions, reports that wait for the
connection, and anonymous usage counts. Still Android 7 (API 24) or later, with no third-party
runtime dependency.

- Commenting without the comment sheet: in pin mode, a dropped pin opens the comment field on the
  keyboard: chips for the screenshot, images and updates above a rounded field and a round Send
  (Enter adds a line). Up to 3 images from the system Photo Picker, an optional type, and Send. A
  sent comment is held for 5 seconds (20 with a screen reader on) behind "Sent" with Undo, and pin
  mode stays on until Done. Removing the screenshot asks first ("Send without the screenshot?").
  The tour's tip now reads "Drag the pin to move it."
- Threads: a new thread card with the author, text, images and replies; reactions (👍 👀 ❤️ 🎉 😂)
  show once given, yours outlined, and 👍 is the upvote; Reply at the bottom.
- Images: the system Photo Picker, through a non-exported, translucent activity the SDK's manifest
  adds; no storage permission. Each image is shrunk to at most 1280 px and re-encoded as a JPEG
  without its metadata, on the device.
- Offline reports: with no connection, Send saves the report (its screenshot already masked, and its
  images) on the device, in `no_backup/pintiv/outbox`, and it sends itself when the connection is
  back (at most 10 reports or 50 MB, each kept 7 days at most). My feedback lists them under
  "Waiting to send", with Discard.
- Anonymous usage counts: the SDK sends pintiv counts of its own feedback flow (the events `onEvent`
  gets, never text, screenshots, screen names or user IDs) to `POST /v1/sdk/events`, in memory only
  and in batches. On by default; `Pintiv.configure(this, key, usageAnalytics = false)` sends none.
  See "What pintiv counts" in the README.
- `Pintiv.feedback(from, placement)` and, in `pintiv-compose`, `Modifier.pintivFeedbackButton(placement)`:
  every Send feedback button makes one call, and the dashboard decides what it does.
- A change made in the pintiv dashboard shows the next time feedback opens. Every `open()`,
  `pinHere`, `pointOut`, shake and screenshot prompt asks for the project's settings again and
  uses them when they come within 600 ms; otherwise it opens with the ones it has, and newer ones
  are the next open's. The first open still waits up to 3 seconds. Coming back to the foreground
  asks again for settings a minute old or more, in the background. The requests are bounded (none
  within 5 seconds of the last, 60 an hour at most, one at a time, each dropped after 10 seconds),
  and a failure keeps the settings in use.
- Your pins and your avatar show pintiv's mark.
- "Go to the screen"'s scroll hint now reads "1. Scroll or go to the part you want".
- Fixed a crash on Android 7.0 and 7.1 when a screen reader read the comment or sign-in field.

Upgrade notes:

- `PintivEvent` has 16 new values: `REPORT_SAVED_OFFLINE`, `SAVED_REPORT_SENT`,
  `SAVED_REPORT_DISCARDED`, `SAVED_REPORT_EXPIRED`, `COMMENT_FIELD_OPENED`, `COMMENT_SENT`,
  `COMMENT_UNDONE`, `IMAGE_ATTACHED`, `IMAGE_REMOVED`, `IMAGE_LIMIT_REACHED`, `SCREENSHOT_REVIEWED`,
  `SCREENSHOT_REMOVE_ASKED`, `SCREENSHOT_REMOVE_CANCELLED`, `THREAD_OPENED`, `REACTION_ADDED` and
  `REACTION_REMOVED`. A `when` over `PintivEvent` with no `else` branch no longer compiles: give it a
  branch for each, or an `else`. 👍 is reported as `PIN_UPVOTED` / `PIN_UNUPVOTED`, never as a
  reaction. `PintivEventProperties` has new properties for them: `waitSeconds`, `reason`,
  `placementNamed`, `charsBucket`, `screenshot`, `imagesCount`, `drew`, `updates`, `source`, `via`,
  `emoji` and `from`. Nothing is deprecated or removed.
- `opened`'s `entry` may now be `placement` (a named Send feedback button), with `placementNamed`
  (`true` or `false`, never the name).
- The SDK's manifest adds `ACCESS_NETWORK_STATE` (a normal permission, granted at install), for the
  offline note above Send and for saved reports sending themselves when the network comes back. An
  app may remove it with `tools:node="remove"`: the SDK copes without it (the offline note never
  shows), and saved reports still send at `configure`, when the app comes to the foreground and
  when feedback opens.
- The SDK's manifest also adds `dev.pintiv.feedback.ui.PintivImagePickerActivity`, which holds the
  Photo Picker: not exported, translucent, never shown. Nothing to declare in the app.

## [0.3.0] - 2026-12-08

Pins on the screen, drawing, similar feedback, My feedback, new ways to open feedback, an intro
tour and haptics. Each feature follows the project's In-app features settings in the pintiv
dashboard; new projects start with drawing, My feedback and the screenshot prompt on. Still
Android 7 (API 24) or later, with no third-party runtime dependency.

- Pins: pin mode shows the pins already left on the screen (named with `setScreen`, or the
  activity's class name), with a ‹ n of N › stepper. Tapping a pin opens its thread: the comment,
  its status, upvotes and replies. A dropped pin remembers the view it points at (its resource ID
  name, its Compose test tag or its place in the view tree, never its text), so it stays on it as
  the screen scrolls.
- Edge markers ("↑ 2 above", "↓ 1 below") lead to pins scrolled off screen, and Filters narrows
  them: Show (All or Mine), app version, when, status and type.
- Drawing tools in pin mode: arrow, box, pen, highlight and hide, in four colors, with undo. Hide
  is painted black into the screenshot on the device.
- Similar feedback: from 12 characters, the comment sheet shows up to 3 similar items from the
  same screen, which the person can upvote instead of sending.
- My feedback, in the chooser ("Let them choose"): the person's own feedback, with its status,
  the team's replies (a badge for new ones) and "Fixed in" a version.
- The screenshot prompt (Android 14 and later): after a system screenshot, a banner offers to send
  feedback for 6 seconds, with pintiv's own masked capture (the screenshot file is never read).
- Shake to report: shaking the device opens feedback (no permission needed).
- `Pintiv.pointOut(from)` opens "Go to the screen" straight away, its pin flying from the app's
  button; `Pintiv.pinHere(from)` opens pin mode on the current screen. Both follow `open()`'s
  rules, and do what `open()` does when the project has pins off.
- "Go to the screen"'s pintiv pin can be dragged to either side, and stays until its ✕: it comes
  back after each send. While it waits, `open()` and `pinHere()` act as a tap on it.
- The comment sheet lowers to a bar (drag its handle down) to show the whole screen and move the
  pin, and asks before discarding a typed comment.
- Drag to scroll: in pin mode, a drag before the pin drops hands the screen back so the person
  can scroll first, then tap the pin.
- The intro tour: a few tips, once per install, where to find Send feedback in the app and how
  pin mode works. `Pintiv.tour.anchor(view)` (Views) or `Modifier.pintivTourAnchor()` (Compose,
  with `pintiv-compose`) points the first tip at the app's own Send feedback button;
  `Pintiv.tour.show()` shows the pin mode tips again. The project's settings can turn the tour off.
- Haptics at a few moments (a pin dropping, feedback sent, …), following the system's
  touch-feedback setting: `configure(context, projectKey, apiHost, haptics = false)` turns them
  off.
- "Powered by pintiv" under the chooser, the comment sheet and My feedback, unless the project
  turns it off.

Changed:

- "Go to the screen" no longer ends after 10 minutes without a tap: only its ✕ ends it, and
  `pickScreenCancelled` now fires only then (or when `reset()`, another key or server, or pintiv
  being turned off closes it).
- `Pintiv.reset()` also starts the intro tour over, clears the pins' filters and closes the
  screenshot prompt and My feedback.
- The SDK's manifest adds `DETECT_SCREEN_CAPTURE` (for the screenshot prompt; a normal
  permission, granted at install), besides `INTERNET`.
- `PintivEvent` has new values, so a `when` over it with no `else` branch no longer compiles.
  Nothing is deprecated or removed.

New events, counts only: `pinsShown`, `pinOpened`, `pinsStepped`, `pinUpvoted`, `pinUnupvoted`,
`pinReplySent`, `pinsScopeChanged`, `pinsFiltersApplied`, `launcherMoved`, `composerLowered`,
`composerRestored`, `pinMovedBeforeSend`, `feedbackDiscardAsked`, `feedbackDiscarded`,
`toolboxOpened`, `toolboxClosed`, `drawToolUsed`, `drawUndone`, `similarShown`, `similarUpvoted`,
`myFeedbackOpened`, `myFeedbackItemOpened`, `screenshotPromptShown`, `screenshotPromptAccepted`,
`screenshotPromptDismissed`, `shakeOpened`, `poweredByTapped`, `pinModeLeftToScroll`,
`tourTipShown`, `tourTipDone` and `tourSkipped`. `Pintiv.onEventWithProperties` gets each event
with its `PintivEventProperties` (counts and short labels, such as `entry`: how feedback opened);
`onEvent` is unchanged.

## [0.2.0] - 2026-12-07

The first release on Maven Central, as `com.pintiv:pintiv` (with `com.pintiv:pintiv-compose` for
Compose apps), under the Apache License 2.0, and the feedback chooser, driven by the project's
settings: no new API, and no change in the app.

- Maven Central: `com.pintiv:pintiv`, `com.pintiv:pintiv-compose`, and their dependencies
  `com.pintiv:pintiv-core` and `com.pintiv:pintiv-net`, all at the same version, each with its
  sources and Javadoc jars, signed.
- `Pintiv.open()` follows the dashboard's "Send feedback button" setting. "Point at the screen"
  (the default) opens feedback mode on the current screen, as before. "Let them choose" shows a
  bottom sheet first: point out something in the app, or explore the project's ideas board.
- Point out something: pintiv's pin and a hint float over the app, which stays usable, so the
  person can go to the screen they mean and tap the pin there. ✕, `open()` again, or 10 minutes
  without a tap removes it.
- The ideas board opens in a Custom Tab (or the browser), with nothing added by pintiv: no
  parameters, cookies or data.
- New events, counts only: `chooserShown`, `chooserCaptureChosen`, `chooserLinkOpened`,
  `chooserDismissed`, `pickScreenShown` and `pickScreenCancelled`.
- The floating button hides while the chooser or the pin is on screen.
- Feedback mode keeps the screenshot's true colors under a light pintiv tint (instead of the
  dim), with a pintiv border around the screen, both from the project's settings and never in the
  sent image; `PintivTheme.screenshotDim` applies when the settings give no tint.
- The status bar hides in feedback mode (Android 11 and later); × and "No screenshot" move into
  its strip, below the camera cutout when it's in the way, and fade while a finger is down.
- A magnifier shows the spot under the pin at 1.6× while the pin is dragged.
- The comment sheet follows the system's dark theme when the app keeps pintiv's default colors (an
  app's own `PintivTheme` stays as set).

## [0.1.0] - 2026-12-06

The first version, built from source in pintiv's own repository only: it was never published, and
it reported its version as `0.0.1-spike`.

- `Pintiv.configure(context, projectKey, apiHost)`, with `PintivApiHost.PRODUCTION` and
  `PintivApiHost.STAGING`.
- Feedback with a masked screenshot and a pin, or text only: `Pintiv.open()` and the optional
  floating button.
- Masking: password fields and web views by default, Compose password fields with
  the Compose module (Compose content is masked whole without it), Flutter views whole,
  `View.pintivMasked` and `Modifier.pintivMask()`; excluded screens; `FLAG_SECURE` windows are
  never captured.
- Identity tokens (`identify(token)`), context (`setContext(map)`), `reset()`, themes and events.
- Sign-in for updates on feedback: email codes, and Google through the app's return URL.
- Android 7 (API 24) or later; no third-party runtime dependency.
