package org.ds.tuifileman.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.ds.tuifileman.Fixtures;
import org.ds.tuifileman.config.FallbackEncoding;
import org.ds.tuifileman.search.FileSearch.Hit;
import org.ds.tuifileman.search.FileSearch.Query;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileSearchTest {
    private static final Charset CP1252 = Charset.forName("windows-1252");

    @TempDir
    Path root;

    private FileSearch last;

    @BeforeEach
    void independentOfTheIniFile() {
        FallbackEncoding.use(CP1252);
    }

    @AfterEach
    void backToTheIniFile() {
        FallbackEncoding.use(null);
    }

    private static Path write(Path file, byte[]... parts) throws IOException {
        java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
        for (byte[] part : parts) {
            all.writeBytes(part);
        }
        return Files.write(file, all.toByteArray());
    }

    /** 20 000 bytes of ASCII in 200 lines: more than the sniffed start of a file. */
    private static byte[] asciiHeader() {
        return ("x".repeat(99) + "\n").repeat(200).getBytes(StandardCharsets.US_ASCII);
    }

    private List<String> find(String names, boolean archives, String text, boolean matchCase, int depth) {
        last = new FileSearch(new Query(root, names, archives, text, matchCase, depth));
        last.run();
        List<String> paths = new ArrayList<>();
        for (Hit hit; (hit = last.poll()) != null; ) {
            paths.add(root.relativize(Path.of(hit.archive() == null ? hit.path() : hit.path().replace('!', java.io.File.separatorChar)))
                    .toString().replace('\\', '/'));
        }
        paths.sort(String::compareTo);
        return paths;
    }

    private List<String> find(String names) {
        return find(names, false, "", false, FileSearch.UNLIMITED);
    }

    private Path zip(String name, String... pairs) throws IOException {
        Path file = root.resolve(name);
        try (OutputStream out = Files.newOutputStream(file); ZipOutputStream zip = new ZipOutputStream(out)) {
            for (int i = 0; i < pairs.length; i += 2) {
                zip.putNextEntry(new ZipEntry(pairs[i]));
                zip.write(pairs[i + 1].getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return file;
    }

    @Test
    void severalPatternsInOneRoundAndWildcards() throws Exception {
        Fixtures.file(root, "a.txt", "x");
        Fixtures.file(root, "sub/b.ini", "x");
        Fixtures.file(root, "sub/deep/c.TXT", "x");
        Fixtures.file(root, "sub/d.log", "x");
        Fixtures.file(root, "file1.dat", "x");
        Fixtures.file(root, "file22.dat", "x");

        assertEquals(List.of("a.txt", "sub/b.ini", "sub/deep/c.TXT"), find("*.txt,*.ini"));
        assertEquals(List.of("a.txt", "sub/b.ini", "sub/deep/c.TXT"), find(" *.txt ; *.ini "));
        assertEquals(List.of("file1.dat"), find("file?.dat"));
    }

    @Test
    void aPatternWithoutWildcardsMatchesPartOfTheNameAndEmptyMatchesAll() throws Exception {
        Fixtures.file(root, "ReadMe.md", "x");
        Fixtures.file(root, "sub/readme.txt", "x");
        Fixtures.file(root, "other.txt", "x");

        assertEquals(List.of("ReadMe.md", "sub/readme.txt"), find("readme"));
        assertEquals(List.of("ReadMe.md", "other.txt", "sub", "sub/readme.txt"), find(""));
    }

    @Test
    void foldersMatchByNameButNotWhenSearchingText() throws Exception {
        Fixtures.file(root, "logs/a.txt", "needle");

        assertEquals(List.of("logs"), find("log*"));
        assertEquals(List.of(), find("log*", false, "needle", false, FileSearch.UNLIMITED));
    }

    @Test
    void depthLimitCountsFolderLevelsAndAnArchiveCountsAsAFolder() throws Exception {
        Fixtures.file(root, "top.txt", "x");
        Fixtures.file(root, "one/a.txt", "x");
        Fixtures.file(root, "one/two/b.txt", "x");

        assertEquals(List.of("top.txt"), find("*.txt", false, "", false, 1));
        assertEquals(List.of("one/a.txt", "top.txt"), find("*.txt", false, "", false, 2));
        assertEquals(List.of("one/a.txt", "one/two/b.txt", "top.txt"), find("*.txt", false, "", false, 3));

        zip("pack.zip", "top.txt", "x", "dir/deep.txt", "x");
        assertEquals(List.of("top.txt"), find("*.txt", true, "", false, 1));
        assertEquals(List.of("one/a.txt", "pack.zip/top.txt", "top.txt"), find("*.txt", true, "", false, 2));
        assertEquals(List.of("one/a.txt", "one/two/b.txt", "pack.zip/dir/deep.txt", "pack.zip/top.txt", "top.txt"),
                find("*.txt", true, "", false, 3));
    }

    @Test
    void textSearchIsCaseInsensitiveUnlessAskedAndReportsTheFirstLine() throws Exception {
        Fixtures.file(root, "a.txt", "first\nsecond Needle here\nthird needle\n");
        Fixtures.file(root, "b.txt", "nothing\n");

        assertEquals(List.of("a.txt"), find("*", false, "NEEDLE", false, FileSearch.UNLIMITED));
        Hit hit = null;
        last = new FileSearch(new Query(root, "*", false, "needle", false, FileSearch.UNLIMITED));
        last.run();
        hit = last.poll();
        assertNotNull(hit);
        assertEquals(2, hit.line());
        assertEquals("second Needle here", hit.snippet());
        assertEquals(List.of("a.txt"), find("*", false, "Needle", true, FileSearch.UNLIMITED));
        assertEquals(List.of(), find("*", false, "NEEDLE", true, FileSearch.UNLIMITED));
    }

    @Test
    void textSearchCombinesWithTheNameFilterAndSkipsBinaryFiles() throws Exception {
        Fixtures.file(root, "a.txt", "needle");
        Fixtures.file(root, "a.log", "needle");
        Files.write(root.resolve("bin.dat"), new byte[] {'n', 'e', 'e', 'd', 'l', 'e', 0, 1, 2});

        assertEquals(List.of("a.txt"), find("*.txt", false, "needle", false, FileSearch.UNLIMITED));
        assertEquals(List.of("a.log", "a.txt"), find("*", false, "needle", false, FileSearch.UNLIMITED));
    }

    @Test
    void textInOtherEncodingsIsFound() throws Exception {
        Files.write(root.resolve("utf8.txt"), "grüße\n".getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("latin.txt"), "grüße\n".getBytes(java.nio.charset.Charset.forName("windows-1252")));
        Files.write(root.resolve("utf16.txt"), "grüße\n".getBytes(StandardCharsets.UTF_16));
        Files.write(root.resolve("utf16le.txt"), "\uFEFFgrüße\n".getBytes(StandardCharsets.UTF_16LE));

        assertEquals(List.of("latin.txt", "utf16.txt", "utf16le.txt", "utf8.txt"),
                find("*", false, "grüße", false, FileSearch.UNLIMITED));
    }

    @Test
    void aMatchAcrossThePiecesOfAVeryLongLineIsFound() throws Exception {
        String line = "x".repeat(64 * 1024 - 3) + "needle" + "y".repeat(100);
        Fixtures.file(root, "long.txt", line);

        assertEquals(List.of("long.txt"), find("*", false, "needle", true, FileSearch.UNLIMITED));
    }

    @Test
    void aMatchOnTheBoundaryOfTheReadBlocksIsFoundWithItsLineAndSnippet() throws Exception {
        // The byte scan gets the 8 KiB sniffed head first, then blocks of 1 MiB plus the length of the text, keeping
        // the last 13 bytes of the previous read: put the text across the end of each of the first two reads.
        // The second boundary also lies beyond the buffer the line number is counted with.
        String needle = "boundaryneedle";
        int[] boundaries = {8192, 8192 + (1 << 20) + 1};
        for (int boundary : boundaries) {
            StringBuilder body = new StringBuilder();
            int line = 1;
            while (body.length() < boundary - 7) {
                body.append("filler line ").append(line++).append('\n');
            }
            body.setLength(boundary - 7); // 7 characters of the text before the boundary, 7 after
            body.append(needle).append(" after\r\nnext line\r\n");
            Path dir = Files.createDirectories(root.resolve("b" + boundary));
            Fixtures.file(dir, "big.txt", body.toString());
            int expectedLine = (int) body.chars().filter(c -> c == '\n').count() - 1; // the line before the last

            last = new FileSearch(new Query(dir, "*", false, "BoundaryNeedle", false, FileSearch.UNLIMITED));
            last.run();
            Hit hit = last.poll();
            assertNotNull(hit, "boundary " + boundary);
            assertEquals(expectedLine, hit.line(), "boundary " + boundary);
            assertTrue(hit.snippet().endsWith(needle + " after"), hit.snippet());
        }
    }

    @Test
    void bothFormsOfANonAsciiTextAreFoundAcrossTheReadBlocks() throws Exception {
        // One scan looks for the UTF-8 form (12 bytes) and the windows-1252 form (10 bytes) together; it keeps the
        // last 11 bytes of a read. Put each form across the end of each of the first two reads.
        String needle = "gr\u00fc\u00dfneedle";
        int[] boundaries = {8192, 8192 + (1 << 20) + 1};
        for (int boundary : boundaries) {
            for (Charset charset : List.of(StandardCharsets.UTF_8, CP1252)) {
                StringBuilder filler = new StringBuilder();
                for (int line = 1; filler.length() < boundary - 5; line++) {
                    filler.append("filler line ").append(line).append('\n');
                }
                filler.setLength(boundary - 5); // 5 bytes of the text before the boundary
                Path dir = Files.createDirectories(root.resolve("b" + boundary + charset.name()));
                write(dir.resolve("big.txt"), filler.toString().getBytes(StandardCharsets.US_ASCII),
                        (needle + " after\r\nnext line\r\n").getBytes(charset));

                last = new FileSearch(new Query(dir, "*", false, "GR\u00dc\u00dfNEEDLE", false, FileSearch.UNLIMITED));
                last.run();
                Hit hit = last.poll();
                assertNotNull(hit, boundary + " " + charset);
                assertTrue(hit.snippet().endsWith(needle + " after"), boundary + " " + charset + ": " + hit.snippet());
            }
        }
    }

    @Test
    void theLastLineWithoutALineEndIsSearched() throws Exception {
        Fixtures.file(root, "t.txt", "one\r\ntwo\r\nthree needle");

        last = new FileSearch(new Query(root, "*", false, "NEEDLE", false, FileSearch.UNLIMITED));
        last.run();
        Hit hit = last.poll();
        assertNotNull(hit);
        assertEquals(3, hit.line());
        assertEquals("three needle", hit.snippet());
    }

    private List<Hit> search(String text, boolean regex, boolean allMatches, int maxHits) {
        last = new FileSearch(new Query(root, "*", false, text, false, regex, allMatches, FileSearch.UNLIMITED,
                maxHits, relative -> false, org.ds.tuifileman.ignore.IgnoreMatcher.NONE));
        last.run();
        List<Hit> hits = new ArrayList<>();
        for (Hit hit; (hit = last.poll()) != null; ) {
            hits.add(hit);
        }
        return hits;
    }

    @Test
    void aRegexIsMatchedOneLineAtATimeAndAnchorsWorkWithCrLf() throws Exception {
        Fixtures.file(root, "a.txt", "error x1\r\nERROR 42\r\nno error 7 here\r\n");
        Fixtures.file(root, "b.txt", "error\n42\n");

        List<Hit> hits = search("^error [0-9]+$", true, false, FileSearch.UNLIMITED);
        assertEquals(1, hits.size(), "a match never spans lines");
        assertEquals(2, hits.get(0).line());
        assertEquals("ERROR 42", hits.get(0).snippet());
        assertEquals(List.of(), search("e.ror [0-9]+", false, false, FileSearch.UNLIMITED), "literal without regex");
        assertEquals(List.of(), search("\\s+$", true, false, FileSearch.UNLIMITED), "the CR of a line is not part of it");
        assertEquals(2, search("[0-9]\\z", true, false, FileSearch.UNLIMITED).size(), "\\z is the end of the line, CR or not");
    }

    @Test
    void fallbackBytesAfterALongAsciiStartAreReadInTheFallbackCharset() throws Exception {
        byte[] line = "/* N\u00b7m */\n".getBytes(CP1252);
        write(root.resolve("late.c"), asciiHeader(), line);
        write(root.resolve("early.c"), line);

        List<Hit> hits = search("n\u00b7m", false, false, FileSearch.UNLIMITED);
        assertEquals(2, hits.size(), "a non-ASCII text is found late in the file as well");
        for (Hit hit : hits) {
            assertEquals("/* N\u00b7m */", hit.snippet());
        }
        List<Hit> ascii = search("m */", false, false, FileSearch.UNLIMITED);
        Hit late = ascii.stream().filter(hit -> hit.name().equals("late.c")).findFirst().orElseThrow();
        assertEquals(201, late.line());
        assertEquals("/* N\u00b7m */", late.snippet(), "no replacement character in the snippet");
        assertEquals(List.of("/* N\u00b7m */", "/* N\u00b7m */"),
                search("N.m \\*/$", true, true, FileSearch.UNLIMITED).stream().map(Hit::snippet).toList());
    }

    @Test
    void utf8AndFallbackBytesMixedAfterAnAsciiStartAreBothFound() throws Exception {
        write(root.resolve("mixed.txt"), asciiHeader(), "caf\u00e9\n".getBytes(StandardCharsets.UTF_8),
                "20\u00b0C\n".getBytes(CP1252));

        assertEquals(201, search("CAF\u00c9", false, false, FileSearch.UNLIMITED).get(0).line());
        Hit degrees = search("\u00b0c", false, false, FileSearch.UNLIMITED).get(0);
        assertEquals(202, degrees.line());
        assertEquals("20\u00b0C", degrees.snippet());
    }

    @Test
    void theFallbackCharsetIsTheConfiguredOne() throws Exception {
        // 0xF5 is \u0151 (o with double acute) in windows-1250 and \u00f5 (o with tilde) in windows-1252
        write(root.resolve("hu.txt"), asciiHeader(), new byte[] {'t', (byte) 0xF5, 'r', '\n'});

        assertEquals(List.of(), search("t\u0151r", false, false, FileSearch.UNLIMITED));
        assertEquals("t\u00f5r", search("t\u00f5r", false, false, FileSearch.UNLIMITED).get(0).snippet());
        FallbackEncoding.use(Charset.forName("windows-1250"));
        assertEquals("t\u0151r", search("T\u0150R", false, false, FileSearch.UNLIMITED).get(0).snippet());
    }

    @Test
    void aByteThatOnlyStartsAUtf8SequenceAtTheEndOfTheFileIsAFallbackCharacter() throws Exception {
        // 0xE9 (e acute in windows-1252) would start a three byte UTF-8 sequence, but the file ends there
        write(root.resolve("end.txt"), asciiHeader(), new byte[] {'c', 'a', 'f', (byte) 0xE9});

        assertEquals("caf\u00e9", search("caf\u00e9", false, false, FileSearch.UNLIMITED).get(0).snippet());
        assertEquals("caf\u00e9", search("caf\u00e9", false, true, FileSearch.UNLIMITED).get(0).snippet());
    }

    @Test
    void aSingleFileIsSearchedAloneAndTheNameFilterStillApplies() throws Exception {
        Path file = Fixtures.file(root, "sub/early.c", "int needle;\n");
        Fixtures.file(root, "other/early.c", "int needle;\n");

        last = new FileSearch(new Query(file, "", false, "needle", false, FileSearch.UNLIMITED));
        last.run();
        Hit hit = last.poll();
        assertNotNull(hit);
        assertEquals(file.toString(), hit.path());
        assertEquals(null, last.poll());
        assertEquals(1, last.examined());
        assertEquals(null, last.error());
        last = new FileSearch(new Query(file, "*.h", false, "needle", false, FileSearch.UNLIMITED));
        last.run();
        assertEquals(null, last.poll());
    }

    @Test
    void anEmptyLineRegexDoesNotMatchAfterTheLastLineEnd() throws Exception {
        Fixtures.file(root, "a.txt", "one\r\ntwo\r\n");
        Fixtures.file(root, "b.txt", "one\n\nthree");

        List<Hit> hits = search("^$", true, true, FileSearch.UNLIMITED);
        assertEquals(1, hits.size(), hits.toString());
        assertEquals("b.txt", hits.get(0).name());
        assertEquals(List.of(2), hits.get(0).matches().stream().map(FileSearch.Match::line).toList());
    }

    @Test
    void allMatchesReportsEachMatchingLineOnceAndTheLimitCountsLines() throws Exception {
        String longLine = "needle" + "x".repeat(70_000) + "needle";
        Fixtures.file(root, "a.txt", "needle one\nnothing\n" + longLine + "\nneedle needle\n");

        List<Hit> hits = search("NEEDLE", false, true, FileSearch.UNLIMITED);
        assertEquals(1, hits.size());
        assertEquals(List.of(1, 3, 4), hits.get(0).matches().stream().map(FileSearch.Match::line).toList(),
                "one entry per line, also for a line read in pieces");
        assertEquals(3, last.hitCount());
        assertEquals(1, last.fileCount());
        assertEquals(false, last.truncated());

        hits = search("needle", false, true, 2);
        assertEquals(List.of(1, 3), hits.get(0).matches().stream().map(FileSearch.Match::line).toList());
        assertEquals(2, last.hitCount());
        assertTrue(last.truncated());
    }

    @Test
    void allMatchesFindsMatchesAcrossBlockBoundariesAndVeryLongLines() throws Exception {
        String needle = "BoundaryNeedle";
        StringBuilder body = new StringBuilder();
        // Hit on line 1 (inside SNIFF head)
        body.append("start ").append(needle).append(" first\r\n");
        int line = 2;
        // Put a hit straddling the 1 MiB - CONTEXT_AFTER boundary
        int boundary1 = (1 << 20) - 1024;
        while (body.length() < boundary1 - 5) {
            body.append("filler line ").append(line++).append('\n');
        }
        body.setLength(boundary1 - 5);
        int hitLine2 = (int) body.chars().filter(c -> c == '\n').count() + 1;
        body.append(needle).append(" across block1\r\n");
        line = hitLine2 + 1;
        // Very long line (> 1.1 MiB) with two hits far apart: must still report once
        int longHitLine = line;
        body.append("a".repeat(5000)).append(needle).append("b".repeat(1_100_000)).append(needle).append("c".repeat(1000)).append('\n');
        line++;
        // Final line without trailing newline
        int lastHitLine = line;
        body.append("tail ").append(needle).append(" end");
        Fixtures.file(root, "bigall.txt", body.toString());

        List<Hit> hits = search("boundaryneedle", false, true, FileSearch.UNLIMITED);
        assertEquals(1, hits.size());
        assertEquals(List.of(1, hitLine2, longHitLine, lastHitLine),
                hits.get(0).matches().stream().map(FileSearch.Match::line).toList());
        assertEquals("start " + needle + " first", hits.get(0).matches().get(0).snippet());
        assertTrue(hits.get(0).matches().get(1).snippet().endsWith(needle + " across block1"),
                hits.get(0).matches().get(1).snippet());
        assertTrue(hits.get(0).matches().get(2).snippet().contains(needle),
                hits.get(0).matches().get(2).snippet());
        assertEquals("tail " + needle + " end", hits.get(0).matches().get(3).snippet());
    }

    @Test
    void allMatchesWorksWithNonAsciiUtf8AndFallbackEncodings() throws Exception {
        // Mix UTF-8 and windows-1252 after a >8 KiB ASCII header so both forms are tested in one file
        write(root.resolve("mixed-all.txt"),
                asciiHeader(),
                "first caf\u00e9 line\r\n".getBytes(StandardCharsets.UTF_8),
                "plain line\n".getBytes(StandardCharsets.US_ASCII),
                "second CAF\u00c9 line\n".getBytes(CP1252),
                "third caf\u00e9 and caf\u00e9".getBytes(StandardCharsets.UTF_8));

        List<Hit> hits = search("caf\u00e9", false, true, FileSearch.UNLIMITED);
        assertEquals(1, hits.size());
        assertEquals(List.of(201, 203, 204), hits.get(0).matches().stream().map(FileSearch.Match::line).toList());
        assertEquals("first caf\u00e9 line", hits.get(0).matches().get(0).snippet());
        assertEquals("second CAF\u00c9 line", hits.get(0).matches().get(1).snippet());
        assertEquals("third caf\u00e9 and caf\u00e9", hits.get(0).matches().get(2).snippet());
    }

    @Test
    void regexLiteralExtractsGuaranteedLiteralsIncludingInlineFlagsAndAlternations() {
        assertEquals(new RegexLiteral.Plan(List.of("total instances: "), false),
                RegexLiteral.plan("total instances: [0-9]+"));
        assertEquals(new RegexLiteral.Plan(List.of("ERROR "), false),
                RegexLiteral.plan("^ERROR [0-9]+$"));
        assertEquals(new RegexLiteral.Plan(List.of("foo.bar"), false),
                RegexLiteral.plan("foo\\.bar\\d+"));
        assertEquals(new RegexLiteral.Plan(List.of("hello"), false),
                RegexLiteral.plan("(?:hello)\\s+world?"));
        assertEquals(new RegexLiteral.Plan(List.of("ab"), false), RegexLiteral.plan("abc?"));
        assertEquals(new RegexLiteral.Plan(List.of("ab"), false), RegexLiteral.plan("ab+c"));
        assertEquals(new RegexLiteral.Plan(List.of("foo"), false), RegexLiteral.plan("\\Qfoo\\E\\d+"));
        assertEquals(new RegexLiteral.Plan(List.of("xay"), false), RegexLiteral.plan("x(a)y"));
        // Inline flags (except (?x)) and alternations
        assertEquals(new RegexLiteral.Plan(List.of("hello"), true), RegexLiteral.plan("(?i)hello"));
        assertEquals(new RegexLiteral.Plan(List.of("hello"), false), RegexLiteral.plan("(?-i)hello"));
        assertEquals(new RegexLiteral.Plan(List.of("foo", "bar"), true), RegexLiteral.plan("(?i:foo|bar)"));
        assertEquals(new RegexLiteral.Plan(List.of("foo", "bar"), false), RegexLiteral.plan("foo|bar"));
        assertEquals(new RegexLiteral.Plan(List.of("ALPHA_ONE", "BETA_TWO", "GAMMA_THREE"), true),
                RegexLiteral.plan("(?i).*(ALPHA_ONE|BETA_TWO|GAMMA_THREE).*"));
        // Subsumption collapses foo_bar|foo to just foo
        assertEquals(new RegexLiteral.Plan(List.of("foo"), false), RegexLiteral.plan("foo_bar|foo"));
        // >64 branches with a shared prefix fall back to the longest common substring
        StringBuilder many = new StringBuilder();
        for (int i = 10; i < 90; i++) {
            if (i > 10) {
                many.append('|');
            }
            many.append("SIGNAL_PREFIX_").append(i);
        }
        assertEquals(new RegexLiteral.Plan(List.of("SIGNAL_PREFIX_"), false), RegexLiteral.plan(many.toString()));
        // >64 branches with no common >=2 substring -> null
        StringBuilder disjoint = new StringBuilder();
        for (int i = 0; i < 70; i++) {
            if (i > 0) {
                disjoint.append('|');
            }
            disjoint.append((char) ('A' + (i / 26))).append((char) ('a' + (i % 26))).append(i);
        }
        assertEquals(null, RegexLiteral.plan(disjoint.toString()));
        assertEquals(null, RegexLiteral.plan("foo|\\d+"));
        assertEquals(null, RegexLiteral.plan("foo|a"));
        assertEquals(null, RegexLiteral.plan("[0-9]{4}-[0-9]{2}"));
        assertEquals(null, RegexLiteral.plan("(?x)hello world"));
        assertEquals(null, RegexLiteral.plan("(?:foo)?"));
        assertEquals(null, RegexLiteral.plan("a*b*"));
        // a quantified group is there at least once, not exactly once between its neighbours
        assertEquals(new RegexLiteral.Plan(List.of("ab"), false), RegexLiteral.plan("x(ab)+y"));
        assertEquals(new RegexLiteral.Plan(List.of("ab"), false), RegexLiteral.plan("x(ab){2}y"));
        assertEquals(new RegexLiteral.Plan(List.of("cde"), false), RegexLiteral.plan("(ab)+cde"));
    }

    @Test
    void stripWildcardsRemovesOnlyRedundantUnanchoredTopLevelDotStar() {
        assertEquals("(?i)(ALPHA_ONE|BETA_TWO)", RegexLiteral.stripWildcards("(?i).*(ALPHA_ONE|BETA_TWO).*"));
        assertEquals("(?i)(ALPHA_ONE|BETA_TWO)", RegexLiteral.stripWildcards("(?i).*?(ALPHA_ONE|BETA_TWO).*?"));
        assertEquals("foo|bar", RegexLiteral.stripWildcards(".*foo|bar.*"));
        assertEquals("(?i)foo", RegexLiteral.stripWildcards(".*(?i)foo.*"));
        assertEquals("foo\\\\", RegexLiteral.stripWildcards("foo\\\\.*"));
        // Must NOT strip possessive, escaped dot, anchored, comments mode, bare .*, or invalid syntax
        assertEquals(".*+foo", RegexLiteral.stripWildcards(".*+foo"));
        assertEquals("foo\\.*", RegexLiteral.stripWildcards("foo\\.*"));
        assertEquals("^.*foo.*$", RegexLiteral.stripWildcards("^.*foo.*$"));
        assertEquals("^.*", RegexLiteral.stripWildcards("^.*"));
        assertEquals(".*$", RegexLiteral.stripWildcards(".*$"));
        assertEquals("(?x) .* foo .*", RegexLiteral.stripWildcards("(?x) .* foo .*"));
        assertEquals(".*", RegexLiteral.stripWildcards(".*"));
        assertEquals("(?i).*", RegexLiteral.stripWildcards("(?i).*"));
        assertEquals(".*|foo", RegexLiteral.stripWildcards(".*|foo"));
        assertEquals("foo|.*", RegexLiteral.stripWildcards("foo|.*"));
        assertEquals(".*(foo", RegexLiteral.stripWildcards(".*(foo"));
        assertEquals(".*(?:(?=(a))X|b\\1)", RegexLiteral.stripWildcards(".*(?:(?=(a))X|b\\1)"));
        assertEquals(".*\\Q\\E?foo", RegexLiteral.stripWildcards(".*\\Q\\E?foo"));
    }

    @Test
    void inlineIgnoreCaseAlternationWithDotStarMatchesInArchivesAndPlainFiles() throws Exception {
        String longPrefix = "p".repeat(300);
        String longSuffix = "s".repeat(300);
        String content = "line1 nothing\n"
                + longPrefix + " alpha_one " + longSuffix + "\n"
                + "line3 beta_two value\n"
                + "line4 BETA_TWO_EXTRA\n";
        Fixtures.file(root, "plain.txt", content);
        zip("bundle.zip", "sub/data.txt", content, "sub/other.txt", "nothing here\n");

        String regex = "(?i).*(ALPHA_ONE|BETA_TWO).*";
        // Even with matchCase=true on the query, (?i) inside the regex must still match lowercase via the prefilter
        last = new FileSearch(new Query(root, "*", true, regex, true, true, true, FileSearch.UNLIMITED,
                FileSearch.UNLIMITED, relative -> false, org.ds.tuifileman.ignore.IgnoreMatcher.NONE));
        last.run();
        List<Hit> hits = new ArrayList<>();
        for (Hit hit; (hit = last.poll()) != null; ) {
            hits.add(hit);
        }
        hits.sort(FileSearch.BY_PATH);
        assertEquals(List.of("data.txt", "plain.txt"), hits.stream().map(Hit::name).toList());
        for (Hit hit : hits) {
            assertEquals(List.of(2, 3, 4), lineNumbers(hit), hit.name());
            // Stripping .* centers the snippet around the actual match instead of dumping the whole 611-char line
            String snippet = hit.matches().get(0).snippet();
            assertTrue(snippet.contains("alpha_one"), hit.name() + ": " + snippet);
            assertTrue(snippet.length() <= 220, "snippet should be windowed around match: " + snippet.length());
        }
    }

    @Test
    void nonAsciiAlternationMatchesUtf8AndFallbackEncodings() throws Exception {
        write(root.resolve("utf8.txt"), "first\ncaf\u00e9 latte\n".getBytes(StandardCharsets.UTF_8));
        write(root.resolve("cp1252.txt"), "first\nGR\u00dc\u00dfE hier\n".getBytes(CP1252));
        write(root.resolve("none.txt"), "plain ascii\n".getBytes(StandardCharsets.US_ASCII));

        List<Hit> hits = search("(?i).*(caf\u00e9|gr\u00fc\u00dfe).*", true, true, FileSearch.UNLIMITED);
        assertEquals(List.of("cp1252.txt", "utf8.txt"), hits.stream().map(Hit::name).sorted().toList());
        assertEquals(2, hits.get(0).line());
        assertEquals(2, hits.get(1).line());
    }

    @Test
    void regexEdgeCasesMatchDirectPatternParity() throws Exception {
        // Backreference observing backtracking order with leading .*
        assertRegexParity(".*(?:(?=(a))X|b\\1)", false, "ba\n".getBytes(StandardCharsets.UTF_8), List.of(1));
        // Empty \Q\E quantifier attachment
        assertRegexParity(".*\\Q\\E?foo", false, "foo\n".getBytes(StandardCharsets.UTF_8), List.of(1));
        assertRegexParity("foo|ab\\Q\\E?", false, "a\n".getBytes(StandardCharsets.UTF_8), List.of(1));
        // Multi-char \c) escape inside a group
        assertRegexParity("(\\c)foo|bar)", false, "bar\n".getBytes(StandardCharsets.UTF_8), List.of(1));
        // Cross-width Unicode case folding and subsumption
        assertRegexParity("(?i)Kx|\u212Ax", true, "\u212Ax\n".getBytes(StandardCharsets.UTF_8), List.of(1));
        assertRegexParity("(?iu)kelvin|other", true, "\u212Aelvin\n".getBytes(StandardCharsets.UTF_8), List.of(1));
        assertRegexParity("(?iu)\u212A\u00e9|zz", true, "k\u00e9\n".getBytes(StandardCharsets.UTF_8), List.of(1));
        // Mixed UTF-8 and cp1252 bytes within a single literal (after an ASCII header)
        byte[] mixedCafeEuro = new byte[] {'c', 'a', 'f', (byte) 0xC3, (byte) 0xA9, (byte) 0x80, '\n'};
        assertRegexParity("caf\u00e9\u20ac|never", false, concat(asciiHeader(), mixedCafeEuro), List.of(201));
        byte[] mixedTwoNonAscii = new byte[] {(byte) 0xC3, (byte) 0xA9, (byte) 0x80, '\n'};
        assertRegexParity("\u00e9\u20ac|never", false, concat(asciiHeader(), mixedTwoNonAscii), List.of(201));
        // Replacement char U+FFFD produced by unmapped cp1252 byte 0x81 in a cp1252-sniffed file
        byte[] unmappedCp1252 = new byte[] {'a', 'b', (byte) 0x81, '\n'};
        assertRegexParity("ab\uFFFD|never", false, unmappedCp1252, CP1252, List.of(1));
        // Unmapped cp1252 byte 0x81 after an ASCII header keeps its byte value U+0081 in LenientUtf8Reader
        assertRegexParity("ab\u0081|never", false, concat(asciiHeader(), unmappedCp1252), List.of(201));
        // Bare trailing CR at EOF (no LF) must not be stripped
        assertRegexParity("foo\\r\\z|bar", false, "foo\r".getBytes(StandardCharsets.US_ASCII), List.of(1));
    }

    @Test
    void unequalLengthAlternationAcrossBlockBoundaryInPlainFileAndZip() throws Exception {
        StringBuilder body = new StringBuilder();
        int line = 1;
        int boundary = (1 << 20) - 20;
        while (body.length() < boundary) {
            body.append("filler line ").append(line++).append('\n');
        }
        int hit1 = line++;
        body.append("prefix LONG_ALTERNATIVE_SIGNAL_NAME suffix\r\n");
        int hit2 = line++;
        body.append("prefix ab suffix\n");
        String content = body.toString();

        Path dir = Files.createDirectories(root.resolve("boundary-alt"));
        Fixtures.file(dir, "plain.txt", content);
        Path archive = dir.resolve("pack.zip");
        try (OutputStream out = Files.newOutputStream(archive); ZipOutputStream zos = new ZipOutputStream(out)) {
            zos.putNextEntry(new ZipEntry("inside.txt"));
            zos.write(content.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        String regex = "(?i).*(LONG_ALTERNATIVE_SIGNAL_NAME|ab).*";
        for (boolean all : new boolean[] {false, true}) {
            last = new FileSearch(new Query(dir, "*", true, regex, false, true, all, FileSearch.UNLIMITED,
                    FileSearch.UNLIMITED, relative -> false, org.ds.tuifileman.ignore.IgnoreMatcher.NONE));
            last.run();
            List<Hit> hits = new ArrayList<>();
            for (Hit hit; (hit = last.poll()) != null; ) {
                hits.add(hit);
            }
            hits.sort(FileSearch.BY_PATH);
            assertEquals(List.of("inside.txt", "plain.txt"), hits.stream().map(Hit::name).toList(), "all=" + all);
            List<Integer> expected = all ? List.of(hit1, hit2) : List.of(hit1);
            for (Hit hit : hits) {
                assertEquals(expected, lineNumbers(hit), hit.name() + " all=" + all);
            }
        }
    }

    @Test
    void utf16BomFilesMatchSingleAndMultiLiteralRegexes() throws Exception {
        Files.write(root.resolve("u16.txt"), "\uFEFFfirst\nhello world\nALPHA_ONE here\n".getBytes(StandardCharsets.UTF_16LE));

        List<Hit> single = search("(?i).*hello.*", true, true, FileSearch.UNLIMITED);
        assertEquals(1, single.size());
        assertEquals(List.of(2), lineNumbers(single.get(0)));

        List<Hit> multi = search("(?i).*(alpha_one|beta_two).*", true, true, FileSearch.UNLIMITED);
        assertEquals(1, multi.size());
        assertEquals(List.of(3), lineNumbers(multi.get(0)));
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private void assertRegexParity(String regex, boolean matchCase, byte[] bytes, List<Integer> expectedLines)
            throws Exception {
        assertRegexParity(regex, matchCase, bytes, StandardCharsets.UTF_8, expectedLines);
    }

    private void assertRegexParity(String regex, boolean matchCase, byte[] bytes, Charset decodeAs,
                                   List<Integer> expectedLines) throws Exception {
        // Verify expectedLines against direct Pattern execution on decoded lines
        int flags = matchCase ? 0 : java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE;
        java.util.regex.Pattern direct = java.util.regex.Pattern.compile(regex, flags);
        String decoded = decodeAs == StandardCharsets.UTF_8
                ? LenientUtf8Reader.decode(bytes, bytes.length, LenientUtf8Reader.table(CP1252))
                : new String(bytes, decodeAs);
        List<Integer> directLines = new ArrayList<>();
        int num = 1;
        int pos = 0;
        while (pos < decoded.length()) {
            int nl = decoded.indexOf('\n', pos);
            String line = nl < 0 ? decoded.substring(pos)
                    : decoded.substring(pos, nl > pos && decoded.charAt(nl - 1) == '\r' ? nl - 1 : nl);
            if (direct.matcher(line).find()) {
                directLines.add(num);
            }
            if (nl < 0) {
                break;
            }
            pos = nl + 1;
            num++;
        }
        assertEquals(expectedLines, directLines, "direct Pattern sanity check for " + regex);

        Path dir = Files.createTempDirectory(root, "parity");
        write(dir.resolve("case.txt"), bytes);
        last = new FileSearch(new Query(dir, "*", false, regex, matchCase, true, true, FileSearch.UNLIMITED,
                FileSearch.UNLIMITED, relative -> false, org.ds.tuifileman.ignore.IgnoreMatcher.NONE));
        last.run();
        Hit hit = last.poll();
        assertNotNull(hit, "expected match for " + regex);
        assertEquals(directLines, lineNumbers(hit), regex);
    }

    @Test
    void regexPrefilterAndFallbackMatchAcrossBlockBoundariesAndAllMatches() throws Exception {
        StringBuilder body = new StringBuilder();
        body.append("2017-02-07 INFO start\r\n");
        int line = 2;
        int boundary = (1 << 20) - 32;
        while (body.length() < boundary) {
            body.append("filler line ").append(line++).append('\n');
        }
        int hit1 = line;
        body.append("total instances: 2349 across block\r\n");
        line++;
        // False positive for required literal ("total instances: ") that must be rejected by regex
        body.append("total instances: abcde not digits\n");
        line++;
        int hit2 = line;
        body.append("TOTAL INSTANCES: 9999 tail");
        Fixtures.file(root, "regexbig.txt", body.toString());

        // Prefiltered regex, first match only
        List<Hit> first = search("total instances: [0-9]+", true, false, FileSearch.UNLIMITED);
        assertEquals(1, first.size());
        assertEquals(hit1, first.get(0).line());
        assertEquals("total instances: 2349 across block", first.get(0).snippet());

        // Prefiltered regex, --all-matches
        List<Hit> all = search("total instances: [0-9]+", true, true, FileSearch.UNLIMITED);
        assertEquals(1, all.size());
        assertEquals(List.of(hit1, hit2), all.get(0).matches().stream().map(FileSearch.Match::line).toList());

        // Pure regex without literal (fastByteLines path), --all-matches
        List<Hit> noLit = search("^[0-9]{4}-[0-9]{2}-[0-9]{2}", true, true, FileSearch.UNLIMITED);
        assertEquals(1, noLit.size());
        assertEquals(List.of(1), noLit.get(0).matches().stream().map(FileSearch.Match::line).toList());

        // Inline flag regex (bypasses prefilter via fastByteLines)
        List<Hit> inlineFlag = search("(?-i)TOTAL INSTANCES: [0-9]+", true, true, FileSearch.UNLIMITED);
        assertEquals(1, inlineFlag.size());
        assertEquals(List.of(hit2), inlineFlag.get(0).matches().stream().map(FileSearch.Match::line).toList());
    }

    private static List<Integer> lineNumbers(Hit hit) {
        return hit.matches().stream().map(FileSearch.Match::line).toList();
    }

    @Test
    void aGroupWithAQuantifierDoesNotMakeTheRegexPrefilterMissALine() throws Exception {
        write(root.resolve("group.txt"), asciiHeader(), "see xababy here\n".getBytes(StandardCharsets.US_ASCII));

        for (String regex : new String[] {"x(ab)+y", "x(ab){2}y"}) {
            for (boolean all : new boolean[] {false, true}) {
                List<Hit> hits = search(regex, true, all, FileSearch.UNLIMITED);
                assertEquals(1, hits.size(), regex + " all=" + all);
                assertEquals(201, hits.get(0).line(), regex + " all=" + all);
            }
        }
    }

    @Test
    void aTextOrRegexLiteralLongerThanTheQuickPassLimitIsFoundInALargeFile() throws Exception {
        String needle = "N" + "q".repeat(3000);
        write(root.resolve("long-needle.txt"), asciiHeader(),
                ("tail " + needle + " end\n").getBytes(StandardCharsets.US_ASCII));

        for (boolean all : new boolean[] {false, true}) {
            List<Hit> literal = search(needle, false, all, FileSearch.UNLIMITED);
            assertEquals(1, literal.size(), "literal all=" + all);
            assertEquals(201, literal.get(0).line(), "literal all=" + all);
            List<Hit> regex = search(needle + "[0-9]*", true, all, FileSearch.UNLIMITED);
            assertEquals(1, regex.size(), "regex all=" + all);
            assertEquals(201, regex.get(0).line(), "regex all=" + all);
        }
    }

    @Test
    void regexMatchesAfterALineLongerThanTheScanBufferAreStillReported() throws Exception {
        Fixtures.file(root, "huge-line.txt", "total 1\n" + "z".repeat(1_200_000) + "\ntotal 2\n");

        // one regex with a literal to prefilter on, one without
        for (String regex : new String[] {"total [0-9]", "^[a-z]+ [0-9]"}) {
            List<Hit> hits = search(regex, true, true, FileSearch.UNLIMITED);
            assertEquals(1, hits.size(), regex);
            assertEquals(List.of(1, 3), lineNumbers(hits.get(0)), regex);
        }
    }

    @Test
    void aRegexMatchPastTheLineCapOfACandidateLineIsFound() throws Exception {
        Fixtures.file(root, "long-line.txt", "total 1\n" + "z".repeat(70_000) + "total 2\n" + "tail\n");

        List<Hit> hits = search("total [0-9]", true, true, FileSearch.UNLIMITED);
        assertEquals(1, hits.size());
        assertEquals(List.of(1, 2), lineNumbers(hits.get(0)));
    }

    @Test
    void accentedTextIsFoundInUtf8ByCaseFormAndTheLineAndSnippetAreReported() throws Exception {
        // "\u00e1rv\u00edzt\u0171r\u0151": the capital forms are other bytes of the same length
        String lower = "\u00e1rv\u00edzt\u0171r\u0151 t\u00fck\u00f6rf\u00far\u00f3g\u00e9p";
        Fixtures.file(root, "hu.txt", "first line\r\nAz " + lower + " j\u00f3\r\n");
        Fixtures.file(root, "plain.txt", "arvizturo tukorfurogep");

        last = new FileSearch(new Query(root, "*", false, lower.substring(0, 9).toUpperCase(), false, FileSearch.UNLIMITED));
        last.run();
        Hit hit = last.poll();
        assertNotNull(hit);
        assertEquals("hu.txt", hit.name());
        assertEquals(2, hit.line());
        assertTrue(hit.snippet().startsWith("Az " + lower), hit.snippet());
        assertEquals(null, last.poll());

        assertEquals(List.of(), find("*", false, lower.substring(0, 9).toUpperCase(), true, FileSearch.UNLIMITED));
        assertEquals(List.of("hu.txt"), find("*", false, lower.substring(0, 9), true, FileSearch.UNLIMITED));
    }

    @Test
    void archivesAreSearchedOnlyWhenAsked() throws Exception {
        Path archive = zip("pack.zip", "readme.txt", "hello", "dir/notes.txt", "needle inside", "dir/skip.bin", "x");
        Fixtures.file(root, "plain.txt", "x");

        assertEquals(List.of("plain.txt"), find("*.txt"));
        List<String> inside = find("*.txt", true, "", false, FileSearch.UNLIMITED);
        assertEquals(3, inside.size(), inside.toString());
        assertTrue(inside.contains("plain.txt"));
        assertTrue(inside.contains("pack.zip/readme.txt"), inside.toString());
        assertTrue(inside.contains("pack.zip/dir/notes.txt"), inside.toString());

        assertEquals(List.of("pack.zip/dir/notes.txt"), find("*", true, "needle", false, FileSearch.UNLIMITED));
        assertEquals(List.of(), find("*", false, "needle", false, FileSearch.UNLIMITED));

        last = new FileSearch(new Query(root, "notes.txt", true, "", false, FileSearch.UNLIMITED));
        last.run();
        Hit hit = last.poll();
        assertNotNull(hit);
        assertEquals(archive.toString(), hit.archive());
        assertEquals("/dir", hit.folder());
        assertEquals("notes.txt", hit.name());
        assertEquals(13, hit.size());
        assertEquals(archive + "!/dir/notes.txt", hit.path());
    }

    @Test
    void aBrokenArchiveIsCountedNotFatal() throws Exception {
        Files.writeString(root.resolve("fake.zip"), "this is not a zip");
        Fixtures.file(root, "a.txt", "x");

        assertEquals(List.of("a.txt"), find("*.txt", true, "", false, FileSearch.UNLIMITED));
        assertEquals(1, last.unreadable());
    }

    @Test
    void cancellingStopsTheSearch() throws Exception {
        for (int i = 0; i < 50; i++) {
            Fixtures.file(root, "d" + i + "/f.txt", "x");
        }
        FileSearch search = new FileSearch(new Query(root, "*.txt", false, "", false, FileSearch.UNLIMITED));
        search.cancel();
        search.run();
        assertTrue(search.isDone());
        assertEquals(0, search.hitCount());
    }

    @Test
    void aMissingRootIsAnError() {
        FileSearch search = new FileSearch(new Query(root.resolve("nope"), "*", false, "", false, FileSearch.UNLIMITED));
        search.run();
        assertTrue(search.isDone());
        assertNotNull(search.error());
    }
}
