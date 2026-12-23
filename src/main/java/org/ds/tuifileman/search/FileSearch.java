package org.ds.tuifileman.search;

import org.ds.tuifileman.config.FallbackEncoding;
import org.ds.tuifileman.fs.Archives;
import org.ds.tuifileman.fs.Entries;
import org.ds.tuifileman.fs.Glob;
import org.ds.tuifileman.fs.Parallel;
import org.ds.tuifileman.ignore.IgnoreMatcher;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.SequenceInputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.RecursiveAction;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds files by name (several wildcard patterns at once), optionally by the text they contain, optionally
 * inside zip-like archives and with a limit on the folder depth. One task per folder runs on a work stealing
 * pool, like the delete and compare scans, so a cold SSD tree is read with many threads at once.
 *
 * <p>{@link #run} blocks until the search is over; the UI thread polls {@link #poll}, the counters and
 * {@link #isDone} meanwhile and stops it with {@link #cancel}. Links and junctions are never entered. Hits
 * arrive in no particular order.
 */
public final class FileSearch {
    /** {@link Query#maxDepth} for "no limit". */
    public static final int UNLIMITED = Integer.MAX_VALUE;
    /** The file manager stops here: a list of millions of hits is of no use and would exhaust the memory. */
    public static final int MAX_HITS = 100_000;
    /** Hits in path order (ignoring case), the order both the file manager and the command line list them in. */
    public static final java.util.Comparator<Hit> BY_PATH =
            java.util.Comparator.comparing(Hit::path, String.CASE_INSENSITIVE_ORDER).thenComparing(Hit::path);

    private static final int UNREADABLE_SAMPLES = 50;
    private static final Set<String> ARCHIVE_EXTENSIONS =
            Set.of("zip", "jar", "war", "ear", "apk", "aar", "whl", "nupkg", "vsix");
    private static final int SNIFF = 8192;
    private static final int CHUNK = 16 * 1024;
    private static final int QUICK_CHUNK = 64 * 1024;
    private static final int BYTE_CHUNK = 1 << 20;
    /** Files from this size on are searched by a task of their own. */
    private static final long FORK_BYTES = 1L << 20;
    /** A longer line is searched in pieces (overlapping by the length of the text, so no match is lost). */
    private static final int LINE_CAP = 64 * 1024;
    private static final int SNIPPET_BEFORE = 40;
    private static final int SNIPPET_AFTER = 160;
    /** Bytes kept before a match start and after a match end so a snippet never needs a second read. */
    private static final int CONTEXT_BEFORE = 512;
    private static final int CONTEXT_AFTER = 1024;
    private static final VarHandle LONG_LE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final long NL_MASK = 0x0A0A0A0A0A0A0A0AL;
    private static final long BIT7_MASK = 0x7F7F7F7F7F7F7F7FL;
    private static final long HIGH_BITS = 0x8080808080808080L;

    /**
     * What to look for.
     *
     * @param root folder to search, or an archive file or a folder inside an archive (hits are then reported like
     *     those of {@code inArchives}); an archive found below a folder is searched only with {@code inArchives}.
     *     Any other file, on disk or inside an archive, is searched alone (the name patterns still apply, the
     *     exclusions, ignore rules and depth do not)
     * @param names wildcard patterns separated by a comma or semicolon; a pattern without {@code *} or
     *     {@code ?} matches names that contain it; empty matches every name
     * @param inArchives also look into zip-like archives (an archive counts as a folder)
     * @param text only files that contain this text (empty: names only); a text search skips folders
     * @param matchCase whether {@code text} is case sensitive (names never are)
     * @param regex {@code text} is a regular expression, matched against one line at a time (so a match never
     *     spans lines); otherwise it is literal
     * @param allMatches report every matching line of a file, not only the first; {@code maxHits} then counts
     *     matching lines
     * @param maxDepth folder levels to look at: 1 is {@code root} only, {@link #UNLIMITED} everything below
     * @param maxHits the search stops after this many hits (which ones is undefined: the folders are read in
     *     parallel); {@link #UNLIMITED} for none
     * @param excluded tells whether an entry is left out, from its path below {@code root} with slashes; a folder
     *     it excludes is not entered
     * @param ignore {@code .gitignore}-style rules of the real folders; {@link IgnoreMatcher#NONE} for none
     */
    public record Query(Path root, String names, boolean inArchives, String text, boolean matchCase, boolean regex,
                        boolean allMatches, int maxDepth, int maxHits, Predicate<String> excluded,
                        IgnoreMatcher ignore) {
        /** A query with the {@link #MAX_HITS} limit of the file manager. */
        public Query(Path root, String names, boolean inArchives, String text, boolean matchCase, int maxDepth) {
            this(root, names, inArchives, text, matchCase, maxDepth, MAX_HITS);
        }

        /** A literal, first-match query that leaves nothing out. */
        public Query(Path root, String names, boolean inArchives, String text, boolean matchCase, int maxDepth,
                     int maxHits) {
            this(root, names, inArchives, text, matchCase, false, false, maxDepth, maxHits, relative -> false,
                    IgnoreMatcher.NONE);
        }
    }

    /**
     * One match. For a plain file {@code archive} is null and {@code folder} the real folder; inside an archive
     * {@code archive} is the archive file and {@code folder} the folder in it.
     *
     * @param matches the matching lines in file order: the first one, or all with {@link Query#allMatches};
     *     empty when only the name was searched
     */
    public record Hit(String archive, String folder, String name, boolean directory, long size, long modified,
                      List<Match> matches) {
        /** "C:\data\a.txt", or "C:\data\a.zip!/dir/b.txt" inside an archive. */
        public String path() {
            if (archive == null) {
                return folder.endsWith(java.io.File.separator) ? folder + name : folder + java.io.File.separator + name;
            }
            return archive + "!" + (folder.endsWith("/") ? folder : folder + "/") + name;
        }

        /** Line number of the first match of the text, 0 when only the name was searched. */
        public int line() {
            return matches.isEmpty() ? 0 : matches.get(0).line();
        }

        /** The first matching line around the match, empty when only the name was searched. */
        public String snippet() {
            return matches.isEmpty() ? "" : matches.get(0).snippet();
        }
    }

    /** A matching line: its number (from 1) and the line around the (first) match on it. */
    public record Match(int line, String snippet) { }

    private final Query query;
    private final Predicate<String> nameFilter;
    private final Pattern textPattern;
    /** Null when there is no text or the quick pass cannot stand in for the pattern. */
    private final QuickText quickText;
    /** Null unless the text is a single line of BMP characters: then it can be searched as bytes, see {@link ByteQuick}. */
    private final ByteQuick byteQuick;
    /** Null unless {@link #byteQuick} is set and the text is not ASCII: its bytes in the {@link #fallback} charset. */
    private final ByteQuick fallbackQuick;
    /** The single-byte charset of the bytes that are not UTF-8 ({@link FallbackEncoding}). */
    private final Charset fallback;
    /** The characters of the bytes 0x80..0xFF in {@link #fallback}, for {@link LenientUtf8Reader}. */
    private final char[] fallbackHigh;
    private final Queue<Hit> hits = new ConcurrentLinkedQueue<>();
    private final AtomicLong examined = new AtomicLong();
    private final AtomicInteger found = new AtomicInteger();
    private final AtomicInteger files = new AtomicInteger();
    /** {@link #found} counts matching lines, reserved while a file is read, not files. */
    private final boolean countsLines;
    private final AtomicInteger unreadable = new AtomicInteger();
    private final Queue<String[]> unreadableSamples = new ConcurrentLinkedQueue<>();
    private volatile boolean cancelled;
    private volatile boolean truncated;
    private volatile boolean done;
    private volatile String current = "";
    private volatile String error;

    public FileSearch(Query query) {
        this.query = query;
        this.nameFilter = nameFilter(query.names());
        int caseFlags = query.matchCase() ? 0 : Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
        String regexText = query.regex() ? RegexLiteral.stripWildcards(query.text()) : query.text();
        this.textPattern = query.text().isEmpty() ? null
                : Pattern.compile(regexText, query.regex() ? caseFlags : caseFlags | Pattern.LITERAL);
        this.countsLines = query.allMatches() && textPattern != null;
        // both quick passes look for literal text (for regexes, required literal(s) extracted safely);
        // characters outside the basic plane are matched as one by the regular expression, not by the quick pass
        List<String> quickLiterals;
        boolean quickMatchCase;
        if (query.text().isEmpty()) {
            quickLiterals = List.of();
            quickMatchCase = query.matchCase();
        } else if (query.regex()) {
            RegexLiteral.Plan plan = RegexLiteral.plan(regexText);
            quickLiterals = plan == null ? List.of() : plan.literals();
            quickMatchCase = query.matchCase() && (plan == null || !plan.ignoreCase());
        } else {
            quickLiterals = List.of(query.text());
            quickMatchCase = query.matchCase();
        }
        this.quickText = quickLiterals.size() == 1
                && quickLiterals.get(0).chars().noneMatch(c -> Character.isSurrogate((char) c))
                ? new QuickText(quickLiterals.get(0), quickMatchCase) : null;
        this.fallback = FallbackEncoding.get();
        this.fallbackHigh = LenientUtf8Reader.table(fallback);
        // a file read as UTF-8 may have bytes of the fallback charset mixed in: one scan looks for all forms.
        // For regex prefiltering, a literal with 2+ non-ASCII chars could match a mixed UTF-8/fallback sequence
        // within the literal itself, so narrow it to its longest ASCII run (>= 2) or skip the UTF-8 byte scan.
        List<String> utf8Literals = query.regex() ? safeForLenientUtf8(quickLiterals) : quickLiterals;
        this.byteQuick = utf8Literals.isEmpty() ? null
                : ByteQuick.of(utf8Literals, quickMatchCase, StandardCharsets.UTF_8, fallback);
        this.fallbackQuick = quickLiterals.isEmpty() || (byteQuick != null && byteQuick.ascii) ? null
                : ByteQuick.of(quickLiterals, quickMatchCase, fallback);
    }

    /**
     * Makes regex prefilter literals sound for {@link LenientUtf8Reader}, which can decode one character as UTF-8
     * and a neighbouring character as a fallback byte within the same literal. Any literal with at most one non-ASCII
     * character is covered by whole-literal UTF-8/fallback forms; one with two or more is narrowed to its longest
     * ASCII run (length &gt;= 2), or the UTF-8 byte scan is skipped altogether when no such run exists.
     */
    private static List<String> safeForLenientUtf8(List<String> literals) {
        if (literals.isEmpty()) {
            return literals;
        }
        List<String> out = null;
        for (int idx = 0; idx < literals.size(); idx++) {
            String lit = literals.get(idx);
            int nonAscii = 0;
            for (int i = 0; i < lit.length(); i++) {
                if (lit.charAt(i) >= 128) {
                    nonAscii++;
                }
            }
            if (nonAscii < 2) {
                if (out != null) {
                    out.add(lit);
                }
                continue;
            }
            String asciiRun = longestAsciiRun(lit);
            if (asciiRun == null) {
                return List.of();
            }
            if (out == null) {
                out = new ArrayList<>(literals.size());
                for (int j = 0; j < idx; j++) {
                    out.add(literals.get(j));
                }
            }
            out.add(asciiRun);
        }
        return out == null ? literals : out;
    }

    private static String longestAsciiRun(String s) {
        int bestStart = -1;
        int bestLen = 0;
        int runStart = -1;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) < 128) {
                if (runStart < 0) {
                    runStart = i;
                }
                int len = i - runStart + 1;
                if (len > bestLen) {
                    bestLen = len;
                    bestStart = runStart;
                }
            } else {
                runStart = -1;
            }
        }
        return bestLen >= 2 ? s.substring(bestStart, bestStart + bestLen) : null;
    }

    /** Whether a file name matches any of the patterns of the list; see {@link Query#names}. */
    public static Predicate<String> nameFilter(String names) {
        List<Glob.Compiled> patterns = new ArrayList<>();
        for (String glob : Glob.split(names)) {
            patterns.add(Glob.compile(Glob.has(glob) ? glob : "*" + glob + "*", true));
        }
        if (patterns.isEmpty()) {
            return name -> true;
        }
        return name -> {
            for (Glob.Compiled pattern : patterns) {
                if (pattern.matches(name)) {
                    return true;
                }
            }
            return false;
        };
    }

    // ---- control and progress (any thread) ----

    public void cancel() {
        cancelled = true;
    }

    public boolean isDone() {
        return done;
    }

    /** The next hit not handed out yet, or null. */
    public Hit poll() {
        return hits.poll();
    }

    /** Files, folders and archive entries looked at so far. */
    public long examined() {
        return examined.get();
    }

    /** Hits so far; with {@link Query#allMatches} and a text, matching lines. */
    public int hitCount() {
        return found.get();
    }

    /** Files (and folders) reported so far. */
    public int fileCount() {
        return files.get();
    }

    /** Folders and archives that could not be read. */
    public int unreadable() {
        return unreadable.get();
    }

    /** The first {@value #UNREADABLE_SAMPLES} of them as {path, reason}. */
    public List<String[]> unreadableSamples() {
        return List.copyOf(unreadableSamples);
    }

    private void unreadable(Path path, Exception failure) {
        if (unreadable.incrementAndGet() <= UNREADABLE_SAMPLES) {
            String reason = failure instanceof java.nio.file.AccessDeniedException ? "access denied"
                    : Entries.message(failure);
            unreadableSamples.add(new String[] {path.toString(), reason});
        }
    }

    /** True when the search stopped at its {@link Query#maxHits} hits. */
    public boolean truncated() {
        return truncated;
    }

    /** The folder being read (best effort). */
    public String current() {
        return current;
    }

    /** Why the search could not start, or null. */
    public String error() {
        return error;
    }

    public boolean isCancelled() {
        return cancelled;
    }

    // ---- the search ----

    /** Runs the whole search on the calling thread plus a pool of workers; returns when it is over. */
    public void run() {
        ForkJoinPool pool = null;
        Path opened = null;
        try {
            Path root = query.root();
            Path start;
            String archive;
            if (Files.isRegularFile(root)) {
                byte[] head;
                try (InputStream in = Files.newInputStream(root)) {
                    head = in.readNBytes(4);
                } catch (IOException e) {
                    unreadable(root, e);
                    return;
                }
                if (!isArchive(root, head)) {
                    searchFile(root);
                    return;
                }
                try {
                    opened = Archives.open(root);
                } catch (IOException | RuntimeException e) {
                    error = "Not a folder or a readable archive: " + root;
                    return;
                }
                start = opened;
                archive = Archives.display(root);
            } else if (Archives.isVirtual(root) && Files.isDirectory(root)) {
                start = root;
                archive = Archives.display(Archives.origin(root));
            } else if (Files.isDirectory(root)) {
                start = root;
                archive = null;
            } else {
                error = "Not a folder: " + root;
                return;
            }
            pool = new ForkJoinPool(Parallel.threads(start));
            pool.invoke(new FolderTask(start, archive, 1, "", archive == null ? query.ignore() : IgnoreMatcher.NONE));
        } catch (RuntimeException e) {
            error = Entries.message(e);
        } finally {
            if (pool != null) {
                pool.shutdown();
            }
            if (opened != null) {
                Archives.release(opened);
            }
            done = true;
        }
    }

    private final class FolderTask extends RecursiveAction {
        private final Path folder;
        private final String archive;
        private final int depth;
        /** This folder below the search root, with slashes; empty for the root. */
        private final String relative;
        private final IgnoreMatcher ignore;

        FolderTask(Path folder, String archive, int depth, String relative, IgnoreMatcher ignore) {
            this.folder = folder;
            this.archive = archive;
            this.depth = depth;
            this.relative = relative;
            this.ignore = ignore;
        }

        @Override
        protected void compute() {
            if (cancelled) {
                return;
            }
            current = archive == null ? folder.toString() : archive + "!" + folder;
            String folderText = folder.toString();
            List<ForkJoinTask<Void>> subs = new ArrayList<>();
            Entries.list(folder, new Entries.Handler() {
                @Override
                public void entry(Path path, BasicFileAttributes attrs) {
                    if (cancelled) {
                        return;
                    }
                    examined.incrementAndGet();
                    String name = String.valueOf(path.getFileName());
                    if (ignore.ignored(name, attrs.isDirectory())) {
                        return;
                    }
                    String entryPath = relative.isEmpty() ? name : relative + "/" + name;
                    if (query.excluded().test(entryPath)) {
                        return;
                    }
                    boolean nameMatches = nameFilter.test(name);
                    if (Entries.isPlainDirectory(path, attrs)) {
                        if (nameMatches && textPattern == null) {
                            report(new Hit(archive, folderText, name, true, 0, attrs.lastModifiedTime().toMillis(), List.of()));
                        }
                        if (depth < query.maxDepth()) {
                            subs.add(new FolderTask(path, archive, depth + 1, entryPath, ignore.enter(name, path, path)).fork());
                        }
                        return;
                    }
                    if (nameMatches) {
                        fileMatched(path, attrs, archive, folderText, name, subs);
                    }
                    if (query.inArchives() && archive == null && attrs.isRegularFile() && depth < query.maxDepth()
                            && isArchiveName(name)) {
                        subs.add(new ArchiveTask(path, depth + 1).fork());
                    }
                }

                @Override
                public void failed(Path path, java.io.IOException failure) {
                    unreadable(path, failure);
                }
            });
            for (ForkJoinTask<Void> sub : subs) {
                sub.join();
            }
        }
    }

    /** A single file as the root: searched whatever {@code -x}, the ignore rules and the depth say. */
    private void searchFile(Path file) {
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(file, BasicFileAttributes.class);
        } catch (IOException e) {
            unreadable(file, e);
            return;
        }
        examined.incrementAndGet();
        current = file.toString();
        String name = String.valueOf(file.getFileName());
        if (!nameFilter.test(name)) {
            return;
        }
        String archive = Archives.isVirtual(file) ? Archives.display(Archives.origin(file)) : null;
        Path parent = file.getParent();
        fileMatched(file, attrs, archive, parent == null ? "" : parent.toString(), name, null);
    }

    /**
     * A file whose name matches: reported, or with a text searched. {@code subs} takes the search of a big file as a
     * task of its own; null searches it at once.
     */
    private void fileMatched(Path path, BasicFileAttributes attrs, String archive, String folderText, String name,
                             List<ForkJoinTask<Void>> subs) {
        long modified = attrs.lastModifiedTime().toMillis();
        if (textPattern == null) {
            report(new Hit(archive, folderText, name, false, attrs.size(), modified, List.of()));
        } else if (attrs.isRegularFile() && attrs.size() > 0) {
            Runnable read = () -> {
                if (cancelled) {
                    return; // queued before the search was stopped
                }
                List<Match> matches = findText(path);
                if (!matches.isEmpty()) {
                    report(new Hit(archive, folderText, name, false, attrs.size(), modified, matches));
                }
            };
            if (subs != null && archive == null && attrs.size() >= FORK_BYTES) {
                // a big file is read while the other threads go on with the folders, not in the middle of this listing
                subs.add(ForkJoinTask.adapt(read, (Void) null).fork());
            } else {
                read.run();
            }
        }
    }

    /** An archive file is searched like a folder whose entries are one level deeper. */
    private final class ArchiveTask extends RecursiveAction {
        private final Path file;
        private final int depth;

        ArchiveTask(Path file, int depth) {
            this.file = file;
            this.depth = depth;
        }

        @Override
        protected void compute() {
            if (cancelled) {
                return;
            }
            Path root;
            try {
                root = Archives.open(file);
            } catch (IOException | RuntimeException e) {
                unreadable(file, e);
                return;
            }
            try {
                new FolderTask(root, file.toString(), depth, "", IgnoreMatcher.NONE).invoke();
            } finally {
                Archives.release(root);
            }
        }
    }

    private void report(Hit hit) {
        if (!countsLines && !reserve()) {
            return;
        }
        files.incrementAndGet();
        hits.add(hit);
    }

    /** Counts one hit; false (and the search stops) when that would pass {@link Query#maxHits}. */
    private boolean reserve() {
        if (found.incrementAndGet() > query.maxHits()) {
            found.decrementAndGet();
            truncated = true;
            cancelled = true;
            return false;
        }
        return true;
    }

    private static boolean isArchiveName(String name) {
        int dot = name.lastIndexOf('.');
        return dot >= 0 && ARCHIVE_EXTENSIONS.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /** A zip-like archive by its name or by its first bytes (a docx, an odt, a renamed jar ...). */
    private static boolean isArchive(Path file, byte[] head) {
        return isArchiveName(String.valueOf(file.getFileName()))
                || head.length == 4 && head[0] == 'P' && head[1] == 'K'
                && (head[2] == 3 && head[3] == 4 || head[2] == 5 && head[3] == 6);
    }

    // ---- text search ----

    /** The matching lines (see {@link Query#allMatches}); empty for none and for binary or unreadable files. */
    private List<Match> findText(Path file) {
        Charset charset;
        try (InputStream in = Files.newInputStream(file)) {
            byte[] head = in.readNBytes(SNIFF);
            charset = textCharset(head);
            if (charset == null) {
                return List.of();
            }
            // Most files do not contain the text at all, and a pass that only asks "is it there" is far faster than
            // the line by line pass below, which is only needed for the line number and the snippet.
            ByteQuick scan = charset == StandardCharsets.UTF_16 ? null
                    : charset == StandardCharsets.UTF_8 ? byteQuick
                    : byteQuick != null && byteQuick.ascii ? byteQuick : fallbackQuick;
            if (scan != null) {
                if (query.regex()) {
                    return regexByteMatches(head, in, scan, charset);
                }
                if (query.allMatches()) {
                    return allByteMatches(head, in, scan, charset);
                }
                long at = scan.indexOf(new SequenceInputStream(new ByteArrayInputStream(head), in), this);
                if (at < 0) {
                    return List.of();
                }
                Match hit = lineAt(file, at, charset);
                if (hit != null) {
                    return List.of(hit);
                }
            } else if (quickText != null) {
                // the quick pass reads the stream to its end: the line pass below starts over on a fresh one
                if (!mayContain(textReader(new SequenceInputStream(new ByteArrayInputStream(head), in), charset))) {
                    return List.of();
                }
            } else if (charset != StandardCharsets.UTF_16) {
                return fastByteLines(head, in, charset);
            }
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
        if (cancelled) {
            return List.of();
        }
        try (Reader reader = textReader(Files.newInputStream(file), charset)) {
            return matchingLines(reader);
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
    }

    /**
     * Single-pass byte-level scan for {@link Query#allMatches}: streams the file once in 1 MiB blocks with
     * {@link ByteQuick}, counts newlines with SWAR between hits, and decodes only a narrow window around each hit.
     */
    private List<Match> allByteMatches(byte[] head, InputStream in, ByteQuick scan, Charset charset)
            throws IOException {
        byte[] buf = ByteQuick.buffer();
        System.arraycopy(head, 0, buf, 0, head.length);
        int have = head.length;
        boolean eof = head.length < SNIFF;
        long bufStart = 0;
        int line = 1;
        int counted = 0;
        int lastMatchedLine = 0;
        int scanFrom = scan.shortest - 1;
        int keepBefore = (scan.longest - 1) + CONTEXT_BEFORE;
        Matcher matcher = textPattern.matcher("");
        StringBuilder lineBuf = new StringBuilder();
        List<Match> matches = new ArrayList<>();
        while (!cancelled) {
            while (!eof && have < BYTE_CHUNK) {
                int n = in.read(buf, have, buf.length - have);
                if (n < 0) {
                    eof = true;
                } else {
                    have += n;
                }
            }
            if (cancelled) {
                break;
            }
            int scanEnd = eof ? have : have - CONTEXT_AFTER;
            while (scanFrom < scanEnd && !cancelled) {
                long found = scan.find(buf, scanFrom, scanEnd);
                if (found < 0) {
                    break;
                }
                int at = (int) (found >>> 32);
                int end = (int) found;
                if (at > counted) {
                    line += countNewlines(buf, counted, at);
                    counted = at;
                }
                if (line == lastMatchedLine) {
                    int nl = findNewline(buf, end + 1, have);
                    if (nl >= 0) {
                        line++;
                        counted = nl + 1;
                        scanFrom = nl + 1 + (scan.shortest - 1);
                    } else {
                        counted = have;
                        scanFrom = have;
                        break;
                    }
                    continue;
                }
                // Find line boundaries within the context window around [at..end].
                int minStart = Math.max(0, at - CONTEXT_BEFORE);
                int winStart = minStart;
                boolean truncatedStart = !(bufStart == 0 && minStart == 0);
                for (int p = at - 1; p >= minStart; p--) {
                    if (buf[p] == '\n') {
                        winStart = p + 1;
                        truncatedStart = false;
                        break;
                    }
                }
                if (truncatedStart && charset == StandardCharsets.UTF_8) {
                    int limit = Math.min(at, winStart + 3);
                    while (winStart < limit && (buf[winStart] & 0xC0) == 0x80) {
                        winStart++;
                    }
                }
                int maxEnd = Math.min(have, end + 1 + CONTEXT_AFTER);
                int eolPos = findNewline(buf, end + 1, maxEnd);
                int winEnd = eolPos >= 0 ? eolPos : maxEnd;
                if (eolPos >= 0 && winEnd > winStart && buf[winEnd - 1] == '\r') {
                    winEnd--;
                } else if (eolPos < 0 && winEnd > end + 1 && charset == StandardCharsets.UTF_8) {
                    // Do not cut a multi-byte UTF-8 sequence at the end of a truncated window.
                    int back = Math.min(3, winEnd - (end + 1));
                    for (int k = 1; k <= back; k++) {
                        int b = buf[winEnd - k] & 0xFF;
                        if ((b & 0xC0) != 0x80) {
                            int expected = (b & 0xE0) == 0xC0 ? 2 : (b & 0xF0) == 0xE0 ? 3 : (b & 0xF8) == 0xF0 ? 4 : 1;
                            if (expected > k) {
                                winEnd -= k;
                            }
                            break;
                        }
                    }
                }
                String decoded = charset == StandardCharsets.UTF_8
                        ? LenientUtf8Reader.decode(buf, winStart, winEnd - winStart, fallbackHigh)
                        : new String(buf, winStart, winEnd - winStart, charset);
                lineBuf.setLength(0);
                lineBuf.append(decoded);
                Match match = matchLine(matcher, lineBuf, line);
                if (match != null) {
                    if (!reserve()) {
                        return matches;
                    }
                    matches.add(match);
                    lastMatchedLine = line;
                    int nl = eolPos >= 0 ? eolPos : findNewline(buf, maxEnd, have);
                    if (nl >= 0) {
                        line++;
                        counted = nl + 1;
                        scanFrom = nl + 1 + (scan.shortest - 1);
                    } else {
                        counted = have;
                        scanFrom = have;
                        break;
                    }
                } else {
                    scanFrom = end + 1;
                }
            }
            if (eof) {
                break;
            }
            int drop = Math.max(0, scanEnd - keepBefore);
            if (drop > counted) {
                line += countNewlines(buf, counted, drop);
                counted = drop;
            }
            int keep = have - drop;
            System.arraycopy(buf, drop, buf, 0, keep);
            bufStart += drop;
            have = keep;
            counted -= drop;
            scanFrom = Math.max(Math.max(scanFrom, scanEnd) - drop, scan.shortest - 1);
        }
        return matches;
    }

    /**
     * Hands a file over to the line pass from the start of line {@code number}: the first bytes of that line and of
     * the rest of the file are {@code buf[from..to)}, the remainder is still in {@code in}. {@code matches} holds
     * those of the lines before it.
     */
    private List<Match> continueWithLines(byte[] buf, int from, int to, InputStream in, Charset charset,
                                          int number, List<Match> matches) throws IOException {
        InputStream rest = new SequenceInputStream(new ByteArrayInputStream(buf, from, to - from), in);
        try (Reader reader = textReader(rest, charset)) {
            return matchingLines(reader, number, matches);
        }
    }

    /**
     * Single-pass byte-level prefiltered scan for {@code --regex} queries that have a required literal substring.
     * Only lines containing a literal hit are decoded in full and verified with {@link #textPattern}. A candidate
     * line of {@link #LINE_CAP} bytes or more, and a line longer than the buffer, are matched in pieces by the line
     * pass ({@link #matchingLines}), which goes on from the start of that line.
     */
    private List<Match> regexByteMatches(byte[] head, InputStream in, ByteQuick scan, Charset charset)
            throws IOException {
        byte[] buf = ByteQuick.buffer();
        System.arraycopy(head, 0, buf, 0, head.length);
        int have = head.length;
        boolean eof = head.length < SNIFF;
        int line = 1;
        int counted = 0;
        int lastCheckedLine = 0;
        int scanFrom = scan.shortest - 1;
        Matcher matcher = textPattern.matcher("");
        StringBuilder lineBuf = new StringBuilder();
        List<Match> matches = new ArrayList<>();
        while (!cancelled) {
            while (!eof && have < BYTE_CHUNK) {
                int n = in.read(buf, have, buf.length - have);
                if (n < 0) {
                    eof = true;
                } else {
                    have += n;
                }
            }
            if (cancelled) {
                break;
            }
            // Keep the last incomplete line in the buffer until we see its '\n' (or EOF) so regex sees whole lines.
            int scanEnd;
            if (eof) {
                scanEnd = have;
            } else {
                int lastNl = lastNewline(buf, 0, have);
                if (lastNl < 0) {
                    // a single line is longer than the 1 MiB buffer: the line pass goes on from its start
                    return continueWithLines(buf, 0, have, in, charset, line, matches);
                }
                scanEnd = lastNl + 1;
            }
            while (scanFrom < scanEnd && !cancelled) {
                long found = scan.find(buf, scanFrom, scanEnd);
                if (found < 0) {
                    break;
                }
                int at = (int) (found >>> 32);
                int end = (int) found;
                if (at > counted) {
                    line += countNewlines(buf, counted, at);
                    counted = at;
                }
                int nl = findNewline(buf, end + 1, scanEnd);
                int lineEnd = nl >= 0 ? nl : scanEnd;
                if (line != lastCheckedLine) {
                    lastCheckedLine = line;
                    int lineStart = lastNewline(buf, 0, at) + 1;
                    int contentEnd = nl >= 0 && lineEnd > lineStart && buf[lineEnd - 1] == '\r' ? lineEnd - 1 : lineEnd;
                    if (contentEnd - lineStart >= LINE_CAP) {
                        // a line this long is matched in pieces: the line pass goes on from its start
                        return continueWithLines(buf, lineStart, have, in, charset, line, matches);
                    }
                    decodeLineInto(buf, lineStart, contentEnd, charset, lineBuf);
                    Match match = matchLine(matcher, lineBuf, line);
                    if (match != null) {
                        if (!query.allMatches()) {
                            matches.add(match);
                            return matches;
                        }
                        if (!reserve()) {
                            return matches;
                        }
                        matches.add(match);
                    }
                }
                if (nl >= 0) {
                    line++;
                    counted = nl + 1;
                    scanFrom = nl + 1 + (scan.shortest - 1);
                } else {
                    counted = scanEnd;
                    scanFrom = scanEnd;
                    break;
                }
            }
            if (eof) {
                break;
            }
            if (scanEnd > counted) {
                line += countNewlines(buf, counted, scanEnd);
                counted = scanEnd;
            }
            int keep = have - scanEnd;
            if (keep > 0) {
                System.arraycopy(buf, scanEnd, buf, 0, keep);
            }
            have = keep;
            counted = 0;
            scanFrom = scan.shortest - 1;
        }
        return matches;
    }

    /**
     * Fast byte-buffered line scan for UTF-8 and single-byte fallback files when no literal prefilter applies (e.g.
     * pure regexes like {@code [0-9]{4}-[0-9]{2}}). Avoids per-char {@code LenientUtf8Reader} + {@code StringBuilder}
     * copying by slicing lines directly in a 1 MiB byte buffer with SWAR {@link #findNewline} and matching pure-ASCII
     * lines zero-copy via a {@link CharSequence} view over the byte buffer. A line of {@link #LINE_CAP} bytes or more,
     * and a line longer than the buffer, are matched in pieces by the line pass ({@link #matchingLines}), which goes
     * on from the start of that line.
     */
    private List<Match> fastByteLines(byte[] head, InputStream in, Charset charset) throws IOException {
        byte[] buf = ByteQuick.buffer();
        System.arraycopy(head, 0, buf, 0, head.length);
        int have = head.length;
        boolean eof = head.length < SNIFF;
        int line = 1;
        Matcher matcher = textPattern.matcher("");
        AsciiSlice asciiSlice = new AsciiSlice(buf);
        StringBuilder lineBuf = new StringBuilder();
        List<Match> matches = new ArrayList<>(1);
        while (!cancelled) {
            while (!eof && have < BYTE_CHUNK) {
                int n = in.read(buf, have, buf.length - have);
                if (n < 0) {
                    eof = true;
                } else {
                    have += n;
                }
            }
            if (cancelled) {
                break;
            }
            int pos = 0;
            while (pos < have && !cancelled) {
                int nl = findNewline(buf, pos, have);
                if (nl < 0) {
                    if (!eof) {
                        if (pos == 0) {
                            // a line longer than the buffer: the line pass goes on from its start
                            return continueWithLines(buf, 0, have, in, charset, line, matches);
                        }
                        break;
                    }
                    // Final line without trailing newline
                    int contentEnd = have;
                    if (contentEnd - pos >= LINE_CAP) {
                        return continueWithLines(buf, pos, have, in, charset, line, matches);
                    }
                    if (!matchByteLine(buf, pos, contentEnd, charset, matcher, asciiSlice, lineBuf, line, matches)) {
                        return matches;
                    }
                    pos = have;
                    break;
                }
                int contentEnd = nl > pos && buf[nl - 1] == '\r' ? nl - 1 : nl;
                if (contentEnd - pos >= LINE_CAP) {
                    return continueWithLines(buf, pos, have, in, charset, line, matches);
                }
                if (!matchByteLine(buf, pos, contentEnd, charset, matcher, asciiSlice, lineBuf, line, matches)) {
                    return matches;
                }
                line++;
                pos = nl + 1;
            }
            if (eof) {
                break;
            }
            int keep = have - pos;
            if (keep > 0) {
                System.arraycopy(buf, pos, buf, 0, keep);
            }
            have = keep;
        }
        return matches;
    }

    private boolean matchByteLine(byte[] buf, int start, int end, Charset charset, Matcher matcher,
                                  AsciiSlice asciiSlice, StringBuilder lineBuf, int line, List<Match> matches) {
        CharSequence seq;
        if (isAscii(buf, start, end)) {
            asciiSlice.set(start, end - start);
            seq = asciiSlice;
        } else {
            decodeLineInto(buf, start, end, charset, lineBuf);
            seq = lineBuf;
        }
        Match match = matchLine(matcher, seq, line);
        if (match == null) {
            return true;
        }
        if (!query.allMatches()) {
            matches.add(match);
            return false;
        }
        if (!reserve()) {
            return false;
        }
        matches.add(match);
        return true;
    }

    private void decodeLineInto(byte[] buf, int start, int end, Charset charset, StringBuilder out) {
        out.setLength(0);
        int len = end - start;
        if (len <= 0) {
            return;
        }
        if (isAscii(buf, start, end)) {
            out.ensureCapacity(len);
            for (int i = start; i < end; i++) {
                out.append((char) buf[i]);
            }
            return;
        }
        String decoded = charset == StandardCharsets.UTF_8
                ? LenientUtf8Reader.decode(buf, start, len, fallbackHigh)
                : new String(buf, start, len, charset);
        out.append(decoded);
    }

    /** True when every byte in {@code buf[from..to)} is 7-bit ASCII (high bit clear), checked 8 bytes at a time. */
    private static boolean isAscii(byte[] buf, int from, int to) {
        int i = from;
        int limit = to - 7;
        for (; i < limit; i += 8) {
            if (((long) LONG_LE.get(buf, i) & HIGH_BITS) != 0) {
                return false;
            }
        }
        for (; i < to; i++) {
            if (buf[i] < 0) {
                return false;
            }
        }
        return true;
    }

    /** Index of the last {@code '\n'} in {@code buf[from..to)}, or {@code from - 1}. */
    private static int lastNewline(byte[] buf, int from, int to) {
        for (int i = to - 1; i >= from; i--) {
            if (buf[i] == '\n') {
                return i;
            }
        }
        return from - 1;
    }

    /** Reusable zero-allocation {@link CharSequence} view over a pure-ASCII slice of a {@code byte[]}. */
    private static final class AsciiSlice implements CharSequence {
        private final byte[] buf;
        private int off;
        private int len;

        AsciiSlice(byte[] buf) {
            this.buf = buf;
        }

        void set(int off, int len) {
            this.off = off;
            this.len = len;
        }

        @Override
        public int length() {
            return len;
        }

        @Override
        public char charAt(int index) {
            return (char) (buf[off + index] & 0xFF);
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new String(buf, off + start, end - start, StandardCharsets.ISO_8859_1);
        }

        @Override
        public String toString() {
            return new String(buf, off, len, StandardCharsets.ISO_8859_1);
        }
    }

    /** Counts {@code '\n'} bytes in {@code buf[from..to)} using 8-byte borrow-free SWAR. */
    private static int countNewlines(byte[] buf, int from, int to) {
        int count = 0;
        int i = from;
        int limit = to - 7;
        for (; i < limit; i += 8) {
            long x = (long) LONG_LE.get(buf, i) ^ NL_MASK;
            long eq = ~(((x & BIT7_MASK) + BIT7_MASK) | x) & HIGH_BITS;
            count += Long.bitCount(eq);
        }
        for (; i < to; i++) {
            if (buf[i] == '\n') {
                count++;
            }
        }
        return count;
    }

    /** Index of the first {@code '\n'} in {@code buf[from..to)}, or -1. */
    private static int findNewline(byte[] buf, int from, int to) {
        int i = from;
        int limit = to - 7;
        for (; i < limit; i += 8) {
            long x = (long) LONG_LE.get(buf, i) ^ NL_MASK;
            long eq = ~(((x & BIT7_MASK) + BIT7_MASK) | x) & HIGH_BITS;
            if (eq != 0) {
                return i + (Long.numberOfTrailingZeros(eq) >>> 3);
            }
        }
        for (; i < to; i++) {
            if (buf[i] == '\n') {
                return i;
            }
        }
        return -1;
    }

    /**
     * Line number and snippet of the line that holds the match at byte {@code at}, read without decoding the file
     * up to there; null when that line is too long to be treated as one (the line pass then does it its way).
     */
    private Match lineAt(Path file, long at, Charset charset) {
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(file)) {
            byte[] buf = ByteQuick.buffer();
            ByteBuffer wrapped = ByteBuffer.wrap(buf);
            long lineStart = 0;
            int line = 1;
            for (long position = 0; position < at; ) {
                if (cancelled) {
                    return null;
                }
                wrapped.clear().limit((int) Math.min(buf.length, at - position));
                int read = channel.read(wrapped, position);
                if (read <= 0) {
                    return null;
                }
                line += countNewlines(buf, 0, read);
                for (int i = read - 1; i >= 0; i--) {
                    if (buf[i] == '\n') {
                        lineStart = position + i + 1;
                        break;
                    }
                }
                position += read;
            }
            if (at - lineStart >= LINE_CAP) {
                return null;
            }
            int want = (int) Math.min(buf.length, at - lineStart + LINE_CAP);
            wrapped.clear().limit(want);
            int filled = 0;
            for (int read; wrapped.hasRemaining() && (read = channel.read(wrapped, lineStart + filled)) > 0; ) {
                filled += read;
            }
            int end = -1;
            for (int i = (int) (at - lineStart); i < filled; i++) {
                if (buf[i] == '\n') {
                    end = i;
                    break;
                }
            }
            if (end < 0) {
                if (filled >= LINE_CAP + (at - lineStart)) {
                    return null; // no end of line within the cap
                }
                end = filled; // last line of the file
            }
            if (end >= LINE_CAP) {
                return null;
            }
            StringBuilder text = new StringBuilder(charset == StandardCharsets.UTF_8
                    ? LenientUtf8Reader.decode(buf, end, fallbackHigh) : new String(buf, 0, end, charset));
            return matchLine(textPattern.matcher(""), text, line);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Search for the text in the bytes of the file: a Horspool scan that skips ahead by the length of the text and
     * never decodes, as fast as the disk cache can deliver. Every character of the text becomes the bytes of its
     * upper and lower case forms in a charset, so a form is a row of byte sets. A plain ASCII text is the same bytes in
     * UTF-8 and in the fallback charset; any other text can have a form per charset, all looked for in one pass (a set
     * Horspool that skips by the shortest form). A case form that is longer or shorter than the typed letter (the
     * Kelvin sign for k, the dotless i) or that the charset does not have is left out, which the regular expression of
     * the line pass would still match; a word that the quick pass lets through but the line pass rejects costs a full
     * read of that file, so the sets are kept exact for everything but such oddities.
     */
    private static final class ByteQuick {
        private static final ThreadLocal<byte[]> BUFFERS = ThreadLocal.withInitial(() -> new byte[BYTE_CHUNK + 8192]);
        private static final int MAX_BYTES = 2048;

        /** Every literal is ASCII: same bytes in UTF-8 and the fallback charset. */
        final boolean ascii;
        /** Non-ASCII forms: per (literal, charset) one byte set per byte; null when {@link #ascii} is true. */
        private final boolean[][][] patterns;
        /** Non-ASCII last-byte dispatch: indices into {@link #patterns}; null when {@link #ascii} is true. */
        private final int[][] nonAsciiByLast;
        /** Fast flat representation for a single ASCII literal. */
        private final byte[] asciiLower;
        private final byte[] asciiUpper;
        /** Fast flat representation for multiple ASCII literals (alternation prefilter). */
        private final byte[][] multiLower;
        private final byte[][] multiUpper;
        /** Last-byte dispatch for {@link #multiLower}/{@link #multiUpper}. */
        private final int[][] asciiByLast;
        final int shortest;
        final int longest;
        private final int[] shift = new int[256];

        private ByteQuick(List<String> literals, boolean matchCase, boolean ascii, Charset[] charsets) {
            this.ascii = ascii;
            if (ascii && literals.size() == 1) {
                String text = literals.get(0);
                int n = text.length();
                this.asciiLower = new byte[n];
                this.asciiUpper = new byte[n];
                fillAscii(text, matchCase, asciiLower, asciiUpper);
                this.multiLower = null;
                this.multiUpper = null;
                this.asciiByLast = null;
                this.patterns = null;
                this.nonAsciiByLast = null;
                this.shortest = n;
                this.longest = n;
                java.util.Arrays.fill(shift, n);
                for (int j = 0; j < n - 1; j++) {
                    int step = n - 1 - j;
                    int bl = asciiLower[j] & 0xFF;
                    int bh = asciiUpper[j] & 0xFF;
                    if (step < shift[bl]) {
                        shift[bl] = step;
                    }
                    if (step < shift[bh]) {
                        shift[bh] = step;
                    }
                }
            } else if (ascii) {
                int count = literals.size();
                this.asciiLower = null;
                this.asciiUpper = null;
                this.multiLower = new byte[count][];
                this.multiUpper = new byte[count][];
                this.patterns = null;
                this.nonAsciiByLast = null;
                int lo = Integer.MAX_VALUE;
                int hi = 0;
                int[] counts = new int[256];
                for (int p = 0; p < count; p++) {
                    String text = literals.get(p);
                    int n = text.length();
                    byte[] low = new byte[n];
                    byte[] high = new byte[n];
                    fillAscii(text, matchCase, low, high);
                    multiLower[p] = low;
                    multiUpper[p] = high;
                    lo = Math.min(lo, n);
                    hi = Math.max(hi, n);
                    int bl = low[n - 1] & 0xFF;
                    int bh = high[n - 1] & 0xFF;
                    counts[bl]++;
                    if (bh != bl) {
                        counts[bh]++;
                    }
                }
                this.asciiByLast = new int[256][];
                for (int b = 0; b < 256; b++) {
                    if (counts[b] > 0) {
                        asciiByLast[b] = new int[counts[b]];
                        counts[b] = 0;
                    }
                }
                for (int p = 0; p < count; p++) {
                    int last = multiLower[p].length - 1;
                    int bl = multiLower[p][last] & 0xFF;
                    int bh = multiUpper[p][last] & 0xFF;
                    asciiByLast[bl][counts[bl]++] = p;
                    if (bh != bl) {
                        asciiByLast[bh][counts[bh]++] = p;
                    }
                }
                this.shortest = lo;
                this.longest = hi;
                java.util.Arrays.fill(shift, lo);
                for (int p = 0; p < count; p++) {
                    byte[] low = multiLower[p];
                    byte[] high = multiUpper[p];
                    int offset = low.length - lo;
                    for (int j = 0; j < lo - 1; j++) {
                        int step = lo - 1 - j;
                        int bl = low[offset + j] & 0xFF;
                        int bh = high[offset + j] & 0xFF;
                        if (step < shift[bl]) {
                            shift[bl] = step;
                        }
                        if (step < shift[bh]) {
                            shift[bh] = step;
                        }
                    }
                }
            } else {
                this.asciiLower = null;
                this.asciiUpper = null;
                this.multiLower = null;
                this.multiUpper = null;
                this.asciiByLast = null;
                List<boolean[][]> built = new ArrayList<>(literals.size() * charsets.length);
                int lo = Integer.MAX_VALUE;
                int hi = 0;
                boolean[] widthMismatch = new boolean[1];
                for (Charset charset : charsets) {
                    java.util.Map<Character, boolean[][]> forms = forms(literals, matchCase, charset.newEncoder(),
                            widthMismatch);
                    if (widthMismatch[0]) {
                        this.patterns = null;
                        this.nonAsciiByLast = null;
                        this.shortest = 0;
                        this.longest = 0;
                        return;
                    }
                    for (String text : literals) {
                        List<boolean[]> rows = new ArrayList<>();
                        for (char c : text.toCharArray()) {
                            rows.addAll(java.util.Arrays.asList(forms.get(c)));
                        }
                        boolean[][] pat = rows.toArray(new boolean[0][]);
                        built.add(pat);
                        lo = Math.min(lo, pat.length);
                        hi = Math.max(hi, pat.length);
                    }
                }
                this.patterns = built.toArray(new boolean[0][][]);
                int[] counts = new int[256];
                for (boolean[][] pattern : patterns) {
                    boolean[] lastRow = pattern[pattern.length - 1];
                    for (int b = 0; b < 256; b++) {
                        if (lastRow[b]) {
                            counts[b]++;
                        }
                    }
                }
                this.nonAsciiByLast = new int[256][];
                for (int b = 0; b < 256; b++) {
                    if (counts[b] > 0) {
                        nonAsciiByLast[b] = new int[counts[b]];
                        counts[b] = 0;
                    }
                }
                for (int p = 0; p < patterns.length; p++) {
                    boolean[] lastRow = patterns[p][patterns[p].length - 1];
                    for (int b = 0; b < 256; b++) {
                        if (lastRow[b]) {
                            nonAsciiByLast[b][counts[b]++] = p;
                        }
                    }
                }
                this.shortest = lo;
                this.longest = hi;
                // a byte at the end of the window may be the j-th of the last `shortest` bytes of any form
                java.util.Arrays.fill(shift, lo);
                for (boolean[][] pattern : patterns) {
                    for (int j = 0; j < lo - 1; j++) {
                        boolean[] row = pattern[pattern.length - lo + j];
                        int step = lo - 1 - j;
                        for (int b = 0; b < 256; b++) {
                            if (row[b] && step < shift[b]) {
                                shift[b] = step;
                            }
                        }
                    }
                }
            }
        }

        private static void fillAscii(String text, boolean matchCase, byte[] lower, byte[] upper) {
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (!matchCase && ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z'))) {
                    lower[i] = (byte) (c | 0x20);
                    upper[i] = (byte) (c & ~0x20);
                } else {
                    lower[i] = (byte) c;
                    upper[i] = (byte) c;
                }
            }
        }

        /**
         * For every character of the text one byte set per byte of it in the charset: the bytes of its case forms
         * that are as long as the character. The case forms of all characters are collected in one pass over the
         * BMP. A character the charset does not have is one byte with an empty set (unless a case form fills it), so
         * the scan never matches: the text cannot be there in that charset.
         */
        private static java.util.Map<Character, boolean[][]> forms(List<String> literals, boolean matchCase,
                                                                   java.nio.charset.CharsetEncoder encoder,
                                                                   boolean[] widthMismatch) {
            java.util.Map<Character, boolean[][]> sets = new java.util.HashMap<>();
            java.util.Map<Character, List<boolean[][]>> byFold = new java.util.HashMap<>();
            java.util.Set<boolean[][]> nonAsciiSets = new java.util.HashSet<>();
            boolean[] wanted = new boolean[Character.MAX_VALUE + 1];
            for (String text : literals) {
                for (int i = 0; i < text.length(); i++) {
                    char c = text.charAt(i);
                    if (sets.containsKey(c)) {
                        continue;
                    }
                    byte[] bytes = encode(c, encoder);
                    boolean[][] set = new boolean[bytes == null ? 1 : bytes.length][256];
                    sets.put(c, set);
                    if (c >= 128) {
                        nonAsciiSets.add(set);
                    }
                    if (bytes == null && c >= 0x80 && c <= 0xFF && encoder.maxBytesPerChar() == 1.0f) {
                        // LenientUtf8Reader maps an unmapped fallback byte 0x80..0xFF to its own code point
                        set[0][c] = true;
                    } else {
                        addForm(set, c, encoder, false, widthMismatch);
                    }
                    if (!matchCase) {
                        char folded = QuickText.fold(c);
                        addForm(set, folded, encoder, c >= 128, widthMismatch);
                        byFold.computeIfAbsent(folded, f -> new ArrayList<>()).add(set);
                        wanted[folded] = true;
                    }
                }
            }
            if (!matchCase && !widthMismatch[0]) {
                for (int v = 0; v <= Character.MAX_VALUE; v++) {
                    char form = (char) v;
                    char folded = QuickText.fold(form);
                    if (wanted[folded]) {
                        for (boolean[][] set : byFold.get(folded)) {
                            addForm(set, form, encoder, nonAsciiSets.contains(set), widthMismatch);
                            if (widthMismatch[0]) {
                                return sets;
                            }
                        }
                    }
                }
            }
            return sets;
        }

        /** The bytes of {@code c} in the encoder's charset, or null when it does not have the character. */
        private static byte[] encode(char c, java.nio.charset.CharsetEncoder encoder) {
            if (Character.isSurrogate(c) || !encoder.canEncode(c)) {
                return null;
            }
            return String.valueOf(c).getBytes(encoder.charset());
        }

        /**
         * Adds the bytes of {@code form} when it is as long as the character of {@code set}; flags
         * {@code widthMismatch} when a non-ASCII literal character has an encodable case partner of another length
         * (e.g. Kelvin sign U+212A vs ASCII k).
         */
        private static void addForm(boolean[][] set, char form, java.nio.charset.CharsetEncoder encoder,
                                    boolean flagMismatch, boolean[] widthMismatch) {
            byte[] bytes = encode(form, encoder);
            if (bytes != null) {
                if (bytes.length == set.length) {
                    for (int k = 0; k < bytes.length; k++) {
                        set[k][bytes[k] & 0xFF] = true;
                    }
                } else if (flagMismatch) {
                    widthMismatch[0] = true;
                }
            }
        }

        /**
         * The literals in one form per charset (one form per literal for ASCII), or null when they cannot be searched
         * this way (empty, several lines, characters beyond the BMP, replacement char U+FFFD, cross-width non-ASCII
         * case forms, too long).
         */
        static ByteQuick of(List<String> literals, boolean matchCase, Charset... charsets) {
            if (literals.isEmpty()) {
                return null;
            }
            boolean allAscii = true;
            for (String text : literals) {
                if (text.isEmpty() || text.indexOf('\n') >= 0 || text.indexOf('\uFFFD') >= 0
                        || text.chars().anyMatch(c -> Character.isSurrogate((char) c))
                        || text.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
                    return null;
                }
                if (allAscii && !text.chars().allMatch(c -> c < 128)) {
                    allAscii = false;
                }
            }
            ByteQuick quick = new ByteQuick(literals, matchCase, allAscii, charsets);
            return quick.shortest == 0 ? null : quick;
        }

        static byte[] buffer() {
            return BUFFERS.get();
        }

        /** Offset of the first occurrence of any form in the stream, or -1 (also when the search is cancelled). */
        long indexOf(InputStream in, FileSearch search) throws IOException {
            byte[] buf = BUFFERS.get();
            int have = 0;
            int from = shortest - 1;
            long base = 0;
            while (true) {
                int read = in.read(buf, have, BYTE_CHUNK + longest - have);
                if (read < 0 || search.cancelled) {
                    return -1;
                }
                have += read;
                int at = indexIn(buf, from, have);
                if (at >= 0) {
                    return base + at;
                }
                // the kept bytes were looked at as match ends already: go on with the first new byte
                int keep = Math.min(have, longest - 1);
                System.arraycopy(buf, have - keep, buf, 0, keep);
                base += have - keep;
                have = keep;
                from = keep;
            }
        }

        /** Start of the first match ending at {@code from} or later, or -1. */
        private int indexIn(byte[] buf, int from, int length) {
            long found = find(buf, from, length);
            return found < 0 ? -1 : (int) (found >>> 32);
        }

        /**
         * First match ending at {@code from} or later, packed as {@code ((long) start << 32) | end} (inclusive end),
         * or -1.
         */
        long find(byte[] buf, int from, int length) {
            if (ascii) {
                return asciiLower != null ? findAscii(buf, from, length) : findAsciiMulti(buf, from, length);
            }
            boolean[][][] patterns = this.patterns;
            int[][] byLast = this.nonAsciiByLast;
            int[] shift = this.shift;
            for (int i = from; i < length; ) {
                int c = buf[i] & 0xFF;
                int[] bucket = byLast[c];
                if (bucket != null) {
                    for (int p : bucket) {
                        boolean[][] pattern = patterns[p];
                        int last = pattern.length - 1;
                        if (i >= last) {
                            int j = last - 1;
                            int k = i - 1;
                            while (j >= 0 && pattern[j][buf[k] & 0xFF]) {
                                j--;
                                k--;
                            }
                            if (j < 0) {
                                return ((long) (k + 1) << 32) | i;
                            }
                        }
                    }
                }
                i += shift[c];
            }
            return -1L;
        }

        private long findAsciiMulti(byte[] buf, int from, int length) {
            int[][] byLast = this.asciiByLast;
            byte[][] lows = this.multiLower;
            byte[][] highs = this.multiUpper;
            int[] shift = this.shift;
            for (int i = from; i < length; ) {
                int c = buf[i] & 0xFF;
                int[] bucket = byLast[c];
                if (bucket != null) {
                    for (int p : bucket) {
                        byte[] lo = lows[p];
                        int last = lo.length - 1;
                        if (i >= last) {
                            byte[] hi = highs[p];
                            int j = last - 1;
                            int k = i - 1;
                            while (j >= 0) {
                                byte b = buf[k];
                                if (b != lo[j] && b != hi[j]) {
                                    break;
                                }
                                j--;
                                k--;
                            }
                            if (j < 0) {
                                return ((long) (k + 1) << 32) | i;
                            }
                        }
                    }
                }
                i += shift[c];
            }
            return -1L;
        }

        private long findAscii(byte[] buf, int from, int length) {
            byte[] lo = this.asciiLower;
            byte[] hi = this.asciiUpper;
            int last = lo.length - 1;
            int lastLo = lo[last] & 0xFF;
            int lastHi = hi[last] & 0xFF;
            int[] shift = this.shift;
            for (int i = from; i < length; ) {
                int c = buf[i] & 0xFF;
                if (c == lastLo || c == lastHi) {
                    int j = last - 1;
                    int k = i - 1;
                    while (j >= 0) {
                        byte b = buf[k];
                        if (b != lo[j] && b != hi[j]) {
                            break;
                        }
                        j--;
                        k--;
                    }
                    if (j < 0) {
                        return ((long) (k + 1) << 32) | i;
                    }
                }
                i += shift[c];
            }
            return -1L;
        }
    }

    /** UTF-8 is read leniently: a byte that is not part of valid UTF-8 is a character of the fallback charset. */
    private Reader textReader(InputStream in, Charset charset) {
        if (charset == StandardCharsets.UTF_8) {
            return new LenientUtf8Reader(in, fallbackHigh);
        }
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE);
        return new InputStreamReader(in, decoder);
    }

    /**
     * The quick pass: whether the text occurs anywhere in the characters of {@code reader}, matches spanning
     * lines included, so it can say yes where {@link #matchingLines} says no but never the other way round.
     */
    private boolean mayContain(Reader reader) throws IOException {
        try (reader) {
            QuickText quick = quickText;
            char[] needle = quick.needle;
            int n = needle.length;
            char[] buf = new char[QUICK_CHUNK + n];
            int have = 0;
            while (true) {
                int read = reader.read(buf, have, buf.length - have);
                if (read < 0 || cancelled) {
                    return false;
                }
                have += read;
                for (int i = 0, last = have - n; i <= last; i++) {
                    if (quick.start[buf[i]]) {
                        int j = 1;
                        while (j < n && quick.same(buf[i + j], needle[j])) {
                            j++;
                        }
                        if (j == n) {
                            return true;
                        }
                    }
                }
                int keep = Math.min(have, n - 1);
                System.arraycopy(buf, have - keep, buf, 0, keep);
                have = keep;
            }
        }
    }

    /**
     * The text as the regular expression of the line pass sees it: folded to lower case unless the case matters
     * (the same {@code toLowerCase(toUpperCase(c))} rule as {@code Pattern.UNICODE_CASE}), and a table of the
     * characters a match can start with.
     */
    private static final class QuickText {
        final char[] needle;
        final boolean[] start = new boolean[Character.MAX_VALUE + 1];
        private final boolean ignoreCase;

        QuickText(String text, boolean matchCase) {
            this.ignoreCase = !matchCase;
            this.needle = text.toCharArray();
            for (int i = 0; i < needle.length; i++) {
                needle[i] = ignoreCase ? fold(needle[i]) : needle[i];
            }
            for (int c = 0; c <= Character.MAX_VALUE; c++) {
                start[c] = same((char) c, needle[0]);
            }
        }

        boolean same(char c, char wanted) {
            return c == wanted || ignoreCase && fold(c) == wanted;
        }

        private static char fold(char c) {
            return Character.toLowerCase(Character.toUpperCase(c));
        }
    }

    /**
     * The line pass: the first matching line, or with {@link Query#allMatches} every one (each takes one of the
     * {@link Query#maxHits}; the lines found until the limit or a cancel are kept).
     */
    private List<Match> matchingLines(Reader reader) throws IOException {
        return matchingLines(reader, 1, new ArrayList<>(1));
    }

    /**
     * The line pass over {@code reader}, whose first line is line {@code number}; the matches are added to
     * {@code matches}, which already holds those of the lines before it.
     */
    private List<Match> matchingLines(Reader reader, int number, List<Match> matches) throws IOException {
        Matcher matcher = textPattern.matcher("");
        // pieces of a long line overlap so that a literal match is not cut; a regex match has no known length
        int carry = query.regex() ? 0 : query.text().length() - 1;
        StringBuilder line = new StringBuilder();
        char[] chunk = new char[CHUNK];
        int read;
        while ((read = reader.read(chunk)) > 0 && !cancelled) {
            for (int i = 0; i < read; i++) {
                char c = chunk[i];
                if (c == '\n') {
                    if (!line.isEmpty() && line.charAt(line.length() - 1) == '\r') {
                        line.setLength(line.length() - 1); // a CRLF line is matched without its CR
                    }
                    if (!collect(matcher, line, number, matches)) {
                        return matches;
                    }
                    line.setLength(0);
                    number++;
                } else {
                    line.append(c);
                    // a CR is kept with its line until the next character shows whether it ends the line
                    if (line.length() >= LINE_CAP && c != '\r') {
                        if (!collect(matcher, line, number, matches)) {
                            return matches;
                        }
                        line.delete(0, line.length() - carry);
                    }
                }
            }
        }
        // after a final line end there is no further line (a regex such as ^$ would match the empty rest)
        if (!cancelled && !line.isEmpty()) {
            collect(matcher, line, number, matches);
        }
        return matches;
    }

    /** Adds the match of this line (one per line, also for a long line read in pieces); false when the file is done. */
    private boolean collect(Matcher matcher, StringBuilder line, int number, List<Match> matches) {
        if (!matches.isEmpty() && matches.get(matches.size() - 1).line() == number) {
            return true;
        }
        Match match = matchLine(matcher, line, number);
        if (match == null) {
            return true;
        }
        if (!query.allMatches()) {
            matches.add(match);
            return false;
        }
        if (!reserve()) {
            return false;
        }
        matches.add(match);
        return true;
    }

    private static Match matchLine(Matcher matcher, CharSequence line, int number) {
        matcher.reset(line);
        if (!matcher.find()) {
            return null;
        }
        int from = Math.max(0, matcher.start() - SNIPPET_BEFORE);
        int to = Math.min(line.length(), matcher.end() + SNIPPET_AFTER);
        StringBuilder snippet = new StringBuilder(to - from);
        for (int i = from; i < to; i++) {
            char c = line.charAt(i);
            snippet.append(Character.isISOControl(c) ? ' ' : c);
        }
        return new Match(number, snippet.toString().strip());
    }

    /**
     * How to read a file as text, or null for binary data. A NUL byte means binary unless the file starts with a
     * UTF-16 byte order mark. A start that is ASCII or valid UTF-8 gives UTF-8, read by {@link LenientUtf8Reader}:
     * ASCII proves nothing, and the bytes of the fallback charset that may come later are read as such. A start that
     * is not valid UTF-8 gives the fallback charset for the whole file.
     */
    private Charset textCharset(byte[] head) {
        if (head.length >= 2 && (head[0] == (byte) 0xFE && head[1] == (byte) 0xFF
                || head[0] == (byte) 0xFF && head[1] == (byte) 0xFE)) {
            return StandardCharsets.UTF_16;
        }
        for (byte b : head) {
            if (b == 0) {
                return null;
            }
        }
        CharsetDecoder strict = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
        // endOfInput is false: a character cut off by the end of the sample is not an error.
        boolean utf8 = !strict.decode(ByteBuffer.wrap(head), CharBuffer.allocate(head.length + 1), false).isError();
        return utf8 ? StandardCharsets.UTF_8 : fallback;
    }
}
