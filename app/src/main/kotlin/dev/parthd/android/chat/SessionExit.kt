package dev.parthd.android.chat

sealed interface SessionExit {
    data object Leave : SessionExit

    /** The session menu's Fork into a copy titled [title], asked before the daemon forks. */
    data class Fork(val title: String) : SessionExit

    /** The session menu's Archive, asked before the daemon archives. */
    data object Archive : SessionExit

    /** The rewind sheet's Rewind, asked before the daemon rewinds. */
    data class Rewind(val message: TranscriptItem.UserMessage) : SessionExit

    /** A session a rewind made, asked before archiving the old session and switching. */
    data class RewoundTo(val rewound: Rewound) : SessionExit
}
