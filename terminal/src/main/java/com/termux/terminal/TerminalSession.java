package com.termux.terminal;

import android.annotation.SuppressLint;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;

import androidx.annotation.NonNull;

import java.nio.charset.StandardCharsets;

/**
 * A terminal session: a {@link TerminalEmulator} coupled to a {@link RemoteIO}.
 * <p>
 * Changed from Termux, where the other end is a local process behind a PTY. Here it is always a
 * remote terminal, so the JNI library and the process threads are gone. Emulation starts when
 * {@link #updateSize(int, int, int, int)} first gives the window size, which is also when
 * {@link RemoteIO#start(int, int, RemoteIO.Sink)} is called. All emulation and client callbacks
 * run on the main thread.
 * <p>
 * The session may outlive the view that shows it.
 */
public final class TerminalSession extends TerminalOutput {

    private static final int MSG_NEW_INPUT = 1;
    private static final int MSG_CLOSED = 4;
    private static final int OUTPUT_PIECE = 4096;

    TerminalEmulator mEmulator;

    /** Remote output, written from any thread and read on the main thread by the emulator. */
    final ByteQueue mProcessToTerminalIOQueue = new ByteQueue(64 * 1024);
    /** Keystrokes, written on the main thread and read by the writer thread, which hands them to the remote. */
    final ByteQueue mTerminalToProcessIOQueue = new ByteQueue(4096);
    /** Buffer to write translate code points into utf8 before writing to mTerminalToProcessIOQueue */
    private final byte[] mUtf8InputBuffer = new byte[5];

    /** Callback which gets notified when a session finishes or changes title. */
    final TerminalSessionClient mClient;

    private final RemoteIO mRemote;
    private final Integer mTranscriptRows;

    private boolean mStarted;
    private boolean mClosed;
    private int mExitStatus;
    private int mTopRow;

    final Handler mMainThreadHandler = new MainThreadHandler();

    public TerminalSession(@NonNull RemoteIO remote, Integer transcriptRows, @NonNull TerminalSessionClient client) {
        this.mRemote = remote;
        this.mTranscriptRows = transcriptRows;
        this.mClient = client;
    }

    public int getTopRow() {
        return mTopRow;
    }

    public void setTopRow(int topRow) {
        mTopRow = Math.min(0, topRow);
    }

    /** Resizes the remote terminal and reflows the emulator, or starts emulation on the first call. */
    public void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (mEmulator == null) {
            initializeEmulator(columns, rows, cellWidthPixels, cellHeightPixels);
        } else {
            if (isRunning()) mRemote.resize(columns, rows);
            int rowShift = mEmulator.getScrollCounter();
            if (rowShift > 0) {
                if (mTopRow < 0 || mEmulator.isAutoScrollDisabled()) {
                    int rowsInHistory = mEmulator.getScreen().getActiveTranscriptRows();
                    mTopRow = (-mTopRow + rowShift > rowsInHistory) ? -rowsInHistory : mTopRow - rowShift;
                }
                mEmulator.clearScrollCounter();
            }
            int[] topRow = {mTopRow};
            mEmulator.resize(columns, rows, cellWidthPixels, cellHeightPixels, topRow);
            mTopRow = Math.min(0, topRow[0]);
        }
    }

    /** The terminal title as set through escape sequences or null if none set. */
    public String getTitle() {
        return (mEmulator == null) ? null : mEmulator.getTitle();
    }

    /** Creates the emulator at the window size and connects the remote. */
    public void initializeEmulator(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        mEmulator = new TerminalEmulator(this, columns, rows, cellWidthPixels, cellHeightPixels, mTranscriptRows, mClient);
        if (mStarted) return;
        mStarted = true;
        RemoteIO.Sink sink = new RemoteIO.Sink() {
            @Override
            public void onOutput(byte[] data, int offset, int count) {
                // The queue blocks once full and drains only on a posted message, so a write larger than the
                // queue (a restored scrollback) must post as it goes or it waits forever.
                for (int end = offset + count; offset < end; offset += OUTPUT_PIECE) {
                    if (!mProcessToTerminalIOQueue.write(data, offset, Math.min(OUTPUT_PIECE, end - offset))) return;
                    mMainThreadHandler.sendEmptyMessage(MSG_NEW_INPUT);
                }
            }

            @Override
            public void onClosed(int exitStatus) {
                mMainThreadHandler.sendMessage(mMainThreadHandler.obtainMessage(MSG_CLOSED, exitStatus));
            }
        };
        mRemote.start(columns, rows, sink);
        new Thread("TermSessionRemoteWriter") {
            @Override
            public void run() {
                final byte[] buffer = new byte[4096];
                while (true) {
                    int n = mTerminalToProcessIOQueue.read(buffer, true);
                    if (n == -1) return;
                    mRemote.write(buffer, 0, n);
                }
            }
        }.start();
    }

    /** Write keystrokes to the remote terminal. */
    @Override
    public void write(byte[] data, int offset, int count) {
        if (isRunning()) mTerminalToProcessIOQueue.write(data, offset, count);
    }

    /** Write the Unicode code point to the terminal encoded in UTF-8. */
    public void writeCodePoint(boolean prependEscape, int codePoint) {
        if (codePoint > 1114111 || (codePoint >= 0xD800 && codePoint <= 0xDFFF)) {
            // 1114111 (= 2**16 + 1024**2 - 1) is the highest code point, [0xD800,0xDFFF] is the surrogate range.
            throw new IllegalArgumentException("Invalid code point: " + codePoint);
        }

        int bufferPosition = 0;
        if (prependEscape) mUtf8InputBuffer[bufferPosition++] = 27;

        if (codePoint <= /* 7 bits */0b1111111) {
            mUtf8InputBuffer[bufferPosition++] = (byte) codePoint;
        } else if (codePoint <= /* 11 bits */0b11111111111) {
            /* 110xxxxx leading byte with leading 5 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11000000 | (codePoint >> 6));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else if (codePoint <= /* 16 bits */0b1111111111111111) {
            /* 1110xxxx leading byte with leading 4 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11100000 | (codePoint >> 12));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else { /* We have checked codePoint <= 1114111 above, so we have max 21 bits = 0b111111111111111111111 */
            /* 11110xxx leading byte with leading 3 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11110000 | (codePoint >> 18));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 12) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        }
        write(mUtf8InputBuffer, 0, bufferPosition);
    }

    public TerminalEmulator getEmulator() {
        return mEmulator;
    }

    /** Notify the {@link #mClient} that the screen has changed. */
    private void notifyScreenUpdate() {
        mClient.onTextChanged(this);
    }

    /** Reset state for terminal emulator state. */
    public void reset() {
        mEmulator.reset();
        notifyScreenUpdate();
    }

    /** Asks the remote to close the terminal. The session ends when the remote reports it closed. */
    public void finishIfRunning() {
        if (isRunning() && mStarted) mRemote.close();
    }

    /** Stops the writer thread and drops queued output. */
    private void cleanupResources(int exitStatus) {
        synchronized (this) {
            mClosed = true;
            mExitStatus = exitStatus;
        }
        mTerminalToProcessIOQueue.close();
        mProcessToTerminalIOQueue.close();
    }

    @Override
    public void titleChanged(String oldTitle, String newTitle) {
        mClient.onTitleChanged(this);
    }

    public synchronized boolean isRunning() {
        return !mClosed;
    }

    /** Only valid if not {@link #isRunning()}. */
    public synchronized int getExitStatus() {
        return mExitStatus;
    }

    @Override
    public void onCopyTextToClipboard(String text) {
        mClient.onCopyTextToClipboard(this, text);
    }

    @Override
    public void onPasteTextFromClipboard() {
        mClient.onPasteTextFromClipboard(this);
    }

    @Override
    public void onBell() {
        mClient.onBell(this);
    }

    @Override
    public void onColorsChanged() {
        mClient.onColorsChanged(this);
    }

    @SuppressLint("HandlerLeak")
    class MainThreadHandler extends Handler {

        final byte[] mReceiveBuffer = new byte[64 * 1024];

        public MainThreadHandler() {
            super(Looper.getMainLooper());
        }

        @Override
        public void handleMessage(@NonNull Message msg) {
            if (!isRunning()) return;
            int bytesRead = mProcessToTerminalIOQueue.read(mReceiveBuffer, false);
            if (bytesRead > 0) {
                mEmulator.append(mReceiveBuffer, bytesRead);
                notifyScreenUpdate();
            }

            if (msg.what == MSG_CLOSED) {
                int exitCode = (Integer) msg.obj;
                // Output that arrived with the close is still queued; draining it keeps the last lines.
                while ((bytesRead = mProcessToTerminalIOQueue.read(mReceiveBuffer, false)) > 0) {
                    mEmulator.append(mReceiveBuffer, bytesRead);
                }
                cleanupResources(exitCode);

                String exitDescription = "\r\n[Process completed";
                if (exitCode > 0) exitDescription += " (code " + exitCode + ")";
                exitDescription += "]";
                byte[] bytesToWrite = exitDescription.getBytes(StandardCharsets.UTF_8);
                mEmulator.append(bytesToWrite, bytesToWrite.length);
                notifyScreenUpdate();

                mClient.onSessionFinished(TerminalSession.this);
            }
        }

    }

}
