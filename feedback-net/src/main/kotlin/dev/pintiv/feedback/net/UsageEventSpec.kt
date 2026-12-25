package dev.pintiv.feedback.net

/**
 * One of the SDK's own events as `POST /v1/sdk/events` takes it (the spec's `SdkAnalyticsEvent`): its camelCase name,
 * its properties (camelCase; whole numbers, fixed words or yes/no, never free text) and when it happened, in the
 * device's wall-clock milliseconds (sent as `sentAt`).
 */
internal class UsageEvent(val name: String, val props: Map<String, Any>, val sentAtMillis: Long) {
    override fun equals(other: Any?): Boolean =
        other is UsageEvent && other.name == name && other.props == props && other.sentAtMillis == sentAtMillis

    override fun hashCode(): Int = (name.hashCode() * 31 + props.hashCode()) * 31 + sentAtMillis.hashCode()

    override fun toString(): String = "UsageEvent($name, $props)"
}

/**
 * The properties each SDK event may carry on `POST /v1/sdk/events`, as the spec's `SdkAnalyticsEvent` lists them (a
 * unit test checks this table against the API's contract): the SDK sends exactly these, so the server never drops an
 * event for an extra key. Counts and fixed values only.
 */
internal object UsageEventSpec {
    enum class Kind {
        /** A whole number, 0 to [MAX_COUNT]. */
        COUNT,

        /** Whole milliseconds, 0 to [MAX_MS] (a year). */
        MS,
        BOOL,

        /** One of [Prop.values]. */
        ONE_OF,

        /**
         * A reaction: one of the five's old keys ([REACTION_KEYS], which this SDK sends for those), or any one emoji of at
         * most 32 UTF-8 bytes, sent as itself (the API's `emoji`, as iOS sends it). Never text a person typed: only an
         * emoji the server took as a reaction.
         */
        EMOJI,
    }

    class Prop(val kind: Kind, val required: Boolean, val values: List<String> = emptyList())

    const val MAX_COUNT: Long = 1_000_000
    const val MAX_MS: Long = 365L * 24 * 60 * 60 * 1000

    /** `entry`: how this feedback was opened. */
    val ENTRIES: List<String> = listOf("button", "shake", "pin_here", "point_out", "chooser", "placement", "other")

    /** `step`: where the flow was when it closed or was discarded. */
    val STEPS: List<String> = listOf("chooser", "pin", "comment", "draw", "sending")

    /** `screenCountBucket`: the screens this feedback covers so far. */
    val SCREEN_COUNT_BUCKETS: List<String> = listOf("0", "1", "2-3", "4-10", "11+")
    val TOUR_TIPS: List<String> = listOf("where_to_find", "where_to_find_text", "tap", "adjust", "after_send")
    val DRAW_TOOLS: List<String> = listOf("arrow", "box", "pen", "highlight", "hide")
    val PIN_MODE_TOOLS: List<String> = listOf("comment") + DRAW_TOOLS
    val PIN_FILTER_SOURCES: List<String> = listOf("bar", "top_right")
    val EXPIRY_REASONS: List<String> = listOf("age", "limit", "signOut", "hostChange", "refused", "unreadable", "userChanged")

    /** `charsBucket`: a sent comment's length (never the text). */
    val CHARS_BUCKETS: List<String> = listOf("1-19", "20-49", "50-99", "100-199", "200+")

    /** `source`: how images were attached (the Android SDK uses `picker` only). */
    val IMAGE_SOURCES: List<String> = listOf("picker", "paste", "drop")

    /** A reaction's `emoji` for the five older reactions: the API's five keys (`ReactionKey`). Any other goes as itself. */
    val REACTION_KEYS: List<String> = ReactionKey.entries.map { it.wire }

    /** `pinsFiltersApplied`'s yes-or-no filters: the ones the SDK's `filters` names are true, the others false. */
    val FILTER_NAMES: List<String> = listOf("show", "appVersion", "when", "status", "type")

    /**
     * A reaction's `on` (the SDK's `target`): the feedback, an app user's reply or a team reply. This SDK sends
     * `feedback`, and on App Review's review pins also `reply` and `team_reply`.
     */
    val REACTION_ON: List<String> = listOf("feedback", "reply", "team_reply")

    /**
     * A reaction's `from`: a chip already under the comment, the picker (the five under ☺, or the full picker's
     * categories), the full picker's Frequently used or its search, or the five a long press on a message opens.
     */
    val REACTION_FROM: List<String> = listOf("chip", "picker", "frequent", "search", "long_press")

    /** `reason`: why a web view in a screenshot was covered whole (its page couldn't be read). */
    val WEB_VIEW_COVER_REASONS: List<String> =
        listOf("timeout", "script_error", "js_off", "loading", "zoom", "frame", "closed_root", "no_root_watch")

    /** `answer`: "Is this fixed for you?"'s answer (Not now is `reporterAskDismissed`). */
    val FIX_ASK_ANSWERS: List<String> = listOf("fixed", "still_happening")

    /** `reason`: why App Review skipped a capture. */
    val BUILD_REVIEW_SKIP_REASONS: List<String> =
        listOf("lowData", "excludedScreen", "captureFailed", "screenChanged", "limit", "refused")

    private fun oneOf(values: List<String>, required: Boolean = true) = Prop(Kind.ONE_OF, required, values)
    private val count = Prop(Kind.COUNT, required = true)
    private val optionalCount = Prop(Kind.COUNT, required = false)
    private val step = oneOf(STEPS)
    private val tip = oneOf(TOUR_TIPS)

    /** What every event may carry (all optional). */
    val COMMON: Map<String, Prop> = mapOf(
        "msSinceOpen" to Prop(Kind.MS, required = false),
        "entry" to oneOf(ENTRIES, required = false),
        "screenCountBucket" to oneOf(SCREEN_COUNT_BUCKETS, required = false),
    )

    /** The events whose own properties are none beyond [COMMON]. */
    private val PLAIN: List<String> = listOf(
        "shortcutUsed", "shakeOpened", "draftRestored",
        "chooserShown", "chooserCaptureChosen", "chooserIdeasChosen", "chooserLinkOpened", "chooserDismissed",
        // pinModeLeftToScroll: older builds' (a drag left pin mode); a drag now scrolls the app (pinModeScrolled).
        "pickScreenShown", "pickScreenHintShown", "pinModeLeftToScroll",
        "pinPlaced", "areaSelected", "reviewOpened", "areaHidden", "screenshotRemoved", "pinMovedBeforeSend",
        "composerShown", "composerLowered", "composerRestored", "typeChosen", "sendTapped", "tryAgainTapped", "retried",
        "submitted", "submitFailed", "submitRetried", "submitDiscarded",
        "reportSavedOffline", "savedReportDiscarded",
        "signInShown", "signInSkipped", "signInStarted", "signInCompleted", "signInFailed",
        "pinOpened", "pinsStepped", "pinReplySent", "edgeMarkerClicked",
        "toolboxOpened", "toolboxClosed", "drawUndone",
        "similarUpvoted", "myFeedbackOpened", "myFeedbackItemOpened",
        "screenshotPromptShown", "screenshotPromptAccepted", "screenshotPromptDismissed", "poweredByTapped",
        "commentFieldOpened", "commentUndone", "imageRemoved", "imageLimitReached", "screenshotReviewed", "screenshotRemoveAsked",
        // Your own feedback or reply deleted from its thread, and your own comment edited, as the web SDK sends them.
        "commentDeleted", "commentEdited",
        // The API takes these too (sdk-web sends them); the Android SDK doesn't send them.
        "pinHovered", "pinsBrowseHidden", "pinOpenedFromBrowse",
        // The Updates popover (a person the app's identity covers update emails for), on every platform.
        "updatesPopoverShown",
        // Pin mode: the filters sheet opened from the filter button (iOS and this SDK).
        "pinsFiltersOpened",
        // Sample feedback in pin mode (a sandbox key only; on screen only).
        "sandboxSamplesShown", "sandboxSampleReplyShown",
        // A kept draft offered ("Continue your comment?") or discarded, and the pin nudged into place. This SDK sends them.
        "draftOffered", "draftDiscarded", "pinNudged",
        // "Sounds like…": the similar band's Upvote took the comment's place, and its Undo. This SDK sends them.
        "upvotedInstead", "upvotedInsteadUndone",
        // App Review (tester builds): a screen's masked image saved for this build; this SDK sends it.
        "buildReviewCaptureSaved",
        // App Review in pin mode: the open-a-screen tip shown or dismissed and a review pin's thread
        // opened. This SDK sends them (no properties of their own).
        "buildReviewAskShown", "buildReviewAskDismissed", "buildReviewTeamPinOpened",
        // iOS's answers and trust: the reply dot, fixed pins, the update nudge, What's sent and comments on the
        // whole screen. This SDK doesn't send them yet.
        "replyDotShown", "newReplyOpened", "fixedPinOpened", "updateNudgeShown", "screenshotPreviewOpened", "wholeScreenSent",
    )

    /** Each event's own properties, beyond [COMMON] (an own `entry` replaces the common one). Every SDK event the API takes. */
    val OWN: Map<String, Map<String, Prop>> = HashMap<String, Map<String, Prop>>().apply {
        for (name in PLAIN) put(name, emptyMap())
        put("opened", mapOf("entry" to oneOf(ENTRIES), "haptics" to Prop(Kind.BOOL, required = false)))
        for (name in listOf("closed", "cancelled", "feedbackDiscardAsked", "feedbackDiscarded")) put(name, mapOf("step" to step))
        put("pickScreenCancelled", mapOf("sent" to count))
        put("launcherMoved", mapOf("side" to oneOf(listOf("left", "right"))))
        put("outboxSent", mapOf("count" to count))
        put("savedReportSent", mapOf("waitSeconds" to count))
        put("savedReportExpired", mapOf("reason" to oneOf(EXPIRY_REASONS)))
        // App Review (tester builds): a screen not saved, and why (never the screen, its key or its image); this SDK sends it.
        put("buildReviewCaptureSkipped", mapOf("reason" to oneOf(BUILD_REVIEW_SKIP_REASONS)))
        put(
            "pinsShown",
            mapOf("count" to count, "anchored" to optionalCount, "byScroll" to optionalCount, "byScreen" to optionalCount, "offscreen" to optionalCount),
        )
        // `from`: the web's pin mode tools at the bottom (`bar`) or a phone browser's filter (`top_right`); this SDK doesn't send it.
        put("pinsScopeChanged", mapOf("scope" to oneOf(listOf("mine", "all")), "from" to oneOf(PIN_FILTER_SOURCES, required = false)))
        // `count`: the badge; and which filters differ, each a yes or no (the SDK's `filters`, as iOS sends them).
        put(
            "pinsFiltersApplied",
            mapOf("count" to count, "from" to oneOf(PIN_FILTER_SOURCES, required = false)) +
                FILTER_NAMES.associateWith { Prop(Kind.BOOL, required = false) },
        )
        // The pin dropped again after the comment was swiped down (iOS; Android's grabber) or closed with × (Android).
        put("pinRedropped", mapOf("via" to oneOf(listOf("swipe_down", "close_button"))))
        // The comment sheet's × or grabber, counted at the tap.
        put(
            "commentSheetClosed",
            mapOf(
                "via" to oneOf(listOf("close_button", "swipe_down")),
                "kept" to Prop(Kind.BOOL, required = true), "pinModeOn" to Prop(Kind.BOOL, required = true),
            ),
        )
        put("drawToolUsed", mapOf("tool" to oneOf(DRAW_TOOLS)))
        // The web's pin mode tools (sdk-web sends them); this SDK doesn't.
        put("pinModeToolPicked", mapOf("tool" to oneOf(PIN_MODE_TOOLS)))
        // The web's scroll under pin mode (sdk-web sends it); this SDK doesn't.
        put("pinModeScrolled", mapOf("axis" to oneOf(listOf("x", "y"))))
        put("pinModeColorChanged", mapOf("kind" to oneOf(listOf("default", "custom"))))
        // The app scrolled under pin mode, once per settled scroll of the person's: the way it mostly went.
        put("pinModeScrolled", mapOf("axis" to oneOf(listOf("x", "y"))))
        // The web's pintiv button moved, once per drop (sdk-web sends it); this SDK doesn't.
        put("pintivButtonMoved", mapOf("side" to oneOf(listOf("left", "right")), "by" to oneOf(listOf("drag", "keyboard"))))
        put("similarShown", mapOf("count" to count))
        // Sample feedback: which sample opened, 1 to 3.
        put("sandboxSampleOpened", mapOf("sample" to count))
        for (name in listOf("tourTipShown", "tourTipDone", "tourSkipped")) put(name, mapOf("tip" to tip))
        put(
            "commentSent",
            mapOf(
                "charsBucket" to oneOf(CHARS_BUCKETS), "screenshot" to oneOf(listOf("kept", "removed", "none")),
                "imagesCount" to count, "drew" to Prop(Kind.BOOL, required = true), "updates" to Prop(Kind.BOOL, required = true),
            ),
        )
        put("imageAttached", mapOf("source" to oneOf(IMAGE_SOURCES), "count" to count))
        put("screenshotRemoveCancelled", mapOf("via" to oneOf(listOf("keep", "hide_part"))))
        // The API takes any one emoji (at most 32 bytes) or the five old keys: this SDK sends the key for the five and
        // any other emoji as itself, as iOS does.
        for (name in listOf("reactionAdded", "reactionRemoved")) {
            put(
                name,
                mapOf(
                    "emoji" to Prop(Kind.EMOJI, required = true),
                    "on" to oneOf(REACTION_ON, required = false),
                    "from" to oneOf(REACTION_FROM, required = false),
                ),
            )
        }
        put("emojiPickerOpened", mapOf("on" to oneOf(REACTION_ON)))
        // Where the upvote came from: this SDK sends `box` (the thread's upvote box), as iOS does.
        for (name in listOf("pinUpvoted", "pinUnupvoted")) put(name, mapOf("from" to oneOf(listOf("box", "picker", "similar"), required = false)))
        put("threadOpened", mapOf("from" to oneOf(listOf("pin_mode", "browse"))))
        // Your own feedback archived (the thread's ⋮ menu) or put back (the snackbar's Undo, My feedback).
        put("feedbackArchived", mapOf("from" to oneOf(listOf("menu"))))
        put("feedbackRestored", mapOf("from" to oneOf(listOf("toast", "my_feedback"))))
        put("pinsBrowseShown", mapOf("count" to count))
        put("emojiSearched", mapOf("count" to count))
        // The web's (the API takes them from every SDK); this SDK doesn't send them.
        put("commentsToggled", mapOf("state" to oneOf(listOf("on", "off")), "via" to oneOf(listOf("button", "label", "shortcut", "done", "esc"))))
        put("pinPreviewShown", mapOf("comments" to count, "loaded" to Prop(Kind.BOOL, required = true)))
        // Updates turned on or off for the feedback being written (never the email or a name), on every platform.
        put("updatesToggled", mapOf("on" to Prop(Kind.BOOL, required = true), "via" to oneOf(listOf("app", "pintiv"))))
        // The web's own pin moved, before or after Send (this SDK's move before Send is `pinMovedBeforeSend`); this
        // SDK doesn't send it.
        put("pinMoved", mapOf("when" to oneOf(listOf("before_send", "after_send")), "by" to oneOf(listOf("drag", "keyboard"))))
        // Where users may get stuck's delivery (the web's, and this SDK's): a day's batch sent (its
        // screens) or dropped (why).
        put("stuckSignalsSent", mapOf("count" to count))
        put("stuckSignalsDropped", mapOf("reason" to oneOf(listOf("old", "retries", "refused", "lost"))))
        // A web view in a screenshot covered whole: only the reason, never a URL or the page. iOS sends it; this SDK
        // doesn't yet.
        put("webViewCoveredWhole", mapOf("reason" to oneOf(WEB_VIEW_COVER_REASONS)))
        // iOS's answers and trust: a busy spot's pins spread out (`size`, how many) and What's sent's screenshot
        // turned off, comments on the whole screen started. This SDK doesn't send them yet.
        put("clusterExpanded", mapOf("size" to count))
        put("screenshotTurnedOff", mapOf("from" to oneOf(listOf("preview"))))
        put("wholeScreenStarted", mapOf("from" to oneOf(listOf("pill", "voiceover"))))
        // The comment sheet swiped down (Android: or Back) with something in it: "Discard your comment?" and its answer.
        put("discardPromptShown", emptyMap())
        put("discardPromptAnswered", mapOf("answer" to oneOf(listOf("keep", "discard"))))
        // "Is this fixed for you?": the ask shown, answered (the answer, never its text) or dismissed
        // (Not now, ✕, a tap outside or back).
        put("reporterAskShown", emptyMap())
        put("reporterAskAnswered", mapOf("answer" to oneOf(FIX_ASK_ANSWERS)))
        put("reporterAskDismissed", emptyMap())
    }

    /** Every property [name] may carry: [COMMON], then its own; null when it isn't an SDK event the API takes. */
    fun props(name: String): Map<String, Prop>? {
        val own = OWN[name] ?: return null
        return COMMON + own
    }

    /**
     * The event as sent: only the properties its spec lists, each checked (a count clamped to its range); null when
     * [name] isn't an SDK event or a required property is missing or not one of its values. An optional property that
     * doesn't fit is left out.
     */
    fun event(name: String, candidates: Map<String, Any?>, sentAtMillis: Long): UsageEvent? {
        val spec = props(name) ?: return null
        val props = LinkedHashMap<String, Any>()
        for ((key, prop) in spec) {
            val value = candidates[key]?.let { fit(it, prop) }
            if (value == null) {
                if (prop.required) return null
                continue
            }
            props[key] = value
        }
        return UsageEvent(name, props, sentAtMillis)
    }

    /** [value] as [prop] takes it, or null when it can't be. */
    fun fit(value: Any, prop: Prop): Any? = when (prop.kind) {
        Kind.COUNT -> wholeNumber(value)?.coerceIn(0L, MAX_COUNT)
        Kind.MS -> wholeNumber(value)?.coerceIn(0L, MAX_MS)
        Kind.BOOL -> value as? Boolean
        Kind.ONE_OF -> (value as? String)?.takeIf { it in prop.values }
        Kind.EMOJI -> (value as? String)?.takeIf { it in REACTION_KEYS || isOneEmoji(it) }
    }

    /**
     * Whether [s] is one emoji as the API's `ReactionEmoji` takes it: 1 to 32 UTF-8 bytes, every code point an emoji's
     * (a pictograph, a symbol, a regional indicator, a keycap's digit, `#` or `*`, a skin tone, a joiner or a variation
     * selector), never a letter, a space or a control character, and starting with something that shows.
     */
    fun isOneEmoji(s: String): Boolean {
        if (s.isEmpty() || s.toByteArray(Charsets.UTF_8).size > MAX_EMOJI_BYTES) return false
        var i = 0
        var visible = false
        var first = true
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val joiner = cp == 0x200D || cp == 0xFE0F || cp == 0xFE0E || cp == 0x20E3 || cp in 0x1F3FB..0x1F3FF || cp in 0xE0020..0xE007F
            val keycapBase = cp == '#'.code || cp == '*'.code || cp in '0'.code..'9'.code
            val pictograph = (cp >= 0x2000 || cp == 0xA9 || cp == 0xAE) && !joiner && Character.getType(cp).let {
                it == Character.OTHER_SYMBOL.toInt() || it == Character.MATH_SYMBOL.toInt() || it == Character.OTHER_PUNCTUATION.toInt() ||
                    it == Character.UNASSIGNED.toInt()
            }
            val tagOrRegional = cp in 0x1F1E6..0x1F1FF
            // A character with an emoji form, written with U+FE0F (ℹ️, 〰️): never an ASCII letter or digit alone.
            val presented = cp >= 0x80 && !joiner && i + Character.charCount(cp) < s.length && s[i + Character.charCount(cp)].code == 0xFE0F
            when {
                first && joiner -> return false
                keycapBase -> if (!(i + 1 < s.length && (s[i + 1].code == 0xFE0F || s[i + 1].code == 0x20E3))) return false
                pictograph || tagOrRegional || presented -> visible = true
                joiner -> Unit
                else -> return false
            }
            if (keycapBase) visible = true
            first = false
            i += Character.charCount(cp)
        }
        return visible
    }

    /** The API's longest emoji, in UTF-8 bytes. */
    const val MAX_EMOJI_BYTES: Int = 32

    private fun wholeNumber(value: Any): Long? = when (value) {
        is Int -> value.toLong()
        is Long -> value
        is Short -> value.toLong()
        is Byte -> value.toLong()
        else -> null
    }
}
