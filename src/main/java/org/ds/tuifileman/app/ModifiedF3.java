package org.ds.tuifileman.app;

import com.googlecode.lanterna.input.CharacterPattern;
import com.googlecode.lanterna.input.InputDecoder;
import com.googlecode.lanterna.input.KeyStroke;
import com.googlecode.lanterna.input.KeyType;
import java.util.ArrayList;
import java.util.List;

/**
 * Keeps Lanterna from swallowing the first Ctrl/Alt/Shift+F3. {@code ESC [ 1 ; mod R} is F3 with a modifier but also
 * looks like a cursor position report (row 1, column mod); {@code StreamBasedTerminal.readInput} takes every F3 that
 * is not a {@code KeyStroke.RealF3} for such a report as long as it has not seen one yet, and drops it. So the first
 * Ctrl+F3 after the start did nothing. Patterns are wrapped so that a modified F3 comes out as a {@code RealF3}.
 */
final class ModifiedF3 extends KeyStroke.RealF3 {
    private final boolean ctrl;
    private final boolean alt;
    private final boolean shift;

    private ModifiedF3(KeyStroke from) {
        this.ctrl = from.isCtrlDown();
        this.alt = from.isAltDown();
        this.shift = from.isShiftDown();
    }

    @Override
    public boolean isCtrlDown() {
        return ctrl;
    }

    @Override
    public boolean isAltDown() {
        return alt;
    }

    @Override
    public boolean isShiftDown() {
        return shift;
    }

    /** Wraps every pattern of the decoder, keeping their order (the first full match wins). */
    static void install(InputDecoder decoder) {
        List<CharacterPattern> patterns = new ArrayList<>(decoder.getPatterns());
        for (CharacterPattern pattern : patterns) {
            decoder.removePattern(pattern);
        }
        for (CharacterPattern pattern : patterns) {
            decoder.addProfile(() -> List.of(wrap(pattern)));
        }
    }

    static CharacterPattern wrap(CharacterPattern pattern) {
        return sequence -> {
            CharacterPattern.Matching matching = pattern.match(sequence);
            KeyStroke key = matching == null ? null : matching.fullMatch;
            if (key != null && key.getKeyType() == KeyType.F3 && !(key instanceof KeyStroke.RealF3)) {
                return new CharacterPattern.Matching(matching.partialMatch, new ModifiedF3(key));
            }
            return matching;
        };
    }
}
