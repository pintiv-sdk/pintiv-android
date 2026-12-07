# Changelog

All notable changes to the pintiv Android SDK. Versions follow [Semantic Versioning](https://semver.org);
before 1.0.0, a minor version may change the public API.

## [0.2.0] - Unreleased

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
