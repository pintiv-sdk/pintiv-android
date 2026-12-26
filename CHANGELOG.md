# Changelog

All notable changes to the pintiv Android SDK. Versions follow [Semantic Versioning](https://semver.org);
before 1.0.0, a minor version may change the public API.

## [0.6.1] - 2026-12-25

Fixed:

- Private fields stay covered when the keyboard has pushed the screen up. With the keyboard open, a password, card,
  one-time-code or marked field could show in the screenshot next to its mask; masks now follow the screen as it
  is shown, and when that can't be known for certain there is no screenshot (feedback goes text-only).
- Carousels that show the edge of the next card: a private card is now covered on the part that shows.
- One-time codes with one box per digit (AndroidX's `smsOTPCode1` to `smsOTPCode8`) are masked, at every level.
- `Modifier.pintivMask()` works in any order with other modifiers, `clearAndSetSemantics` included, and covers what
  the marked content draws outside its own bounds.
- Compose fields with a combined or custom content type stay masked on newer Compose UI versions; a content type
  pintiv can't read is now treated as private.
- Content that a View animation moves, or that is still leaving the screen, is no longer shown unmasked: pintiv
  waits for it, then covers the area it can draw in.
- Content hidden just before feedback opens is no longer in the screenshot from an older frame.
- `SurfaceView` content (video, maps, camera, GL) stays black in screenshots, as a secure surface must; a surface
  can be included with `pintivMasked = false`.
- A dialog or pop-up showing an image that only the GPU can draw no longer costs the whole screenshot: on Android 9
  and later it is drawn, and on Android 8 its window is covered and the rest of the screen kept.
- The docs now say exactly what is masked, and what isn't, in these cases.
- `Pintiv.isEnabled = false` now stops everything at once, as the way to withdraw consent: the network layer refuses
  every request from that moment, right before it's made (comments, comments held for Undo, replies, reactions,
  upvotes, edits, similar-feedback text, error reports, usage counts, saved reports). Open feedback closes, and so do
  the chooser, My feedback, the pick-a-screen pin, a tip and the screenshot prompt. A comment being written is kept on
  the device and offered back once pintiv is on again; comments already sent but still held for Undo are saved on the
  device for their sender, unsent while off. The React Native, Capacitor and Flutter packages turn it off through the
  same switch.
- A screen named with `setScreen` stays named, and excluded, after another activity comes and goes (a payment screen,
  an ad, pintiv's own photo picker): each activity keeps its own name. pintiv's own activities never take a name.
- The project's remote off switch, the screens excluded in the dashboard and Screenshot privacy are kept on the device
  from the last settings read, and apply from the app's first moment, before this launch's settings arrive.
- Android's screenshot detection (Android 14 and later, which tells the person the app detected their screenshot) is
  registered only when the last settings read had the screenshot prompt on, never on a device that hasn't read them,
  and it's unregistered when the prompt or pintiv is turned off. The accelerometer listens for shake only when the
  last settings read had shake on (an unknown setting was treated as on). The README names Android's message and how
  to remove the permission.
- pintiv no longer sets `URLConnection.defaultUseCaches`, a value shared by the whole process: the host app's own
  `HttpURLConnection`s keep their HTTP cache.
- "Is this fixed for you?": "Attach this screen" on the Still happening reply starts unticked every time, so the
  screen is sent only when the person ticks it.
- A comment the server refuses after feedback has closed (Done sends the last comment just before closing) now says so
  in a pill over the app: "Couldn't send. It's kept for the next time you open feedback." Like the Sent pill, it waits
  while the app holds pintiv's prompts.
- A release build on `PintivApiHost.STAGING` is no longer a tester build: only a debuggable app or
  `build = PintivBuild.TESTING` makes one, so a store release left on staging never turns on App Review's screen
  capture or features set to testers. Release builds given to testers on staging need `build = PintivBuild.TESTING`.
  The React Native, Capacitor and Flutter packages don't pass `build` yet: on Android, their release builds on
  staging are store builds too.
- Feedback sent with an expired or refused identity token (`401`) is no longer lost: it's kept on the device for the
  person who wrote it and sends as soon as `Pintiv.identify` gives a new token for that same person (never with
  anyone else's token). `submitFailed` then carries `reason: identityToken`.
- Renewing the identity token for the same person (the same `sub`) no longer closes the "Is this fixed for you?"
  sheet or drops its typed reply; only a change of person resets it.
- `identify` logs a warning in debug builds when the token has no text `sub` (missing, empty or a number), which
  pintiv's server refuses. The README now says to renew the token before it expires and that `sub` must be text.

## [0.6.0] - 2026-12-25

Added:

- Nudge the pin: while the comment is written, the dropped pin can be held and dragged; the keyboard and the text
  stay, a dashed outline follows the element under the pin, and letting go keeps the new spot. TalkBack's "Move pin"
  steps it through the nearest elements. New event: `pinNudged`.
- Continue your comment: × (or Back once the sheet is down, another screen coming to the front, the activity finishing) keeps an unsent
  comment for 24 hours, and a comment open when the app goes to the background is written to the device, so it
  survives the app being ended (`no_backup/pintiv/draft`: app-private, never backed up, the masked screenshot only
  with the person's hidden areas painted in, written and read off the main thread, read only once pin mode opens).
  The next time pin mode opens, "Continue your comment?" offers it back (Continue, or "Go to <screen> to continue"
  on another screen) or Discards it. A project or host switch, `reset()` or identifying someone else drops it; it
  is offered only to the person who wrote it. × no longer asks "Discard this feedback?" (`feedbackDiscardAsked` and
  `feedbackDiscarded` are no longer sent). New events: `draftOffered`, `draftDiscarded` (`draftRestored` now also
  means Continue).
- "Sounds like…": similar feedback is asked for from 3 words (was 12 characters), still after a pause, and shows in
  a band on top of the comment sheet: "Sounds like", the item's first line, "▲ n · Upvote". Upvote now adds the
  vote instead of sending the comment ("Upvoted instead. Your text wasn't sent.", with Undo for 5 seconds; the
  item's pin shows a halo meanwhile); Undo takes the upvote back and brings the comment back. New events:
  `upvotedInstead`, `upvotedInsteadUndone`.
- `Pintiv.holdsPrompts` (true or false, false by default, never kept between launches): while it's true, pintiv
  shows nothing on its own ("Is this fixed for you?", the tip pointing at the app's feedback button, the screenshot
  feedback prompt, the "saved feedback sent" pill). What the person opens still opens, the floating button stays,
  sending and usage counts go on, and nothing is deleted. Set back to false, a held "Is this fixed for you?" shows a
  second later. A card already open stays open when a hold starts.
- `PintivBuild` in `Pintiv.configure(…, build = PintivBuild.TESTING)`: marks a testing build (an internal, closed
  or open testing track, which Google Play doesn't tell the app) on every server, production included, so its
  feedback shows as Play testing and the SDK treats it as a tester build. `PintivBuild.AUTOMATIC` (the default) keeps
  0.5.0's behavior; a debuggable app still reports `debug`. Apps built against 0.5.0 keep linking.
- For pintiv's own cross-platform packages (React Native, Flutter, Capacitor, Kotlin Multiplatform), never for apps
  (`@PintivWrapperApi`, not public API): `setWrapperOwnsShake` (the wrapper's development build owns the shake),
  `setAnchorIdentifierProvider` (a pin's anchor from a view's wrapper ID, such as React Native's `testID`), and the
  content hook (`PintivContentHook`, `PintivContentProvider` and its answer types), through which a wrapper's view
  answers for its own masks and pin anchors.

Changed:

- A dialog or bottom sheet in its own window (a `Dialog`, `BottomSheetDialog`, `DialogFragment`, Compose `Dialog` or
  `ModalBottomSheet`, React Native `Modal`) is a screen of its own in pin mode: it shows only its own pins, never the
  screen's under it or another sheet's, and its "above" and "below" markers and "n of N" count only those. Pins on it
  are anchored to its own views (they were anchored to the screen under it). Without a name its key is the screen's
  name and `/Dialog<…>` with the first identifier in its content (a resource ID, a test tag, a `testID`), the same on
  every launch and build; `setScreen` while it's on show names it (and, as before, the screen). Feedback left on a
  sheet (and Similar feedback there) goes under the sheet's key. Pins kept under the screen's name before show on such
  a sheet only where their view is found on it by its identifier, and not on the screen under it as well. "Continue your comment?" and "Is this fixed for you?" name such a sheet
  "a sheet on <screen>" ("Go to a sheet on Home to continue").
- An opened pin's thread is complete and steady from its first frame: its age and its reactions show at once (from
  the pins list), and a comment longer than the list's preview shows its whole words and an ellipsis until the full
  text takes its place, line for line. The add-reaction button keeps its room, so the text never re-wraps when
  reactions come in; a thread's image fades in its fixed-size slot.
- The upvote box reads in every state, theme and accent (its chevron and count at 4.5:1 or better): upvoted on a dark
  card, white on the accent (the accent darkened only as far as white needs).
- Your own thread shows "Y" in its header and beside "You", as your pins do, and so does a pin you just sent.
- A button filled with the accent (Edit's Save, Reply's and the comment sheet's Send) gets a 1.5 dp edge when the accent
  barely shows on the card behind it: dark ink on a white or very light accent, white on a very dark one in dark mode.
- The thread card's shadow follows its rounded corners on every side.
- "Is this fixed for you?" waits, with no code, while the app shows one of its dialogs or bottom sheets (Views, Compose
  or React Native) or the keyboard is up, and while Google Play's billing activity is on top. Once nothing holds it, it
  waits one more second, so it doesn't open between two screens. An ask that never showed isn't reported as shown and
  comes back in a later session; one that couldn't open (its window gone) stays held instead of being used up. The
  tour's tip waits for the app's dialogs and sheets too.
- Pin mode has no Done bar after a send: × top left leaves pin mode, and a tap anywhere comments again.
- While a comment is written, other people's pins stay in sight on the frozen screen (they take no taps then; the
  stepper waits). Your own pins show "Y" instead of pintiv's mark.
- The comment sheet swiped down (or Back) with text typed, an image or a drawing asks "Discard your comment?" first,
  quoting the comment: the sheet and the keyboard go down and the pin stays until it's answered. Keep it lifts the pin
  with the comment kept ("Your comment is kept. Tap where to pin it."); Discard drops the pin and the comment, and pin
  mode is as it opens. With nothing in it, there's no question. The sheet's × still keeps the comment without asking.
  New events `discardPromptShown` and `discardPromptAnswered` (its answer, `keep` or `discard`, in pintiv's usage counts
  only); `commentSheetClosed`'s `via` is `swipe_down` for Back too, counted once the question is answered.
- × and the filter button stay live in pin mode, also while a comment is written: Filters opens over the waiting pin,
  and the pin, its sheet and its text are there again when it closes (Apply shows the other pins again). Opened while
  typing, the keyboard goes down, Filters takes its whole height and the keyboard comes back when it closes. Back
  closes Filters first. × while the pin waits to drop again never asks: the comment is kept for "Continue your
  comment?".
- The pins' filters: both types picked is the same as none, as on the web (no badge, no `type` in
  `pinsFiltersApplied`); an app version the web wouldn't take (over 64 characters, or with a comma) is never a filter.
  Opening the filters sends `pinsFiltersOpened`.
- The thread's title is always "Feedback", with the status beside it, whatever the feedback's type.
- The add-reaction button is the outlined smiley in a small gray pill (never a colored emoji). On a comment or reply
  with no reactions it sits at the right of the text's first line; once there are some, it follows the chips under
  the text, which line up with the text's left edge.
- `pinUpvoted` and `pinUnupvoted` say where the upvote came from: `from` `box`, the thread's upvote box.
- The "Go to the screen" hint reads "1. Navigate to the screen you want / 2. Then tap this icon to drop feedback",
  and the scroll hint "1. Scroll or go to the screen you want / 2. Then tap this icon to drop feedback".
- Against a server that sends no name for a pin, the fallback author names read "App user" and "Another app user"
  (were "A tester" and "Another tester").
- The drawing tools open from the comment field's Draw; pin mode no longer has its own pencil. The bar shows the color
  button first (where × was), then arrow, box, pen, highlight, hide and undo, with Done beside it. Done (or Back)
  closes the tools and goes back to the comment with the keyboard; the drawing stays.
- The color button shows the color in use and opens a color menu: red, orange, yellow, green, blue, black, white, and
  "Custom color…", which opens pintiv's own color picker. The last color stays picked while the app runs (never saved
  to disk). The color button is off with Hide, which is always black. Marks are drawn in their real color on the
  phone; the server still keeps only red, yellow, blue and white, so each mark goes as the nearest of those.
- Your own feedback's ⋮ menu starts with Edit while the team hasn't replied or set a status: your text becomes the
  field, the cursor at its end and the keyboard up, with Cancel and Save. If the team acted meanwhile, Save keeps the
  text and says "The team has replied, so this can't be edited now." Saving sends `commentEdited` (no properties,
  never the text).
- Archive shows in the ⋮ menu only when the project's My feedback is on (with it off, nothing could be restored).
- Deleting your reply after the team has acted says "The team has replied, so this can't be changed now." under it,
  and that reply's ⋮ goes; the ⋮ also goes once the server says the reply can no longer be changed.
- In pin mode, a drag scrolls the app under it, pin mode staying on, instead of leaving pin mode for "Go to the
  screen". Whatever scrolls under the finger scrolls as it would without pintiv: lists, pages, horizontal carousels,
  nested scrolling, Views and Compose. A drag is a finger that moves past the touch slop: a tap still drops a pin, and
  a drag never does. The tint stays, × and the pins' controls stay, and the pins move with what they point at, frame
  by frame; a pin that leaves the screen joins "↑ n above" or "↓ n below", which count live. The hint hides from the
  touch until the scroll has settled (after any fling); then the screen freezes again where it is, with a new masked
  screenshot, so the next pin and its screenshot are of what shows now. While a pin waits for its comment (its sheet
  open), a drag doesn't scroll. With drawings or hidden areas on the frozen screen, a drag doesn't scroll either.
  TalkBack's scroll forward and back scroll the app the same way, in place of the "Scroll the app first" action.
- The status bar stays as the app has it in feedback mode, from the moment it opens until it closes: visible (it
  no longer hides on Android 11 and later), or hidden when the app hid it itself (a full-screen player, a game). The
  app behind never lays out again when feedback opens, scrolls or closes, and × and the filter button sit below the
  bar, in the same place at rest, while the app scrolls, after it and with a pin waiting. The bar's icons keep the
  app's light or dark look.
- At rest, the stepper shows the topmost pin on screen ("1 of 5"), and "–" only when no pin is on screen; ‹ and ›
  step on from it.
- The stepper counts the pins in screen order, top to bottom. ‹ and › scroll the app so that pin sits near the
  middle of the screen (or as near as the content lets it), smoothly, or at once with Remove animations on, then
  open its thread. "↑ n above" and "↓ n below" do the same for the nearest pin that way.
- A comment still held behind "Sent" (its Undo) goes at once when the app scrolls.
- A pin with no view of its own (placed by its x and y) follows the view under it, and once that view goes (a list
  reused its row), the scrolling view it's in: scrolled away and back, it comes back with its content. Off-screen pins
  count in the order of the content (their list row) for the stepper and the edge markers.
- When the screen can't be frozen again after a scroll (a screen marked secure: pintiv never captures it), the last
  screenshot shows again with its pins where they were on it.
- The live view tree is read once per frame of the app while it scrolls (about 1 ms on a list of 30 rows on an
  emulator); a tree whose read takes over 4 ms is read every second to fourth frame instead.
- `PintivEvent.PIN_MODE_LEFT_TO_SCROLL` (`pinModeLeftToScroll`) is removed with the drag that left pin mode.
  `PintivEvent.PIN_MODE_SCROLLED` (`pinModeScrolled`) counts each scroll of the person's in pin mode once it has
  settled, with `PintivEventProperties.axis`: `x` (across) or `y` (up and down). The stepper's and the edge markers'
  own scrolls aren't counted.

- A change made in pintiv's dashboard shows in the app at once, with nothing opened. While the app is in the
  foreground, pintiv waits on the server's change signal (one request at a time, on its own background thread,
  cancelled when the app goes to the background) and fetches the settings again when they change; the settings are
  also asked for when the floating button first shows in a launch and on every return to the foreground, whatever
  their age, with `If-None-Match` (a `304` keeps the copy). When the theme or accent colors, "Powered by pintiv",
  statuses, the tour or features change, the floating button, its tip, "Go to the screen"'s pin and an open
  feedback overlay (pin mode, its pins, the comment sheet) take it now, colors in a 0.2 s crossfade (none with the
  phone's animations off); the chooser and My feedback take it when they next open. An open overlay is rebuilt in
  the new colors, and closes when feedback or pins are turned off, only when nothing would be lost (nobody writing,
  no thread, menu, filters or question open): otherwise it waits. A tip the settings turn off goes at once. The floating button starts in the theme kept from the last launch
  (`shared_prefs/pintiv_branding.xml`: the Branding and a SHA-256 of the project key and server, deleted by every
  `reset()`), and the kept theme is always the newest answer's. The debug API adds `PintivDebug.floatingButtonColor` and `PintivDebug.isFreshConfigWaiting`.

- The comment box is a rounded sheet, as designed: the field on top, then Screenshot, Images (with its count), Draw
  and Updates as round buttons under it, with × and Send on the right. Send is dimmed until there's text. Added
  images show as thumbnails between the field and the buttons, each with its own remove ×. The sheet reaches the
  screen's bottom edge behind the keyboard, light or dark, so the app never shows between them; on short screens the
  thumbnails give way first, and the field and the buttons always stay. × (or the grabber) closes the sheet and keeps
  pin mode on: the comment is kept, the pill reads "Your comment is kept. Tap where to pin it.", and the next tap
  drops the pin and reopens the sheet with it. The type chip (⋯) is gone from the sheet. New events:
  `commentSheetClosed` (`via` `close_button` or `swipe_down`, at the tap) and `pinRedropped` (the same `via`).

- The floating pintiv button (and the pin while you choose a screen) has a 2 dp ring and its mark in the pin's edge
  color, in every color: white on a dark or strong color, dark ink on a light one. It restyles at once when a new
  config changes the color. The tour's outline around an element and the magnifier's ring get a thin line in the edge
  color beside the accent, and the others' pins turn the rule around on a light color (a dark disc with the color as
  its ring and number).

- A capture takes up to about 35 ms longer from call to masked image (two screen frames, less on faster screens): it
  checks the masks again two frames later before keeping the copy. The main thread walks the view tree once more,
  and three more times for each try while the screen keeps moving.
- Screenshot privacy with a wrapper SDK's view (a content provider: `pintiv_flutter`'s Flutter view, the Capacitor
  plugin's web view): its password and one-time-code fields are masked at every level from its answer, and the view is
  covered whole at every level, "Hide nothing" included, when it gives no complete, settled answer in time. A view
  with no provider is masked by the SDK's own rules, so at "Hide nothing" nothing in it is covered.

Fixed:

- A wrapper SDK's view that got its content provider while a capture waited for another view's answer (an activity
  just recreated, a Flutter view registered late) was captured by the SDK's own rules, so at "Hide nothing" nothing in
  it was masked. It is now covered whole at every level, as a view that doesn't answer in time.
- A dashboard color saved while the app scrolls under pin mode (a drag or fling, the stepper's or an edge marker's
  scroll) waits until the screen has frozen again, so the scroll is never cut off and pin mode never shows the screen
  from before it. Pin mode rebuilt in new colors keeps its pins (yours with "Y") on screen at once, instead of
  showing none until they're fetched again. The new colors stay readable where the accent is text or a line: the
  custom color picker's Cancel, the color menu's selected swatch, the selected drawing tool on a dark accent, and the
  thread's Edit field outline. Your pins' "Y" and ring follow the pin visibility rule for their own disc's color.
  "Go to the screen"'s pin keeps a color that came while it showed when it's moved. The debug API adds
  `PintivDebug.isPinModeScrolling`.

- Picking 👍 on someone's feedback in a pin's thread no longer upvotes it. 👍 is now a reaction like any other on
  the feedback too: it shows as a chip with its own count (👍 reactions given on the web or by the team too), counts
  toward the comment's 20 emoji, and is reported as `reactionAdded` / `reactionRemoved`. The upvote is its own box at
  the right of the comment (an up chevron over the count, yours outlined), as on iOS and the web: only the box
  upvotes, reported as `pinUpvoted` / `pinUnupvoted`, and its count is apart from the 👍 count.

- A screenshot taken while a list was still scrolling could show the edge of private content beside its mask. A
  capture is now kept only when the masks held still while it was taken. While the screen keeps moving, it tries
  again for about a second, then sends the feedback without a screenshot. A list that moved a few pixels during a
  capture no longer makes it give up at once, and Compose list items that aren't on screen no longer count.

- Pins no longer disappear when the brand color is white or very light. A pin color with under 3:1 contrast with
  white (WCAG 2.2's non-text contrast) now draws in dark ink `#040838` everything that was white on a pin: the dropped
  pin's border and the hole in it, the ring and number or initials on numbered, avatar and sample pins, your pins'
  mark and ring, and the above and below markers. Other colors keep white. The pin's color and its edge are then
  always opposites, so one of them stands out on any screen.
- App Review no longer turns feedback off for the rest of a launch when a window it watched for taps went away while
  it stopped watching (a race with the garbage collector). Each watch comes off on its own, and a failure while App
  Review cleans up stays in App Review: App Review stays off for the launch, feedback stays on.
- On Android 7 to 10, a screenshot taken with the keyboard up says so (`meta.capture.keyboardVisible`): it was always
  false below Android 11.
- `shakeOpened` is counted once each time a shake opens feedback, also when the open waited for the project's settings,
  and never when nothing opened.

Upgrade notes:

- `PintivEvent` has 12 new values: `PIN_MODE_SCROLLED`, `PINS_FILTERS_OPENED`, `COMMENT_SHEET_CLOSED`, `PIN_REDROPPED`,
  `DISCARD_PROMPT_SHOWN`, `DISCARD_PROMPT_ANSWERED`, `COMMENT_EDITED`, `PIN_NUDGED`, `DRAFT_OFFERED`, `DRAFT_DISCARDED`,
  `UPVOTED_INSTEAD` and `UPVOTED_INSTEAD_UNDONE`; `PintivEventProperties` has one new property, `axis`.
  `PIN_MODE_LEFT_TO_SCROLL` is removed (a drag scrolls the app in pin mode now). A `when` over `PintivEvent` with no
  `else` branch needs a branch for each new value and none for the removed one.
- `feedbackDiscardAsked` and `feedbackDiscarded` are no longer sent (× keeps the comment instead of asking).
- A dialog or bottom sheet is a screen of its own for pins and feedback: name one with `setScreen` while it's on show
  if two sheets share their content (see "Dialogs and bottom sheets" in the install guide).
- `PintivNetwork.setContactEmail` is `@Deprecated` (its docs already said so): the server ignores a contact email.
  This version still sends it. Give an identity token with an `email` claim, or use sign-in for updates, instead.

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
