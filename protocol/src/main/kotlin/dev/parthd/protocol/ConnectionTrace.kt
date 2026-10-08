package dev.parthd.protocol

/**
 * One observation from a [DaemonConnection]. A trace callback may be invoked while the
 * connection's lock is held, so it must never block or call back into the connection.
 */
sealed interface ConnectionTrace {
    /**
     * A raw protocol frame, exactly as sent or received. It can carry session content, so
     * anything that stores it is responsible for redaction.
     */
    data class Frame(val direction: FrameDirection, val text: String) : ConnectionTrace

    /** A human-readable diagnostic the connection rendered itself; it contains no tokens. */
    data class Line(val text: String) : ConnectionTrace
}
