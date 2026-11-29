package dev.parthd.android.chat

/** A way out of the open session. One that would drop an unsaved file edit waits for the leave prompt. */
sealed interface SessionExit {
    data object Back : SessionExit

    /** The session menu's Fork into a copy titled [title], asked before the daemon forks. */
    data class Fork(val title: String) : SessionExit

    /** The session menu's Archive, asked before the daemon archives. */
    data object Archive : SessionExit

    /** The daemon archived the session. Asked again, since an edit may have started while it waited. */
    data object Archived : SessionExit

    /** A fork `/fork` or the session menu's Fork made, asked once it exists. */
    data class Forked(val sessionId: String, val title: String = "") : SessionExit

    data class Handoff(val handoff: SpecHandoff) : SessionExit

    /** Another session opens in this one's place: a notification's, or a [mission] started from here. */
    data class Open(val machineId: String, val sessionId: String, val mission: Boolean = false) : SessionExit

    /** A tap in Home beside the session, in two panes, opens another screen in its place. */
    data object Home : SessionExit

    /** Home's Log out, beside the session in two panes. */
    data object LogOut : SessionExit

    /** The rewind sheet's Rewind, asked before the daemon rewinds. */
    data class Rewind(val message: TranscriptItem.UserMessage) : SessionExit

    /** A session a rewind made, asked again once it exists. */
    data class RewoundTo(val rewound: Rewound) : SessionExit
}
