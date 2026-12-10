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
    val EXPIRY_REASONS: List<String> = listOf("age", "limit", "signOut", "hostChange", "refused")

    /** `charsBucket`: a sent comment's length (never the text). */
    val CHARS_BUCKETS: List<String> = listOf("1-19", "20-49", "50-99", "100-199", "200+")

    /** `source`: how images were attached (the Android SDK uses `picker` only). */
    val IMAGE_SOURCES: List<String> = listOf("picker", "paste", "drop")

    /** A reaction's `emoji` as this SDK sends it: the API's five keys (`ReactionKey`), never an emoji a person typed. */
    val REACTION_KEYS: List<String> = ReactionKey.entries.map { it.wire }

    /** A reaction's `on`: the feedback, an app user's reply or a team reply. */
    val REACTION_ON: List<String> = listOf("feedback", "reply", "team_reply")

    /** A reaction's `from`: a chip already under the comment, the picker, its frequent row or its search. */
    val REACTION_FROM: List<String> = listOf("chip", "picker", "frequent", "search")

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
        // The API takes these too (sdk-web sends them); the Android SDK sends them from the threads and pins while
        // browsing, in a later round.
        "commentEdited", "commentDeleted", "pinHovered", "pinsBrowseHidden", "pinOpenedFromBrowse",
        // The web's and iOS's Updates popover (a person the app's identity covers); this SDK doesn't send it yet.
        "updatesPopoverShown",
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
        put(
            "pinsShown",
            mapOf("count" to count, "anchored" to optionalCount, "byScroll" to optionalCount, "byScreen" to optionalCount, "offscreen" to optionalCount),
        )
        put("pinsScopeChanged", mapOf("scope" to oneOf(listOf("mine", "all"))))
        put("pinsFiltersApplied", mapOf("count" to count))
        put("drawToolUsed", mapOf("tool" to oneOf(DRAW_TOOLS)))
        put("similarShown", mapOf("count" to count))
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
        // The API takes any one emoji (at most 32 bytes) or the five old keys; this SDK sends the keys only.
        for (name in listOf("reactionAdded", "reactionRemoved")) {
            put(
                name,
                mapOf(
                    "emoji" to oneOf(REACTION_KEYS),
                    "on" to oneOf(REACTION_ON, required = false),
                    "from" to oneOf(REACTION_FROM, required = false),
                ),
            )
        }
        put("emojiPickerOpened", mapOf("on" to oneOf(REACTION_ON)))
        // The web sends where the upvote came from; this SDK sends no properties of its own.
        for (name in listOf("pinUpvoted", "pinUnupvoted")) put(name, mapOf("from" to oneOf(listOf("box", "picker", "similar"), required = false)))
        put("threadOpened", mapOf("from" to oneOf(listOf("pin_mode", "browse"))))
        put("pinsBrowseShown", mapOf("count" to count))
        put("emojiSearched", mapOf("count" to count))
        // The web's (the API takes them from every SDK); this SDK doesn't send them.
        put("commentsToggled", mapOf("state" to oneOf(listOf("on", "off")), "via" to oneOf(listOf("button", "label", "shortcut", "done", "esc"))))
        put("pinPreviewShown", mapOf("comments" to count, "loaded" to Prop(Kind.BOOL, required = true)))
        // The web's and iOS's Updates switch, turned on or off (never the email or a name); this SDK doesn't send it yet.
        put("updatesToggled", mapOf("on" to Prop(Kind.BOOL, required = true), "via" to oneOf(listOf("app", "pintiv"))))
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
    }

    private fun wholeNumber(value: Any): Long? = when (value) {
        is Int -> value.toLong()
        is Long -> value
        is Short -> value.toLong()
        is Byte -> value.toLong()
        else -> null
    }
}
