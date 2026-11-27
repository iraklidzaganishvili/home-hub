package com.termux.terminal;

import java.io.ByteArrayOutputStream;
import java.util.UUID;

/**
 * Home Hub patch (see NOTICE.md): a terminal session whose process lives on a remote machine.
 * <p>
 * Upstream Termux forks a local shell through JNI. Here there is no local process: bytes typed in the
 * {@link com.termux.view.TerminalView} go to {@link Remote#write}, size changes go to {@link Remote#resize},
 * and bytes from the remote pty are fed in with {@link #feed(byte[], int, int)}. The public surface used
 * by TerminalView (getEmulator, updateSize, write, writeCodePoint, title, clipboard callbacks) is unchanged.
 * <p>
 * All methods must be called on the main thread.
 */
public final class TerminalSession extends TerminalOutput {

    /** Where the session sends typed bytes and grid sizes. */
    public interface Remote {
        void write(byte[] data, int offset, int count);

        void resize(int columns, int rows);
    }

    /** Output received before the view knew its size is kept (bounded) and replayed once the emulator exists. */
    private static final int MAX_EARLY_OUTPUT = 256 * 1024;

    public final String mHandle = UUID.randomUUID().toString();

    TerminalEmulator mEmulator;

    /** Buffer to write translate code points into utf8 before writing to the remote */
    private final byte[] mUtf8InputBuffer = new byte[5];

    /** Callback which gets notified when a session finishes or changes title. */
    TerminalSessionClient mClient;

    /** Set by the application for user identification of session, not by terminal. */
    public String mSessionName;

    private final Integer mTranscriptRows;
    private final Remote mRemote;
    private final ByteArrayOutputStream mEarlyOutput = new ByteArrayOutputStream();
    private boolean mFinished;
    private int mExitStatus;

    public TerminalSession(Integer transcriptRows, TerminalSessionClient client, Remote remote) {
        this.mTranscriptRows = transcriptRows;
        this.mClient = client;
        this.mRemote = remote;
    }

    public void updateTerminalSessionClient(TerminalSessionClient client) {
        mClient = client;
        if (mEmulator != null)
            mEmulator.updateTerminalSessionClient(client);
    }

    /** Inform the remote pty of the new size and reflow or initialize the emulator. */
    public void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (mEmulator == null) {
            mEmulator = new TerminalEmulator(this, columns, rows, cellWidthPixels, cellHeightPixels, mTranscriptRows, mClient);
            if (mEarlyOutput.size() > 0) {
                byte[] early = mEarlyOutput.toByteArray();
                mEarlyOutput.reset();
                mEmulator.append(early, early.length);
                notifyScreenUpdate();
            }
        } else {
            mEmulator.resize(columns, rows, cellWidthPixels, cellHeightPixels);
        }
        mRemote.resize(columns, rows);
    }

    /** Bytes from the remote pty. */
    public void feed(byte[] data, int offset, int count) {
        if (count <= 0) return;
        if (mEmulator == null) {
            if (mEarlyOutput.size() + count <= MAX_EARLY_OUTPUT) mEarlyOutput.write(data, offset, count);
            return;
        }
        if (offset == 0) {
            mEmulator.append(data, count);
        } else {
            byte[] slice = new byte[count];
            System.arraycopy(data, offset, slice, 0, count);
            mEmulator.append(slice, count);
        }
        notifyScreenUpdate();
    }

    /** The terminal title as set through escape sequences or null if none set. */
    public String getTitle() {
        return (mEmulator == null) ? null : mEmulator.getTitle();
    }

    /** Write data to the remote process. Dropped once finished. */
    @Override
    public void write(byte[] data, int offset, int count) {
        if (!mFinished && count > 0) mRemote.write(data, offset, count);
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
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11000000 | (codePoint >> 6));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else if (codePoint <= /* 16 bits */0b1111111111111111) {
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11100000 | (codePoint >> 12));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else {
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11110000 | (codePoint >> 18));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 12) & 0b111111));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        }
        write(mUtf8InputBuffer, 0, bufferPosition);
    }

    public TerminalEmulator getEmulator() {
        return mEmulator;
    }

    /** Notify the {@link #mClient} that the screen has changed. */
    protected void notifyScreenUpdate() {
        mClient.onTextChanged(this);
    }

    /** Reset state for terminal emulator state. */
    public void reset() {
        if (mEmulator == null) return;
        mEmulator.reset();
        notifyScreenUpdate();
    }

    /** The remote process ended: stop sending input and tell the client. */
    public void markFinished(int exitStatus) {
        if (mFinished) return;
        mFinished = true;
        mExitStatus = exitStatus;
        mClient.onSessionFinished(this);
    }

    /** Accept input again (after a reattach). */
    public void markRunning() {
        mFinished = false;
    }

    public boolean isRunning() {
        return !mFinished;
    }

    /** Only valid if not {@link #isRunning()}. */
    public int getExitStatus() {
        return mExitStatus;
    }

    @Override
    public void titleChanged(String oldTitle, String newTitle) {
        mClient.onTitleChanged(this);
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
}
