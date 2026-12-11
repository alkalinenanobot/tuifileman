package org.ds.tuifileman.search;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Reads UTF-8 where every byte that is not part of a valid UTF-8 sequence is one character of a single-byte fallback
 * charset, so a file that is ASCII for a long stretch and then has a windows-1252 {@code µ} or {@code ·}, or mixes
 * both encodings, reads right without a replacement character. A sequence cut off by the end of the input is read as
 * fallback bytes too. The JDK decoder does the valid UTF-8 (at its intrinsic speed); only the bytes it reports as
 * malformed are mapped here.
 */
final class LenientUtf8Reader extends Reader {
    private static final int BUFFER = 16 * 1024;

    private final InputStream in;
    private final char[] high;
    private final ByteBuffer bytes;
    private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
    private boolean eof;

    /**
     * @param high the characters of the bytes 0x80..0xFF in the fallback charset, see {@link #table}
     */
    LenientUtf8Reader(InputStream in, char[] high) {
        this.in = in;
        this.high = high;
        this.bytes = ByteBuffer.allocate(BUFFER).flip();
    }

    private LenientUtf8Reader(byte[] data, int offset, int length, char[] high) {
        this.in = null;
        this.high = high;
        this.bytes = ByteBuffer.wrap(data, offset, length);
        this.eof = true;
    }

    /** The characters of the bytes 0x80..0xFF in a single-byte charset; an unmapped byte keeps its value. */
    static char[] table(Charset fallback) {
        byte[] codes = new byte[128];
        for (int i = 0; i < codes.length; i++) {
            codes[i] = (byte) (0x80 + i);
        }
        String text = new String(codes, fallback);
        char[] high = new char[128];
        for (int i = 0; i < high.length; i++) {
            char c = text.length() == high.length ? text.charAt(i) : '\uFFFD';
            high[i] = c == '\uFFFD' ? (char) (0x80 + i) : c;
        }
        return high;
    }

    /** The first {@code length} bytes of {@code data} as text. */
    static String decode(byte[] data, int length, char[] high) {
        return decode(data, 0, length, high);
    }

    /** {@code length} bytes of {@code data} starting at {@code offset} as text. */
    static String decode(byte[] data, int offset, int length, char[] high) {
        if (length <= 0) {
            return "";
        }
        char[] chars = new char[length]; // never more characters than bytes
        try {
            int n = new LenientUtf8Reader(data, offset, length, high).read(chars, 0, length);
            return n <= 0 ? "" : new String(chars, 0, n);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e); // there is no stream that could fail
        }
    }

    @Override
    public int read(char[] cbuf, int off, int len) throws IOException {
        if (len == 0) {
            return 0;
        }
        CharBuffer out = CharBuffer.wrap(cbuf, off, len);
        while (out.hasRemaining()) {
            CoderResult result = decoder.decode(bytes, out, eof);
            if (result.isError()) {
                // map the bad bytes one by one: as many as fit, the decoder reports the rest again
                for (int i = 0; i < result.length() && out.hasRemaining(); i++) {
                    int b = bytes.get() & 0xFF;
                    out.put(b < 0x80 ? (char) b : high[b - 0x80]);
                }
            } else if (result.isOverflow() || eof) {
                break; // with eof, underflow means every byte is used (a cut sequence comes back as an error)
            } else {
                bytes.compact();
                int read = in.read(bytes.array(), bytes.arrayOffset() + bytes.position(), bytes.remaining());
                if (read < 0) {
                    eof = true;
                } else {
                    bytes.position(bytes.position() + read);
                }
                bytes.flip();
            }
        }
        int n = out.position() - off;
        return n == 0 ? -1 : n;
    }

    @Override
    public void close() throws IOException {
        if (in != null) {
            in.close();
        }
    }
}
