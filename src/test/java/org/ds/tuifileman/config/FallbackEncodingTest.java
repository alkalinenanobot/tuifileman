package org.ds.tuifileman.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.Charset;
import org.junit.jupiter.api.Test;

class FallbackEncodingTest {
    @Test
    void onlySingleByteCharsetsThatKeepAsciiAreTaken() {
        assertEquals(Charset.forName("windows-1250"), FallbackEncoding.parse(" windows-1250 "));
        assertEquals(Charset.forName("ISO-8859-2"), FallbackEncoding.parse("latin2"));
        assertThrows(IllegalArgumentException.class, () -> FallbackEncoding.parse("UTF-8"));
        assertThrows(IllegalArgumentException.class, () -> FallbackEncoding.parse("UTF-16LE"));
        assertThrows(IllegalArgumentException.class, () -> FallbackEncoding.parse("IBM037"), "EBCDIC: not ASCII");
        assertThrows(IllegalArgumentException.class, () -> FallbackEncoding.parse("no-such-charset"));
    }

    @Test
    void nativeIsTheSystemCodePageOnlyWhenThatIsSingleByte() {
        String saved = System.getProperty("native.encoding");
        try {
            System.setProperty("native.encoding", "windows-1250");
            assertEquals(Charset.forName("windows-1250"), FallbackEncoding.parse("native"));
            System.setProperty("native.encoding", "UTF-8");
            assertEquals(Charset.forName("windows-1252"), FallbackEncoding.parse("NATIVE"));
        } finally {
            System.setProperty("native.encoding", saved);
        }
    }
}
