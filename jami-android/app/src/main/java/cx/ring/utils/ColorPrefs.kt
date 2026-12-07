package cx.ring.utils

import android.content.Context
import androidx.core.content.ContextCompat
import cx.ring.R

/**
 * Per-element colour overrides (sibling to [FontPrefs]). Each role defaults to the current palette
 * value via [defaultColor], so an unset role reproduces today's appearance exactly (0 is a valid
 * colour, so "unset" is tracked by key presence, never a sentinel).
 */
object ColorPrefs {
    const val LIST_NAME = "list_name"
    const val LIST_PREVIEW = "list_preview"
    const val LIST_DATE = "list_date"
    const val CONV_TITLE = "conv_title"
    const val MSG_SENT = "msg_sent"
    const val MSG_RECEIVED = "msg_received"
    const val MSG_TIME = "msg_time"
    const val LINK_TITLE = "link_title"
    const val LINK_DESC = "link_desc"
    const val LINK_DOMAIN = "link_domain"
    const val FILE_NAME = "file_name"
    const val FILE_ARROW = "file_arrow"
    const val SEARCH_HINT = "search_hint"
    const val SETTINGS = "settings"
    const val SETTINGS_ICON = "settings_icon"
    const val SETTINGS_NOTE = "settings_note"   // explanatory text + item rule under a settings row (dim gold)
    const val PRESENCE_CONNECTED = "presence_connected"
    const val PRESENCE_AVAILABLE = "presence_available"
    const val QUOTE_TEXT = "quote_text"       // the quoted message above a reply: name and text
    const val QUOTE_FILL = "quote_fill"
    const val QUOTE_BORDER = "quote_border"   // frame and the bar at its left
    const val MSG_SENT_FILL = "msg_sent_fill"
    const val MSG_SENT_BORDER = "msg_sent_border"
    const val MSG_RECEIVED_FILL = "msg_received_fill"
    const val MSG_RECEIVED_BORDER = "msg_received_border"
    const val LINK_CARD_FILL = "link_card_fill"
    const val LINK_CARD_BORDER = "link_card_border"
    const val FILE_CARD_FILL = "file_card_fill"
    const val FILE_CARD_BORDER = "file_card_border"
    const val BADGE_FILL = "badge_fill"
    const val BADGE_BORDER = "badge_border"
    const val STATUS_SENDING = "status_sending"
    const val STATUS_SUCCESS = "status_success"
    const val STATUS_ONLINE = "status_online"       // connection dot: connected
    const val STATUS_CONNECTING = "status_connecting" // connection dot: connecting / recovering
    const val STATUS_OFFLINE = "status_offline"     // connection dot: disconnected / problem
    const val DHT_FULL = "dht_full"                 // search-bar DHT-mode icon: full DHT (robust) — yellow
    const val DHT_PROXY = "dht_proxy"               // search-bar DHT-mode icon: proxy — blue
    const val UNREAD_BORDER = "unread_border"
    const val FLASH_TEXT = "flash_text"
    const val FLASH_FILL = "flash_fill"
    const val FLASH_BORDER = "flash_border"
    const val MONITOR_HEALTHY = "monitor_healthy"
    const val MONITOR_CONNECTING = "monitor_connecting"
    const val MONITOR_PROBLEM = "monitor_problem"
    const val MONITOR_CONNECTED = "monitor_connected"
    const val MONITOR_IDLE = "monitor_idle"
    const val MONITOR_OFFLINE = "monitor_offline"
    const val INFO_HEADING = "info_heading"
    const val INFO_BODY = "info_body"
    const val INFO_PILL_TEXT = "info_pill_text"
    const val INFO_PILL_BORDER = "info_pill_border"
    const val INFO_PILL_FILL = "info_pill_fill"
    const val CALL_TEXT = "call_text"
    const val CALL_FILL = "call_fill"
    const val CALL_BORDER = "call_border"
    const val MENU_TEXT = "menu_text"
    const val MENU_FILL = "menu_fill"
    const val MENU_BORDER = "menu_border"
    // Launcher shortcuts: the chat/phone trace drawn over the contact avatar — SHORTCUT_ICON is
    // the glyph itself plus the Jami badge's hairline ring, SHORTCUT_FILL the thin rim behind the
    // glyph that keeps it readable on a light photo. Baked into the icon bitmap at creation time.
    const val SHORTCUT_ICON = "shortcut_icon"
    // Invitations (2026-10-31): the "Invitations received" card + its expanded list, and the
    // Block / Decline / Accept bar of an incoming request. Black fill, yellow text + border.
    const val INVITE_TEXT = "invite_text"
    const val INVITE_FILL = "invite_fill"
    const val INVITE_BORDER = "invite_border"
    const val REQUEST_TEXT = "request_text"
    const val REQUEST_FILL = "request_fill"
    const val REQUEST_BORDER = "request_border"
    const val SHORTCUT_FILL = "shortcut_fill"

    private const val PREFS = "shiroikuma_colors"
    private const val YELLOW = 0xFFFFFF00.toInt()
    private const val BLACK = 0xFF000000.toInt()
    // A vivid green kept deliberately distinct from the theme yellow: its blue channel separates it
    // from #FFFF00 for red-green colour-blindness (yellow vs green differ only in the red channel).
    private const val GREEN = 0xFF00E676.toInt()
    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun key(role: String) = "color_$role"

    /** The original hardcoded palette colour for [role]; painter and settings UI both read this. */
    fun defaultColor(c: Context, role: String): Int = when (role) {
        LIST_DATE, MSG_TIME, LINK_DOMAIN -> ContextCompat.getColor(c, R.color.textColorSecondary)
        PRESENCE_AVAILABLE -> 0xFF0000FF.toInt()   // blue (#0000FF) — announced on the DHT, no live pipe yet
        QUOTE_FILL, MSG_SENT_FILL, MSG_RECEIVED_FILL, LINK_CARD_FILL, FILE_CARD_FILL, BADGE_FILL, FLASH_FILL, INFO_PILL_FILL, CALL_FILL, MENU_FILL, SHORTCUT_FILL, INVITE_FILL, REQUEST_FILL -> BLACK
        CALL_TEXT, CALL_BORDER -> GREEN   // call-event pill: black fill, green text + border (settable)
        SETTINGS_NOTE -> 0xFFC8C800.toInt()   // dim gold — explanatory text, a step below the yellow labels
        INFO_HEADING -> 0xFFFFFFFF.toInt()   // help-page section headings — white (readable on black; #0000FF was not)
        STATUS_SENDING -> 0xFF399EFF.toInt()   // light blue (#399EFF) — in flight
        STATUS_SUCCESS -> 0xFF0000FF.toInt()   // blue (#0000FF) — sent / delivered
        // Connection-dot defaults (settable): connected = yellow (falls through), connecting = blue,
        // disconnected / problem = red. Matches the presence convention and the monitor screen.
        STATUS_CONNECTING, DHT_PROXY -> 0xFF0000FF.toInt()      // blue (#0000FF) — connecting / recovering / proxy mode
        STATUS_OFFLINE -> 0xFFFF5252.toInt()                    // red — disconnected / problem
        MONITOR_IDLE, MONITOR_CONNECTING -> 0xFF0000FF.toInt()   // blue (#0000FF) — in-progress / connecting
        MONITOR_OFFLINE, MONITOR_PROBLEM -> 0xFFFF5252.toInt()   // red — offline / not reachable / not syncing
        // MONITOR_HEALTHY and MONITOR_CONNECTED fall through to the YELLOW (#FFFF00) default
        else -> YELLOW
    }

    fun isSet(c: Context, role: String): Boolean = p(c).contains(key(role))
    fun getColor(c: Context, role: String): Int =
        if (isSet(c, role)) p(c).getInt(key(role), defaultColor(c, role)) else defaultColor(c, role)
    fun setColor(c: Context, role: String, color: Int) {
        p(c).edit().putInt(key(role), color).apply()
    }
    fun reset(c: Context, role: String) {
        p(c).edit().remove(key(role)).apply()
    }
}
