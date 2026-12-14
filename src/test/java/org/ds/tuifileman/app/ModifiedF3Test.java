package org.ds.tuifileman.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.googlecode.lanterna.input.InputDecoder;
import com.googlecode.lanterna.input.KeyDecodingProfile;
import com.googlecode.lanterna.input.KeyStroke;
import com.googlecode.lanterna.input.KeyType;
import com.googlecode.lanterna.input.ScreenInfoCharacterPattern;
import java.io.IOException;
import java.io.StringReader;
import org.junit.jupiter.api.Test;

class ModifiedF3Test {
    private static final KeyDecodingProfile DEFAULT = new com.googlecode.lanterna.input.DefaultKeyDecodingProfile();

    private static KeyStroke decode(String input, boolean wrapped) throws IOException {
        InputDecoder decoder = new InputDecoder(new StringReader(input));
        decoder.addProfile(DEFAULT);
        if (wrapped) {
            ModifiedF3.install(decoder);
        }
        return decoder.getNextCharacter(false);
    }

    @Test
    void lanternaTakesAnUnwrappedCtrlF3ForACursorReportAndStreamBasedTerminalDropsTheFirstOne() throws IOException {
        KeyStroke key = decode("\u001b[1;5R", false);
        assertEquals(KeyType.F3, key.getKeyType());
        assertTrue(key.isCtrlDown());
        assertNotNull(ScreenInfoCharacterPattern.tryToAdopt(key));
    }

    @Test
    void aWrappedModifiedF3KeepsItsModifiersAndIsNotAdoptedAsACursorReport() throws IOException {
        for (String sequence : new String[] {"\u001b[1;5R", "\u001b[1;3R", "\u001b[1;2R", "\u001b[1;6R"}) {
            KeyStroke key = decode(sequence, true);
            assertEquals(KeyType.F3, key.getKeyType(), sequence);
            assertNull(ScreenInfoCharacterPattern.tryToAdopt(key), sequence);
        }
        KeyStroke ctrl = decode("\u001b[1;5R", true);
        assertTrue(ctrl.isCtrlDown());
        assertFalse(ctrl.isAltDown());
        assertFalse(ctrl.isShiftDown());
        KeyStroke altShift = decode("\u001b[1;4R", true);
        assertFalse(altShift.isCtrlDown());
        assertTrue(altShift.isAltDown());
        assertTrue(altShift.isShiftDown());
        assertEquals(new Key(KeyType.F3, null, true, false), Key.from(ctrl));
    }

    @Test
    void otherKeysAreUntouched() throws IOException {
        assertEquals(KeyType.F2, decode("\u001bOQ", true).getKeyType());
        assertEquals(KeyType.ArrowUp, decode("\u001b[A", true).getKeyType());
        KeyStroke plain = decode("\u001bOR", true);
        assertEquals(KeyType.F3, plain.getKeyType());
        assertFalse(plain.isCtrlDown());
        assertEquals('x', decode("x", true).getCharacter());
    }
}
