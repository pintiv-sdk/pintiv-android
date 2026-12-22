package dev.pintiv.feedback.net

import org.json.JSONObject

/**
 * What the app's Send feedback buttons do, from the config's `buttons` (the spec's `SdkButtons`), set in the
 * dashboard's Settings › General › Send feedback buttons: a default for every button and each named button's
 * (placement's) own settings. Read tolerantly by [ButtonsParser]; null in [SdkConfig.buttons] when the server sent
 * none or nothing usable (an older server): `entry` decides then, as before.
 */
@PintivInternalApi
public class SdkButtons internal constructor(
    /** The default for every button: always both fields. */
    public val default: ButtonSettings,
    /** Named buttons that set at least one field apart from [default], by name (at most [ButtonsParser.MAX_PLACEMENTS]). */
    public val placements: Map<String, ButtonOverride>,
    /** The ideas board's URL (the dashboard's Ideas board URL) that Ask first offers as "Explore ideas", or null. */
    public val boardUrl: String?,
) {
    // Never the names or the link: logs carry kinds and counts only.
    override fun toString(): String = "SdkButtons($default, ${placements.size} placements, board=${boardUrl != null})"
}

/** Where a Send feedback button is (`ButtonWhere`). */
@PintivInternalApi
public enum class ButtonWhere(public val wire: String) {
    /** On the screens people comment on: the pin drops on the screen they're on, right away. */
    HERE("here"),

    /** In a menu, tab bar or settings: pintiv's pin follows them to the screen they want, and they tap it there. */
    OUT("out"),
    ;

    public companion object {
        /** [wire]'s value, or null when it isn't one this SDK knows. */
        @JvmStatic
        public fun fromWire(wire: Any?): ButtonWhere? = entries.firstOrNull { it.wire == wire }
    }
}

/** A button's settings, every field set: the default, or what a button resolved to. */
@PintivInternalApi
public class ButtonSettings internal constructor(
    public val where: ButtonWhere,
    /** Show the short menu ("Point out something", "Explore ideas") first. */
    public val askFirst: Boolean,
) {
    override fun equals(other: Any?): Boolean = other is ButtonSettings && other.where == where && other.askFirst == askFirst
    override fun hashCode(): Int = where.hashCode() * 31 + askFirst.hashCode()
    override fun toString(): String = "ButtonSettings(${where.wire}, askFirst=$askFirst)"

    public companion object {
        /**
         * The floating button and shake: always the screen the person is on, never asking first, whatever the
         * dashboard's default and placements say (the spec's `SdkButtons`).
         */
        @JvmField
        public val SCREEN_THEY_ARE_ON: ButtonSettings = ButtonSettings(ButtonWhere.HERE, askFirst = false)
    }
}

/** A placement's own settings: a null field follows the default. */
@PintivInternalApi
public class ButtonOverride internal constructor(
    public val where: ButtonWhere?,
    public val askFirst: Boolean?,
) {
    override fun toString(): String = "ButtonOverride(${where?.wire}, askFirst=$askFirst)"
}

/** Which of pintiv's ways in opened feedback: the app's own call, or one pintiv draws or listens for. */
@PintivInternalApi
public enum class ButtonSource {
    /** `Pintiv.feedback(from, placement)` (and `open()`): the app's own Send feedback button. */
    APP,

    /** pintiv's floating button. */
    FLOATING_BUTTON,

    /** Shaking the phone. */
    SHAKE,
}

/** Reads `buttons` and resolves a button with it. Pure (org.json only), for the JVM tests. Never throws. */
@PintivInternalApi
public object ButtonsParser {
    /** The spec's `ButtonPlacementName`: letters, digits, `_`, `-` and `.`, 1 to 40 characters, compared exactly. */
    private val PLACEMENT_NAME = Regex("^[A-Za-z0-9_.-]{1,40}$")

    /** The most placements read (the spec's `maxProperties`); later ones are dropped. */
    public const val MAX_PLACEMENTS: Int = 50

    /** Whether [name] is a placement name the server takes (else it's never sent, and the button follows the default). */
    @JvmStatic
    public fun isValidPlacement(name: String?): Boolean = name != null && PLACEMENT_NAME.matches(name)

    /** Reads `buttons` from the config's object: null when it's absent or not valid (then `entry` decides). */
    @JvmStatic
    public fun fromConfig(config: JSONObject?): SdkButtons? = try {
        if (config == null || !config.has("buttons") || config.isNull("buttons")) null else parse(config.opt("buttons"))
    } catch (_: Throwable) {
        null
    }

    /** Reads a `buttons` value given as JSON text (the debug fake network's). Malformed gives null. */
    @JvmStatic
    public fun fromJson(json: String?): SdkButtons? = try {
        if (json.isNullOrBlank()) null else parse(JSONObject(json))
    } catch (_: Throwable) {
        null
    }

    /**
     * Reads a `buttons` value. Not valid (null, so `entry` decides): not an object, or a `default` without a known
     * `where` and a boolean `askFirst`. Within it, tolerant: a placement with a bad name or that isn't an object is
     * skipped, a placement field this SDK doesn't know follows the default, and a bad `boardUrl` is null.
     */
    @JvmStatic
    public fun parse(value: Any?): SdkButtons? = try {
        val o = value as? JSONObject
        val d = o?.opt("default") as? JSONObject
        val where = ButtonWhere.fromWire(d?.opt("where"))
        val askFirst = d?.opt("askFirst") as? Boolean
        if (o == null || where == null || askFirst == null) {
            null
        } else {
            val placements = LinkedHashMap<String, ButtonOverride>()
            val raw = o.opt("placements") as? JSONObject
            if (raw != null) {
                val names = raw.keys()
                // Bounded: the config answer is capped at 64 KB, and the loop stops at the cap.
                while (names.hasNext() && placements.size < MAX_PLACEMENTS) {
                    val name = names.next()
                    val p = raw.opt(name) as? JSONObject ?: continue
                    if (!isValidPlacement(name)) continue
                    val own = ButtonOverride(ButtonWhere.fromWire(p.opt("where")), p.opt("askFirst") as? Boolean)
                    if (own.where != null || own.askFirst != null) placements[name] = own
                }
            }
            val board = (o.opt("boardUrl") as? String)?.takeIf { EntryParser.isValidLink(it) }
            SdkButtons(ButtonSettings(where, askFirst), placements, board)
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * Ask first's chooser for a button that resolved to [where]: "Point out something" (pick a screen for
     * [ButtonWhere.OUT], this screen for [ButtonWhere.HERE]), then "Explore ideas" when [boardUrl] is a valid link: what
     * the server maps the default to in `entry` for older SDKs. The SDK's own texts.
     */
    @JvmStatic
    public fun askFirstEntry(where: ButtonWhere, boardUrl: String?): SdkEntry {
        val behavior = if (where == ButtonWhere.OUT) EntryOption.Capture.Behavior.PICK_SCREEN else EntryOption.Capture.Behavior.THIS_SCREEN
        val options = ArrayList<EntryOption>(2)
        options.add(EntryOption.Capture(behavior))
        if (boardUrl != null && EntryParser.isValidLink(boardUrl)) options.add(EntryOption.Link(boardUrl, EntryOption.Link.Icon.IDEAS))
        return SdkEntry(SdkEntry.Mode.CHOOSE, options)
    }

    /**
     * What a button does (the spec's `SdkButtons`, field by field): the floating button and shake always point at the
     * screen the person is on, never asking first ([ButtonSettings.SCREEN_THEY_ARE_ON]); the app's own button takes its
     * placement's fields, and the default's for the rest. A [placement] the server would refuse follows the default.
     */
    @JvmStatic
    public fun resolve(buttons: SdkButtons, placement: String?, source: ButtonSource = ButtonSource.APP): ButtonSettings {
        if (source != ButtonSource.APP) return ButtonSettings.SCREEN_THEY_ARE_ON
        val own = if (isValidPlacement(placement)) buttons.placements[placement] else null
        return ButtonSettings(own?.where ?: buttons.default.where, own?.askFirst ?: buttons.default.askFirst)
    }
}

/**
 * What an open tells the config request it makes (`X-Pintiv-Placement` and `X-Pintiv-Screen`): the named button's
 * [placement], and the [screen] it was on. Only a valid placement is sent; the screen only with it.
 */
internal class ConfigHints(val placement: String?, val screen: String?) {
    // Never the name or the screen.
    override fun toString(): String = "ConfigHints(placement=${placement != null}, screen=${screen != null})"
}
