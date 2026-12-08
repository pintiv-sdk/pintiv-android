# Changelog

All notable changes to the pintiv Android SDK. Versions follow [Semantic Versioning](https://semver.org);
before 1.0.0, a minor version may change the public API.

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
