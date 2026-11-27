package com.termux.terminal;

import static android.view.KeyEvent.KEYCODE_F3;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

/**
 * Real modified F3 is "ESC [ 1 ; <mod> R", the same shape as a cursor-position report. The app must send it as
 * typed: only the PC side may drop replies, and only replies it owns (fix round 1).
 */
public class KeyHandlerTest {
    @Test
    public void modifiedF3KeepsItsXtermEncoding() {
        assertEquals("\033OR", KeyHandler.getCode(KEYCODE_F3, 0, false, false));
        assertEquals("\033[1;2R", KeyHandler.getCode(KEYCODE_F3, KeyHandler.KEYMOD_SHIFT, false, false));
        assertEquals("\033[1;5R", KeyHandler.getCode(KEYCODE_F3, KeyHandler.KEYMOD_CTRL, false, false));
        assertEquals("\033[1;3R", KeyHandler.getCode(KEYCODE_F3, KeyHandler.KEYMOD_ALT, false, false));
    }

    @Test
    public void typedKeysReachTheRemoteUnfiltered() {
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        TerminalSession session = new TerminalSession(100, new RemoteSessionTest.Client(), new TerminalSession.Remote() {
            @Override public void write(byte[] data, int offset, int count) { written.write(data, offset, count); }
            @Override public void resize(int columns, int rows) { }
        });
        byte[] shiftF3 = KeyHandler.getCode(KEYCODE_F3, KeyHandler.KEYMOD_SHIFT, false, false).getBytes(StandardCharsets.UTF_8);
        session.write(shiftF3, 0, shiftF3.length);
        byte[] cpr = "\033[12;40R".getBytes(StandardCharsets.UTF_8);
        session.write(cpr, 0, cpr.length);
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        expected.write(shiftF3, 0, shiftF3.length);
        expected.write(cpr, 0, cpr.length);
        assertArrayEquals(expected.toByteArray(), written.toByteArray());
    }
}
