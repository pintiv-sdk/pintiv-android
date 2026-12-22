# Changelog

All notable changes to the pintiv Android SDK. Versions follow [Semantic Versioning](https://semver.org);
before 1.0.0, a minor version may change the public API.

## [0.5.0] - 2026-12-21

App Review in tester builds, Where users may get stuck (counts only), Sample feedback with a sandbox key, "Is this
fixed for you?", pins that feel instant, every emoji for reactions, names and Feedback updates for the people your
app identifies, pintiv's own errors kept inside pintiv, and feedback that is never lost on its way. Still Android 7
(API 24) or later, with no third-party runtime dependency.

- **App Review: tester builds save each screen once.** In a tester build (debuggable, or on pintiv's staging
  server; never a Google Play install with the production server), once feedback was opened in that launch and the
  app's setting in pintiv's web app is on (App settings › Privacy › App Review screens; paid plans), the SDK quietly
  saves each screen people open once per build, masked on the device (always at least passwords, card details and
  what your app marks private; never a `FLAG_SECURE` window, an excluded screen or the keyboard), at most 1,600
  pixels on its longest edge, and which tap led to the next screen, so the team can click through the build in App
  Review. It asks the server first and sends an image only when the build has none, after the screen has settled,
  at most one capture a second, off the main thread; nothing while Data Saver is on or `isEnabled` is false. Screens
  that couldn't be sent wait on the device (at most 20 screens and 10 MB, 7 days) and send later; `reset()` deletes
  them. The settings request now names the app's version and build number (`X-Pintiv-App-Version`,
  `X-Pintiv-App-Build`). New events: `buildReviewCaptureSaved` and `buildReviewCaptureSkipped` (`reason`). No new
  setup line and no API changes; see "App Review" in the install guide.
- **App Review: the team's review pins in tester builds.** In a tester build with the app's App Review setting on,
  Pinned feedback also shows the pins the team set to Team and testers on that screen of that build, each with its
  team member's initials. Tapping one opens its thread: the comment, then testers' and the team's replies in order
  (the team's with the member's name and the Team label). Testers reply, and react on the pin and on each reply. No
  votes on a review pin: 👍 is an ordinary reaction. When the team asked testers to open a screen, Pinned feedback
  shows the tip "Your team asked you to open …" until "Got it", kept per build on the device and forgotten by
  `reset()`. New events: `buildReviewTeamPinOpened`, `buildReviewAskShown` and `buildReviewAskDismissed` (no
  properties); a reaction on a review pin carries `target` `feedback`, `reply` or `team_reply`. Nothing runs before
  feedback opens, and nothing new at launch. No setup line.
- **Where users may get stuck.** When the project's plan includes it (pintiv's settings say `stuckSignals: true`),
  the SDK counts, per screen and app version, rage taps (3 or more taps within 1 second within 40 dp), taps with no
  response (a tap on a button, an image or a label in a list row where nothing changes within 600 ms: no new screen,
  no view change, no network traffic) and repeated backtracking (going back and forth between two screens 3 or more
  times within 60 seconds), with the sessions that showed each screen and its top elements by resource ID name. It
  sends the counts once a day (`POST /v1/sdk/stuck-signals`), off the main thread, never offline or with Data Saver
  on over a metered network, at most once per day's batch. **Counts only: no screenshots, recordings, text, tap
  positions or user IDs.** Only while `usageAnalytics` is on and `isEnabled` is true: turning either off deletes the
  counts not yet sent. Nothing runs at launch: it starts once the app has been in the foreground for 3 seconds (or
  feedback opens), and then asks for the project's settings at most once a day. A full `reset()` (not one that does
  nothing) deletes the counts not yet sent and the settings it kept (`shared_prefs/pintiv_stuck_signals.xml`), off the
  main thread; the next look asks for the settings again. Name each screen with `setScreen` in a single-activity app.
  See "Where users may get stuck" in the install guide. No API changes.
- **Where users may get stuck: taps with no response in Jetpack Compose.** With `pintiv-compose`, taps with no
  response are counted in Compose screens too, by the same rules (the 600 ms check and the 1 second confirmation),
  read from Compose's semantics tree: a button, checkbox, switch, clickable row, image or a label in a lazy list's
  row, where no semantics node, screen, dialog or network traffic changes. Elements are named by their test tag
  (`Modifier.testTag`), else their role (`Button`, `Checkbox`…); never their text or content description. Without
  `pintiv-compose`, Compose content counts rage taps only, as before. No API changes.
- **Sample feedback.** With a sandbox key (`pk_test_`) and before the app has any test feedback (the settings'
  `sandboxSamples`), Pinned feedback shows three sample pins, each tagged Sample, and "Samples · sandbox key only"
  above the app's tab bar. Each opens a sample thread (🔥 3, an upvote at 12, a reply from the app's team). The
  person's own pin and comment are real test feedback, sent as always; after Send a 🔥 lands on it and a sample
  reply from "{App name} team" follows, with "Your users get this when you reply." The samples are drawn on the
  device only: never saved, counted toward usage or sent. A live key never shows them. New events
  `sandboxSamplesShown`, `sandboxSampleOpened` (`sample`, 1 to 3) and `sandboxSampleReplyShown`;
  `PintivEventProperties.sample`. The settings' `appName` and `sandboxSamples` are read (both optional). No new
  permission, dependency or setup.
- **"Is this fixed for you?"** After the team marks feedback fixed, the person who sent it is asked once in the
  app, and their answer goes back to the team. When the team accepts a fix for feedback this person sent and they
  run the version it shipped in (or later), the settings request (`GET /v1/sdk/config`) may bring one ask
  (`fixAsk`). The SDK holds it for the session and shows it at the next moment it can: never in Pinned feedback,
  never in a session's first 5 seconds, never on top of another pintiv screen (the chooser, My feedback, a tip, the
  screenshot feedback prompt) and never on a screen excluded from screenshots. A Material bottom sheet shows their
  own comment, their screenshot's thumbnail and when they sent it ("You sent this Dec 14 · 3.2.1 · Checkout", read
  from the ask's `reportedAt`, `reportedVersion`, `screenName` and `thumbnail`), with "Yes, it's fixed", "Still
  happening" and "Not now" (✕, a tap outside, a swipe down and back count as Not now). Yes shows a short thanks for
  3 seconds. Still happening turns into a short reply: optional text, and "Attach this screen" (on by default), the
  current screen captured and masked with the app's Screenshot privacy exactly as feedback's is (never a
  `FLAG_SECURE` window); it goes to the feedback's thread. Answers sent with no connection wait on the device
  (`no_backup/pintiv/fix-answers`, at most 10 answers and 10 MB, 7 days or 20 tries) and send later, as offline
  feedback does; `reset()` deletes them. The thumbnail loads once per ask shown, with no credentials, never cached
  or retried; a failed load shows the card without one. In a dark theme with pintiv's default colors, the card, the
  reply and the thanks follow the dark theme (pintiv blue buttons). TalkBack reads each control; the sheet scrolls up
  to a 200% font size. New events (`PintivEvent`): `REPORTER_ASK_SHOWN` (`reporterAskShown`),
  `REPORTER_ASK_ANSWERED` (`reporterAskAnswered`, property `answer`: `fixed` or `still_happening`) and
  `REPORTER_ASK_DISMISSED` (`reporterAskDismissed`), also counted by pintiv's anonymous usage counts (never the
  text). The settings request now also carries the identity token and the sign-in session, when there are any, so
  the server can find the ask. Nothing runs at launch: an ask comes with a settings request the SDK makes anyway,
  or with one of its own: once a session, about 5 seconds in, only when the app has identified someone or this
  install has sent feedback before (a mark in `no_backup/pintiv/fix-mark`, deleted by `reset()`), never while
  `isEnabled` is false.
- **Pins feel instant.** After Send in Pinned feedback, "Sent" with Undo shows at once (no "Sending…"): the
  comment is held for 5 seconds (20 with a screen reader on), then uploads out of sight. A pin sent while online
  that meets a busy server or a timeout is saved on the device and tried again quietly (31, 62 and 93 seconds
  apart, and at the usual moments), with no toast or "Saved" pill; only feedback sent while offline says "Saved on
  your device. We'll send it when you're back online." Feedback the server refuses for good comes back to the field
  with "Couldn't send", as before. The just-sent pin opens its own thread at once, from its own words, with ⋮
  (Archive, Delete). Delete during the hold is Undo without putting the comment back; during the upload, or while
  it waits on the device, the pin goes at once and the feedback is never sent (its key is kept on the device for 7
  days, 50 at most, in `no_backup/pintiv/outbox.withdrawn`, so a relaunch never sends it), and if it lands anyway
  it's deleted on the server. Archive before it lands applies once it lands. Any pin's thread now opens at once from
  what the pin has, with no "Loading…" (a screen reader still hears it): replies and reactions fill in, and the
  first three threads on screen are fetched when Pinned feedback opens. A failed load shows nothing until the person
  touches the card, then tries once more; a second failure shows "Couldn't load this thread." `commentUndone` now
  also fires for Delete on a just-sent pin before anything of it reached the server, and `commentDeleted` for one
  that landed anyway, once the server deleted it. No API changes.
- **Every emoji for reactions.** On a thread in Pinned feedback and on review pins, the feedback and each reply
  offer pintiv's five reactions (under ☺, or a long press on the message) and +, which opens every emoji: search,
  Frequently used and skin tones. Any emoji can be a reaction, on the feedback or on a reply; 👍 on the feedback is
  still the upvote, and 👍 on a reply is an ordinary reaction. Frequently used (at most 16 emoji) and the skin tone
  are kept on the device (`shared_prefs/dev.pintiv.emoji.xml`, emoji only), read when the picker first opens and
  cleared by `reset()`. The emoji list ships inside the SDK and is read only when the picker opens. New events:
  `emojiPickerOpened` (`target`) and `emojiSearched` (`count`: the emoji found, never the text searched for).
  `reactionAdded` and `reactionRemoved` now fire once the server took the change; their `emoji` is the fixed key of
  the five older reactions (`thumbs_up`, `eyes`, `heart`, `tada`, `joy`) or any other emoji itself (🔥), `target`
  may be `feedback`, `reply` or `team_reply`, and the new `from` says where it was picked (`chip`, `picker`,
  `frequent`, `search` or `long_press`). An app that matches `emoji` on the five keys alone should expect others.
- **User identification: names on threads, and Feedback updates by the app's email.** For people your app
  identifies (`Pintiv.identify(token)`), threads and replies (review pins' replies too) show each author's name as
  pintiv's server gives it, with a round initial avatar ("A tester", "You" and the team as before). With an `email`
  claim in the token, Updates starts on and update emails go to that email with no pintiv sign-in: a tap shows where
  they go ("Updates go to …"), a tap on that turns them off for this feedback, and a tap on Updates turns them back
  on. The email stays in memory only; another person's token, `identify(null)` or `reset()` forgets it. The settings
  request's identity token (sent since "Is this fixed for you?") brings this. New events `updatesPopoverShown` and
  `updatesToggled` (`on`, `via`: `app` or `pintiv`), also in pintiv's anonymous usage counts; never the email or a
  name.
- **pintiv's own errors stay inside pintiv.** Every public call (`Pintiv`, `Pintiv.tour`, the Compose modifiers), the
  floating button, shake, the screenshot feedback prompt, pintiv's activity callbacks, its own screens' touch, draw,
  layout and TalkBack callbacks, the calls pintiv's cross-platform packages make, and pintiv's own work in its
  window callbacks now catch any `Throwable` (a `NoSuchMethodError` or another `LinkageError` too), so none reaches
  the app. After one, until the process restarts, whatever pintiv shows closes, the floating button hides, App
  Review's recording and Where users may get stuck's counting stop, every way into feedback does nothing and
  `PintivCapture.capture` answers `Unavailable(DISABLED)`; settings calls still store what they're given. Your own
  `onEvent` and `onEventWithProperties` listeners' exceptions are yours: pintiv now throws them again, unchanged, on
  the main thread right after (it used to drop them), never reports them and never turns itself off for them.
- **Error reports.** Unless the app passes `diagnostics = false` to `configure`, pintiv is told when one of its own
  errors happens (`POST /v1/sdk/diagnostics`): the SDK and Android versions, the error's platform class, the part of
  pintiv, pintiv's own code lines, how many times it happened and `severity` `crash` only (never a message, the
  app's code, an ID or anything about the person; under one of pintiv's cross-platform packages, the package is
  named as its `platform` and `sdkVersion`),
  once per error per process, at most 10 a process, 3 seconds later on pintiv's background thread, dropped when it
  can't be sent (never retried or stored). From Java, `configure(context, key, apiHost, haptics, usageAnalytics,
  diagnostics)`. See "When pintiv itself hits an error" and Google Play Data safety (**App info and performance ›
  Diagnostics**) in the install guide.
- **The four event properties the iOS SDK sends.** `PintivEventProperties` gains `filters` (a list of at most
  five labels, one per row: on `pinsFiltersApplied`, the filters that differ from their defaults, by name, in this
  order: `show`, `appVersion`, `when`, `status`, `type`; never a version, a status or text), `target` (on
  `reactionAdded`, `reactionRemoved` and `emojiPickerOpened`: what was reacted to, `feedback`, `reply` or
  `team_reply`), `size` (a whole number: the iOS SDK's `clusterExpanded`, which this SDK doesn't send yet, so it
  stays null for now) and `sample` (with Sample feedback). pintiv's anonymous usage counts now carry which filters
  differ (each a yes or no) and the reaction's target (as `on`), as the iOS SDK's do. No new setup line.
- **More than one event listener.** pintiv's cross-platform packages can now listen to pintiv's events beside the
  app's own `onEvent` and `onEventWithProperties` listeners, so both receive every event. The app's two setters
  work as before: each still replaces only its own listener. A listener that throws doesn't stop the others.
- **For pintiv's cross-platform packages.** The Android SDK has an opt-in API that pintiv's cross-platform
  packages build on. It isn't public API: apps never call it, and a native app's requests are unchanged.
- **New names in the SDK's words**, as pintiv's naming guide has them. With no connection, Send now says "Saved on
  your device. We'll send it when you're back online." (it said "Saved. Sends when you're back online"), on the
  toast after Send and on the Saved pill. My feedback's waiting feedback says "We'll send it when you're back
  online", its Discard asks "Discard this feedback?" (the button reads "Discard this saved feedback" to screen
  readers), and once saved feedback goes the pill says "Saved feedback sent" or "2 pieces of saved feedback sent".
  The chooser's ideas board option stays "Explore ideas". The docs and API docs use the new setting names
  (Appearance and branding, Screenshot privacy, the screenshot feedback prompt, Feedback experience). Only words
  changed: no event, setting, resource name or API was renamed (`reportSavedOffline`, `savedReportSent`,
  `screenshotPrompt`, `screenshotHiding` stay). Nothing moves on screen; the longer offline message may take one
  more line.
- **Appearance and branding.** pintiv's UI follows the app's Appearance and branding settings in pintiv's
  dashboard (App settings › Appearance and branding), picked up the next time feedback opens, with no code: Light or
  Dark forces pintiv's own UI into that mode (never the app's), System follows the app as before, and each theme's
  accent color replaces pintiv's blue (pins, buttons, links, selection, the drawing tools, the dock, its Send button
  and the threads), with white or near-black text on it, whichever reads better. No color keeps pintiv's blue. No
  API changes.
- **Screenshot privacy.** Screenshots follow the app's setting in pintiv's dashboard (App settings › Privacy ›
  Screenshot privacy), picked up the next time feedback opens, with no app update and no code: passwords, card
  details and what your app marks private (the default), only passwords and card details (`pintivMasked = true` and
  `Modifier.pintivMask()` are ignored), or nothing but password and one-time-code fields ("Nothing"). An older server, or a value this version doesn't know, keeps the
  default. The level goes with the screenshot for pintiv's counts (`screenshotHiding`); it isn't stored. No API
  changes.
- **More fields are masked.** Views whose autofill hints name a password, a one-time code, or a card's number,
  security code or expiry date, and Compose fields with those content types, are now masked like password fields,
  so a password shown with a "show password" toggle stays hidden when it declares one.
- **Password and one-time-code fields are always masked.** At every Screenshot privacy level, "Nothing" (`none`)
  included, password fields (every password input type and `PasswordTransformationMethod`, and views whose autofill
  hints name a password) and one-time-code fields (autofill hints `smsOTPCode`, `emailOTPCode`, `2faAppOTPCode`,
  `otpCode`, `one-time-code`) are masked on the device before the screenshot leaves capture: the feedback's
  screenshot, Pinned feedback (Sample feedback included) and the screenshot feedback prompt's thumbnail. With
  `pintiv-compose`, so are Compose fields with the `Password` semantics (`PasswordVisualTransformation`,
  `SecureTextField`) or a password or one-time-code content type; when it can't read a Compose view, that view is
  masked whole. At "Nothing" nothing else is masked (card fields, what your app marks private, web views, Flutter
  views, and Compose views without `pintiv-compose` show), and the level sent stays `none`. `pintivMasked = false`
  doesn't unmask them.
- At "Nothing", feedback saved on the device, or feedback being sent while its send is under way, keeps its
  screenshot (only password and one-time-code fields masked) on the device until it sends.
- **Archive your own feedback.** The ⋮ in your own feedback's thread opens Archive and Delete. Archive hides it for
  you only (your pin leaves your screen; others still see it), with Undo on a snackbar for 5 seconds
  (`from=toast`); My feedback ends with "Archived (n) ›", where Restore puts it back. New events `feedbackArchived`
  and `feedbackRestored` (`from`: `menu`, `toast` or `my_feedback`).
- **Delete your own feedback or reply.** Delete (in the same ⋮ menu, and the only item on your own replies) asks
  first, then removes it for everyone: your feedback before or after a team reply (the pin and its thread go); a
  reply until the team replies after it (it leaves the thread). It sends `commentDeleted`, as the web SDK does. A
  failure, or no connection, shows "Couldn't archive. Try again." or "Couldn't delete. Try again." under the
  comment, and a failed Restore "Couldn't restore. Try again." under the item; nothing is saved to send later.
- The dropped pin has a white center, drawn the same from Android 7 on.
- Feedback's own capture waits for one already running (up to 3 seconds) instead of opening text-only.
- No sending at launch: `configure` no longer looks at the saved feedback's folder. Saved feedback is looked for,
  and sent, once the app has been in the foreground for 3 seconds (after each launch or return to the foreground),
  or when feedback opens, whichever comes first; still when the network comes back too.

Reliability: no lost feedback, consent, and `configure` options that stay.

- Feedback is saved on the device when Send starts and deleted once the send ends, so it isn't lost if the app is
  closed or killed while it's on its way: the next launch sends it, with the same idempotency key.
- Saved feedback isn't sent while `Pintiv.isEnabled` is false (consent withdrawn); a send under way stops after the
  feedback on its way, and it sends again once it's true.
- A `429` or `5xx` is no longer "offline": the feedback is saved with "Saved. Sends in a little while." (and "Sends
  in a little while" in My feedback while online), and a `429` on resend backs that feedback off instead of trying
  again at the next trigger.
- The back-off is kept with each piece of saved feedback, so a relaunch doesn't resend failing feedback at once.
  Feedback kept after a `429`, `5xx` or `408` at Send waits at least 30 seconds (or its `Retry-After`, an hour at
  most) before it's tried again, and after a `429` no saved feedback is sent until the limit ends.
- Saved feedback carries a format version (older ones are read). Saved feedback deleted unread (it can't be
  decoded, a screenshot or image is gone or the wrong size, an unexpected file name) emits `savedReportExpired` with
  `reason: unreadable`, not `refused`.
- Saved feedback no longer gets stuck: anonymous feedback is sent as it was made even if the app has identified
  someone since, and feedback made in a feedback sign-in that has ended is sent without it (same identified user
  only). My feedback still lists saved feedback only for whoever made it. Feedback made by an identified user who
  isn't identified again expires at 7 days with `reason: userChanged`.
- `Pintiv.reset()` no longer deletes feedback saved on the device. It still separates the next person: a new
  installation ID, the identity token, context and feedback sign-in cleared, an open feedback flow closed (its draft
  dropped) and the tour restarted. Each piece of unsent feedback keeps the identity and installation ID it was saved
  under and still sends as its sender (anonymous feedback anonymously, with its own installation ID; identified
  feedback once that user is identified again, else it expires at 7 days with `reason: userChanged`), including a
  send under way when `reset()` runs; none is listed to the next person. The feedback sign-out
  (`PintivNetwork.signOut`) keeps saved feedback too (feedback made in the ended session goes signed out of pintiv),
  so `savedReportExpired` no longer has the reason `signOut`. `Pintiv.isEnabled = false` is the way to withdraw
  consent.
- Feedback sent just before the feedback sign-out, and saved after it, is listed only to the person who sent it
  (never to whoever signs in next) and still sends, signed out of pintiv. A retry after a sign-out goes without a
  session, never with one signed in since. An open My feedback reloads its list at the sign-out.
- `Pintiv.reset()` does nothing only when nothing was set since the last reset (no `identify` with a token, no
  non-empty `setContext`, no feedback sign-in) and this install sent or saved no feedback since (no feedback, pin
  reply, reaction or upvote): the installation ID, tour and an open feedback flow stay. A fresh install or an
  upgrade counts as changed, so the first reset is always a full one.
- `configure` and the app's first screen no longer start a thread of pintiv's: `configure` started a network
  thread to read `reset()`'s flag, and the first screen started pintiv's background thread (which then stayed) to
  read whether shake is off. Both are now read with the intro tour's state (the same file, on the tour's own
  thread, gone 200 ms later). Shake works from the first second, as before. What runs later before feedback
  opens is unchanged: saved feedback looked for once the app has been in the foreground for 3 seconds, Where users
  may get stuck, the tour's settings request and the "Is this fixed for you?" check.
- The "Saved…" and "N pieces of saved feedback sent" pills go above the Sent toast (with Undo), the Done bar and the
  comment field while feedback mode is up, instead of over them.
- `configure`: a later call that leaves out `haptics`, `usageAnalytics` or `diagnostics` keeps the earlier setting
  (an opt-out is never undone), and two calls at once agree on whether the project or host changed. The Java
  overloads are unchanged (one more takes `diagnostics`); in Kotlin, the options are now `Boolean?` (null: as set
  before, on by default), and apps built against 0.4.0 still link.
- Release builds minified by R8: a Flutter view is masked whole there too. Before, R8 renamed Flutter's view classes,
  so pintiv didn't recognize them and captured them as they were (0.4.0 has this gap). The SDK's own R8 rules now keep
  the names of every class it recognizes by name (Flutter's views, Compose's host view, AndroidX's `RecyclerView` and
  `NestedScrollView`), whatever the app's rules; with `pintiv-compose`, a Compose host is also recognized by its type.
  A pin on a `RecyclerView` row in a release build names its row by adapter position, as in a debug build. Nothing to
  add to your app's R8 rules.

Upgrade notes:

- `PintivEvent` has 18 new values: `UPDATES_POPOVER_SHOWN`, `UPDATES_TOGGLED`, `BUILD_REVIEW_CAPTURE_SAVED`, `BUILD_REVIEW_CAPTURE_SKIPPED`,
  `BUILD_REVIEW_TEAM_PIN_OPENED`, `BUILD_REVIEW_ASK_SHOWN`, `BUILD_REVIEW_ASK_DISMISSED`, `SANDBOX_SAMPLES_SHOWN`,
  `SANDBOX_SAMPLE_OPENED`, `SANDBOX_SAMPLE_REPLY_SHOWN`, `REPORTER_ASK_SHOWN`, `REPORTER_ASK_ANSWERED`,
  `REPORTER_ASK_DISMISSED`, `EMOJI_PICKER_OPENED`, `EMOJI_SEARCHED`, `FEEDBACK_ARCHIVED`, `FEEDBACK_RESTORED` and
  `COMMENT_DELETED`. `PintivEventProperties` has six new properties: `filters`, `target`, `size`, `sample`, `answer`
  and `on`. A `when` over `PintivEvent` with no `else` branch no longer compiles:
  give it a branch for each, or an `else`. Nothing is deprecated or removed.
- A reaction's `emoji` may now be any emoji, not only one of the five keys.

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
