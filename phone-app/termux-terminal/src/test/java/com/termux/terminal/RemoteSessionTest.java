package com.termux.terminal;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** The Home Hub remote-session patch: bytes in through feed(), typed bytes and sizes out through Remote. */
public class RemoteSessionTest {
    static final class FakeRemote implements TerminalSession.Remote {
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        final List<int[]> sizes = new ArrayList<>();

        @Override public void write(byte[] data, int offset, int count) { written.write(data, offset, count); }
        @Override public void resize(int columns, int rows) { sizes.add(new int[]{columns, rows}); }
    }

    static final class Client implements TerminalSessionClient {
        int textChanged;
        int finished;
        @Override public void onTextChanged(TerminalSession s) { textChanged++; }
        @Override public void onTitleChanged(TerminalSession s) { }
        @Override public void onSessionFinished(TerminalSession s) { finished++; }
        @Override public void onCopyTextToClipboard(TerminalSession s, String text) { }
        @Override public void onPasteTextFromClipboard(TerminalSession s) { }
        @Override public void onBell(TerminalSession s) { }
        @Override public void onColorsChanged(TerminalSession s) { }
        @Override public void onTerminalCursorStateChange(boolean state) { }
        @Override public Integer getTerminalCursorStyle() { return null; }
        @Override public void logError(String tag, String message) { }
        @Override public void logWarn(String tag, String message) { }
        @Override public void logInfo(String tag, String message) { }
        @Override public void logDebug(String tag, String message) { }
        @Override public void logVerbose(String tag, String message) { }
        @Override public void logStackTraceWithMessage(String tag, String message, Exception e) { }
        @Override public void logStackTrace(String tag, Exception e) { }
    }

    private static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    private static String screen(TerminalSession s) {
        return s.getEmulator().getScreen().getTranscriptText();
    }

    @Test public void earlyOutputIsReplayedOnceSized() {
        FakeRemote remote = new FakeRemote();
        Client client = new Client();
        TerminalSession s = new TerminalSession(100, client, remote);
        byte[] hello = utf8("xxhello\r\nworld");
        s.feed(hello, 2, hello.length - 2);
        s.updateSize(40, 10, 8, 16);
        assertEquals("hello\nworld", screen(s));
        assertEquals(1, remote.sizes.size());
        assertArrayEquals(new int[]{40, 10}, remote.sizes.get(0));
        assertTrue(client.textChanged > 0);
    }

    @Test public void feedRunsEscapesAndResizeReachesRemote() {
        FakeRemote remote = new FakeRemote();
        TerminalSession s = new TerminalSession(100, new Client(), remote);
        s.updateSize(20, 5, 8, 16);
        s.feed(utf8("abc\u001b[2J\u001b[Hდილა"), 0, utf8("abc\u001b[2J\u001b[Hდილა").length);
        assertEquals("დილა", screen(s));
        s.updateSize(30, 6, 8, 16);
        assertEquals(2, remote.sizes.size());
        assertArrayEquals(new int[]{30, 6}, remote.sizes.get(1));
    }

    @Test public void typedInputGoesToRemoteAsUtf8UntilFinished() {
        FakeRemote remote = new FakeRemote();
        Client client = new Client();
        TerminalSession s = new TerminalSession(100, client, remote);
        s.updateSize(20, 5, 8, 16);
        s.writeCodePoint(false, 'a');
        s.writeCodePoint(true, 'b');
        s.writeCodePoint(false, 0x10D0); // Georgian "a"
        assertArrayEquals(new byte[]{'a', 27, 'b', (byte) 0xE1, (byte) 0x83, (byte) 0x90}, remote.written.toByteArray());
        s.markFinished(0);
        s.markFinished(0);
        assertEquals(1, client.finished);
        assertFalse(s.isRunning());
        s.writeCodePoint(false, 'z');
        assertEquals(6, remote.written.size());
        s.markRunning();
        s.writeCodePoint(false, 'z');
        assertEquals(7, remote.written.size());
    }

    @Test public void emulatorRepliesGoBackThroughRemote() {
        FakeRemote remote = new FakeRemote();
        TerminalSession s = new TerminalSession(100, new Client(), remote);
        s.updateSize(20, 5, 8, 16);
        byte[] dsr = utf8("\u001b[6n"); // cursor position report request
        s.feed(dsr, 0, dsr.length);
        assertEquals("\u001b[1;1R", new String(remote.written.toByteArray(), StandardCharsets.UTF_8));
    }
}
