package com.termux.terminal;

/**
 * The other end of a {@link TerminalSession}: a terminal that runs somewhere else, such as a PTY
 * on a Droid machine. Nothing runs on the phone.
 */
public interface RemoteIO {

    /** Where the remote side's output goes. Any thread may call it. */
    interface Sink {
        void onOutput(byte[] data, int offset, int count);

        /** The remote terminal ended. [exitStatus] is its exit code, or -1 when unknown. */
        void onClosed(int exitStatus);
    }

    /** Called on the main thread once the first window size is known. Must not block. */
    void start(int columns, int rows, Sink sink);

    /** Keystrokes, already UTF-8 encoded, in order. Called from one writer thread, which it may block. */
    void write(byte[] data, int offset, int count);

    /** Called on the main thread. Must not block. */
    void resize(int columns, int rows);

    /** The user closed the terminal. Called on the main thread. Must not block. */
    void close();
}
