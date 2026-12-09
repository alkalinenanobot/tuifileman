package org.ds.tuifileman.config;

import java.nio.charset.Charset;

/**
 * The single-byte charset for text that is not UTF-8: find reads the bytes of a file that are not valid UTF-8 in
 * it (and a whole file whose start is not UTF-8), the viewer, the editor and file compare a whole file that is not
 * UTF-8. {@code find --fallback-encoding} wins over {@code [text] fallback_encoding} of the INI file, which wins over
 * {@link #DEFAULT}. Not the system code page by default: on Linux and macOS that is UTF-8 (no fallback at all) and
 * the same file should give the same result on every machine.
 */
public final class FallbackEncoding {
    public static final String DEFAULT = "windows-1252";

    private static volatile Charset chosen;

    private FallbackEncoding() { }

    /**
     * A charset name, or {@code native} for the system code page when that is a single-byte one (else
     * {@link #DEFAULT}).
     *
     * @throws IllegalArgumentException for an unknown charset or one that is not single-byte with ASCII kept
     */
    public static Charset parse(String name) {
        String wanted = name.strip();
        if (wanted.equalsIgnoreCase("native")) {
            try {
                Charset system = Charset.forName(System.getProperty("native.encoding", DEFAULT));
                return singleByte(system) ? system : Charset.forName(DEFAULT);
            } catch (IllegalArgumentException e) {
                return Charset.forName(DEFAULT);
            }
        }
        Charset charset;
        try {
            charset = Charset.forName(wanted);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("'" + name + "' is not a known charset");
        }
        if (!singleByte(charset)) {
            throw new IllegalArgumentException("'" + name + "' is not a single-byte charset that keeps ASCII"
                    + " (such as windows-1252, windows-1250, ISO-8859-2) or native");
        }
        return charset;
    }

    /** The charset of this run. */
    public static Charset get() {
        Charset charset = chosen;
        if (charset == null) {
            charset = configured();
            chosen = charset;
        }
        return charset;
    }

    /** Sets the charset of this run ({@code --fallback-encoding}); null goes back to the INI file. */
    public static void use(Charset charset) {
        chosen = charset;
    }

    private static Charset configured() {
        Config config = Config.get();
        String text = config.text("text.fallback_encoding", "");
        if (text.isBlank()) {
            return Charset.forName(DEFAULT);
        }
        try {
            return parse(text);
        } catch (IllegalArgumentException e) {
            config.warn("text.fallback_encoding: " + e.getMessage());
            return Charset.forName(DEFAULT);
        }
    }

    /** Every byte is one character and the ASCII bytes stay ASCII, so the text can be read byte by byte. */
    private static boolean singleByte(Charset charset) {
        if (!charset.canEncode() || charset.newEncoder().maxBytesPerChar() != 1.0f) {
            return false;
        }
        byte[] all = new byte[256];
        for (int i = 0; i < all.length; i++) {
            all[i] = (byte) i;
        }
        String text = new String(all, charset);
        if (text.length() != all.length) {
            return false;
        }
        for (int i = 0; i < 128; i++) {
            if (text.charAt(i) != i) {
                return false;
            }
        }
        return true;
    }
}
