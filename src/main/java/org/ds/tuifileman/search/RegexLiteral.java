package org.ds.tuifileman.search;

import java.util.ArrayList;
import java.util.List;

/**
 * Optimizes Java regular expressions used for single-line {@link java.util.regex.Matcher#find()} search:
 * <ul>
 *   <li>{@link #stripWildcards} removes redundant unanchored top-level leading/trailing {@code .*} / {@code .*?},
 *       preventing quadratic backtracking on non-matching lines and keeping snippets centered on the match.</li>
 *   <li>{@link #plan} conservatively extracts one or more required literal substrings (at least one of which MUST
 *       occur verbatim in every matching line) so a byte-level Horspool prefilter can skip non-matching lines.
 *       Supports inline flags such as {@code (?i)} / {@code (?-i)} / {@code (?i:...)} (rejecting {@code (?x)}) and
 *       alternations {@code (A|B|C)} when every branch has a required literal.</li>
 * </ul>
 */
final class RegexLiteral {
    private static final int MIN_LITERAL = 2;
    private static final int MAX_ALTERNATIVES = 64;
    private static final int MAX_BRANCHES_FOR_LCS = 1024;
    private static final int MAX_LCS_BASE = 256;

    /**
     * Prefilter plan: every matching line must contain at least one literal in {@code literals} (each of length
     * &gt;= {@value #MIN_LITERAL}). When {@code ignoreCase} is true, the regex enables {@code (?i)} somewhere, so the
     * prefilter must match case-insensitively even when the query asked for case-sensitive matching.
     */
    record Plan(List<String> literals, boolean ignoreCase) { }

    private enum FlagState { UNSAFE, CASE_SENSITIVE, IGNORE_CASE, IGNORE_CASE_UNICODE }

    private enum TokenKind { FLAG, DOTSTAR, PIPE, ANCHOR, OTHER }

    private record Token(int start, int end, TokenKind kind) { }

    private RegexLiteral() { }

    /**
     * Strips redundant unanchored top-level leading and trailing {@code .*} / {@code .*?} from {@code pattern}.
     * For single-line {@code Matcher.find()}, an unanchored leading or trailing {@code .*} matches the exact same
     * lines as the pattern without it, because {@code .*} can always match empty right before/after the match.
     * Preserves leading standalone inline flags (e.g. {@code (?i).*(A|B).*} &rarr; {@code (?i)(A|B)}), leaves
     * backreferences, empty {@code \Q\E}, possessive {@code .*+}, escaped {@code \.*}, anchored {@code ^.*}/{@code .*$},
     * comments-mode {@code (?x)}, bare {@code .*} and malformed patterns untouched.
     */
    static String stripWildcards(String pattern) {
        if (pattern == null || pattern.length() < 3) {
            return pattern;
        }
        int len = pattern.length();
        if (inspectInlineFlags(pattern, 0, len) == FlagState.UNSAFE || hasBackreference(pattern, 0, len)) {
            return pattern;
        }
        List<Token> tokens = tokenizeTopLevel(pattern, len);
        if (tokens == null || tokens.size() < 2) {
            return pattern;
        }
        int k = 0;
        while (k < tokens.size() && tokens.get(k).kind == TokenKind.FLAG) {
            k++;
        }
        int prefixEnd = k == 0 ? 0 : tokens.get(k - 1).end;
        int firstNonDot = k;
        while (firstNonDot < tokens.size() && tokens.get(firstNonDot).kind == TokenKind.DOTSTAR) {
            firstNonDot++;
        }
        int lead = firstNonDot > k && firstNonDot < tokens.size()
                && tokens.get(firstNonDot).kind != TokenKind.PIPE
                && tokens.get(firstNonDot).kind != TokenKind.ANCHOR ? firstNonDot : k;
        int lastNonDot = tokens.size() - 1;
        while (lastNonDot >= lead && tokens.get(lastNonDot).kind == TokenKind.DOTSTAR) {
            lastNonDot--;
        }
        int tail = lastNonDot < tokens.size() - 1 && lastNonDot >= lead
                && tokens.get(lastNonDot).kind != TokenKind.PIPE
                && tokens.get(lastNonDot).kind != TokenKind.ANCHOR ? lastNonDot + 1 : tokens.size();
        if (lead == k && tail == tokens.size()) {
            return pattern;
        }
        return pattern.substring(0, prefixEnd) + pattern.substring(tokens.get(lead).start, tokens.get(tail - 1).end);
    }

    /**
     * Returns a required-literal prefilter plan for {@code pattern}, or {@code null} when no safe prefilter can be
     * extracted.
     */
    static Plan plan(String pattern) {
        if (pattern == null || pattern.length() < MIN_LITERAL) {
            return null;
        }
        int len = pattern.length();
        FlagState flags = inspectInlineFlags(pattern, 0, len);
        if (flags == FlagState.UNSAFE) {
            return null;
        }
        boolean ignoreCase = flags == FlagState.IGNORE_CASE || flags == FlagState.IGNORE_CASE_UNICODE;
        List<String> extracted = extractLiterals(pattern, 0, len, ignoreCase);
        if (extracted == null || extracted.isEmpty()) {
            return null;
        }
        for (String lit : extracted) {
            if (lit.length() < MIN_LITERAL) {
                return null;
            }
            // Explicit (?iu) / (?iU) enables Unicode case folding on ASCII letters with multi-byte partners (K/k, S/s, I/i).
            if (flags == FlagState.IGNORE_CASE_UNICODE && hasCrossWidthCasePartner(lit)) {
                return null;
            }
        }
        return new Plan(extracted, ignoreCase);
    }

    private static boolean hasCrossWidthCasePartner(String lit) {
        for (int i = 0; i < lit.length(); i++) {
            char c = lit.charAt(i);
            if (c >= 128 || c == 'k' || c == 'K' || c == 's' || c == 'S' || c == 'i' || c == 'I') {
                return true;
            }
        }
        return false;
    }

    private static boolean hasBackreference(String p, int start, int end) {
        int i = start;
        while (i < end) {
            char c = p.charAt(i);
            if (c == '\\') {
                if (i + 1 >= end) {
                    return true;
                }
                char next = p.charAt(i + 1);
                if ((next >= '1' && next <= '9') || next == 'k') {
                    return true;
                }
                int after = skipEscape(p, i, end, false);
                if (after < 0) {
                    return true;
                }
                i = after;
            } else if (c == '[') {
                int cls = findClassEnd(p, i, end);
                if (cls < 0) {
                    return true;
                }
                i = cls + 1;
            } else {
                i++;
            }
        }
        return false;
    }

    private static List<Token> tokenizeTopLevel(String p, int end) {
        List<Token> tokens = new ArrayList<>();
        int i = 0;
        while (i < end) {
            char c = p.charAt(i);
            if (c == '|') {
                tokens.add(new Token(i, i + 1, TokenKind.PIPE));
                i++;
            } else if (c == ')') {
                return null; // unmatched closing paren
            } else if (c == '(') {
                int close = findGroupEnd(p, i, end);
                if (close < 0) {
                    return null;
                }
                int after = skipQuantifier(p, close + 1, end);
                boolean isFlag = after == close + 1 && isStandaloneFlagGroup(p, i, close);
                tokens.add(new Token(i, after, isFlag ? TokenKind.FLAG : TokenKind.OTHER));
                i = after;
            } else if (c == '[') {
                int close = findClassEnd(p, i, end);
                if (close < 0) {
                    return null;
                }
                int after = skipQuantifier(p, close + 1, end);
                tokens.add(new Token(i, after, TokenKind.OTHER));
                i = after;
            } else if (c == '\\') {
                if (i + 1 >= end) {
                    return null;
                }
                char next = p.charAt(i + 1);
                if (next == 'Q') {
                    int endQuote = p.indexOf("\\E", i + 2);
                    int qEnd = endQuote < 0 || endQuote > end ? end : endQuote;
                    if (qEnd == i + 2) {
                        return null; // empty \Q\E is transparent to quantifier attachment in Java regex
                    }
                    int nextPos = endQuote < 0 || endQuote + 2 > end ? end : endQuote + 2;
                    int after = skipQuantifier(p, nextPos, end);
                    tokens.add(new Token(i, after, TokenKind.OTHER));
                    i = after;
                } else if (next == 'E') {
                    return null; // stray \E is empty and transparent to quantifier attachment
                } else {
                    int atomEnd = escapeEnd(p, i, end);
                    if (atomEnd < 0) {
                        return null;
                    }
                    int after = skipQuantifier(p, atomEnd, end);
                    tokens.add(new Token(i, after, TokenKind.OTHER));
                    i = after;
                }
            } else if (c == '*' || c == '+' || c == '?') {
                return null; // dangling quantifier
            } else if (c == '^' || c == '$') {
                int after = skipQuantifier(p, i + 1, end);
                tokens.add(new Token(i, after, after == i + 1 ? TokenKind.ANCHOR : TokenKind.OTHER));
                i = after;
            } else if (c == '.') {
                int after = skipQuantifier(p, i + 1, end);
                boolean dotStar = (after == i + 2 && p.charAt(i + 1) == '*')
                        || (after == i + 3 && p.charAt(i + 1) == '*' && p.charAt(i + 2) == '?');
                if (dotStar && after < end && hasQuantifier(p, after, end)) {
                    dotStar = false; // e.g. .** or .*{2} -> let Pattern.compile diagnose it
                }
                tokens.add(new Token(i, after, dotStar ? TokenKind.DOTSTAR : TokenKind.OTHER));
                i = after;
            } else {
                int after = skipQuantifier(p, i + 1, end);
                tokens.add(new Token(i, after, TokenKind.OTHER));
                i = after;
            }
        }
        return tokens;
    }

    /**
     * Extracts either a single required literal (length &gt;= 1, so callers can merge pure-literal single-char groups
     * like {@code x(a)y}) or a required alternative set of literals (each length &gt;= {@value #MIN_LITERAL}).
     * Returns {@code null} when no safe literal set can be extracted.
     */
    private static List<String> extractLiterals(String p, int start, int end, boolean ignoreCase) {
        List<int[]> branches = splitTopLevelAlternation(p, start, end);
        if (branches == null) {
            return null;
        }
        if (branches.size() > 1) {
            return extractAlternation(p, branches, ignoreCase);
        }
        return extractSequence(p, start, end, ignoreCase);
    }

    private static List<int[]> splitTopLevelAlternation(String p, int start, int end) {
        List<int[]> branches = new ArrayList<>();
        int branchStart = start;
        int i = start;
        while (i < end) {
            char c = p.charAt(i);
            if (c == '\\') {
                int after = skipEscape(p, i, end, false);
                if (after < 0) {
                    return null;
                }
                i = after;
            } else if (c == '[') {
                int cls = findClassEnd(p, i, end);
                if (cls < 0) {
                    return null;
                }
                i = cls + 1;
            } else if (c == '(') {
                int close = findGroupEnd(p, i, end);
                if (close < 0) {
                    return null;
                }
                i = close + 1;
            } else if (c == '|') {
                branches.add(new int[] {branchStart, i});
                branchStart = i + 1;
                i++;
            } else {
                i++;
            }
        }
        branches.add(new int[] {branchStart, end});
        return branches;
    }

    private static List<String> extractAlternation(String p, List<int[]> branches, boolean ignoreCase) {
        if (branches.size() > MAX_BRANCHES_FOR_LCS) {
            return null;
        }
        List<String> combined = new ArrayList<>(branches.size());
        for (int[] branch : branches) {
            if (branch[0] >= branch[1]) {
                return null; // empty branch matches anything
            }
            List<String> inner = extractSequence(p, branch[0], branch[1], ignoreCase);
            if (inner == null || inner.isEmpty()) {
                return null;
            }
            for (String lit : inner) {
                if (lit.length() < MIN_LITERAL) {
                    return null;
                }
                combined.add(lit);
                if (combined.size() > MAX_BRANCHES_FOR_LCS) {
                    return null;
                }
            }
        }
        List<String> reduced = deduplicateAndSubsume(combined, ignoreCase);
        if (reduced.size() <= MAX_ALTERNATIVES) {
            return reduced;
        }
        String common = longestCommonSubstring(reduced, ignoreCase);
        return common != null && common.length() >= MIN_LITERAL ? List.of(common) : null;
    }

    private static List<String> extractSequence(String p, int start, int end, boolean ignoreCase) {
        List<String> runs = new ArrayList<>();
        List<List<String>> altSets = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int i = start;
        while (i < end) {
            char c = p.charAt(i);
            if (c == '(') {
                int close = findGroupEnd(p, i, end);
                if (close < 0) {
                    return null;
                }
                int after = skipQuantifier(p, close + 1, end);
                boolean optional = isOptionalQuantifier(p, close + 1, end);
                boolean transparent = isTransparentGroup(p, i, close);
                int bodyStart = groupBodyStart(p, i, close);
                if (!optional && transparent && bodyStart >= 0) {
                    List<String> inner = extractLiterals(p, bodyStart, close, ignoreCase);
                    if (inner == null || inner.isEmpty()) {
                        flush(current, runs);
                    } else if (inner.size() == 1) {
                        String only = inner.get(0);
                        if (!hasQuantifier(p, close + 1, end)
                                && only.length() == close - bodyStart
                                && p.regionMatches(bodyStart, only, 0, only.length())) {
                            current.append(only);
                        } else {
                            flush(current, runs);
                            runs.add(only);
                        }
                    } else {
                        flush(current, runs);
                        altSets.add(inner);
                    }
                } else {
                    flush(current, runs);
                }
                i = after;
                continue;
            }
            if (c == '[') {
                int close = findClassEnd(p, i, end);
                if (close < 0) {
                    return null;
                }
                flush(current, runs);
                i = skipQuantifier(p, close + 1, end);
                continue;
            }
            if (c == '^' || c == '$' || c == '.') {
                flush(current, runs);
                i = skipQuantifier(p, i + 1, end);
                continue;
            }
            if (c == '*' || c == '+' || c == '?') {
                return null; // dangling quantifier
            }
            if (c == '\\') {
                if (i + 1 >= end) {
                    return null;
                }
                char next = p.charAt(i + 1);
                if (next == 'Q') {
                    int endQuote = p.indexOf("\\E", i + 2);
                    int qEnd = endQuote < 0 || endQuote > end ? end : endQuote;
                    if (qEnd == i + 2) {
                        return null; // empty \Q\E lets a following quantifier attach to the preceding atom
                    }
                    int nextPos = endQuote < 0 || endQuote + 2 > end ? end : endQuote + 2;
                    String quoted = p.substring(i + 2, qEnd);
                    boolean hasUnsafeChar = false;
                    for (int q = 0; q < quoted.length(); q++) {
                        char qc = quoted.charAt(q);
                        if (qc == '\n' || qc == '\r' || Character.isSurrogate(qc)) {
                            hasUnsafeChar = true;
                            break;
                        }
                    }
                    if (hasUnsafeChar) {
                        flush(current, runs);
                    } else if (isOptionalQuantifier(p, nextPos, end)) {
                        // Quantifier applies to the last character of \Q...\E in Java regex.
                        if (quoted.length() > 1) {
                            current.append(quoted, 0, quoted.length() - 1);
                        }
                        flush(current, runs);
                    } else {
                        current.append(quoted);
                        if (hasQuantifier(p, nextPos, end)) {
                            flush(current, runs);
                        }
                    }
                    i = skipQuantifier(p, nextPos, end);
                    continue;
                }
                if (next == 'E') {
                    return null; // stray \E is transparent to quantifier attachment
                }
                int lit = decodeEscape(p, i, end);
                int atomEnd = escapeEnd(p, i, end);
                if (atomEnd < 0) {
                    return null;
                }
                if (lit >= 0 && lit <= 0xFFFF && !Character.isSurrogate((char) lit) && lit != '\n' && lit != '\r') {
                    if (isOptionalQuantifier(p, atomEnd, end)) {
                        flush(current, runs);
                    } else {
                        current.append((char) lit);
                        if (hasQuantifier(p, atomEnd, end)) {
                            flush(current, runs);
                        }
                    }
                } else {
                    flush(current, runs);
                }
                i = skipQuantifier(p, atomEnd, end);
                continue;
            }
            int atomEnd = i + 1;
            if (isOptionalQuantifier(p, atomEnd, end) || c == '\n' || c == '\r' || Character.isSurrogate(c)) {
                flush(current, runs);
            } else {
                current.append(c);
                if (hasQuantifier(p, atomEnd, end)) {
                    flush(current, runs);
                }
            }
            i = skipQuantifier(p, atomEnd, end);
        }
        flush(current, runs);
        String bestSingle = null;
        for (String run : runs) {
            if (bestSingle == null || run.length() > bestSingle.length()) {
                bestSingle = run;
            }
        }
        List<String> bestAlt = null;
        int bestAltMin = 0;
        for (List<String> alt : altSets) {
            int minLen = minLength(alt);
            if (bestAlt == null || minLen > bestAltMin
                    || (minLen == bestAltMin && alt.size() < bestAlt.size())) {
                bestAlt = alt;
                bestAltMin = minLen;
            }
        }
        if (bestAlt == null) {
            return bestSingle == null ? null : List.of(bestSingle);
        }
        if (bestSingle != null && bestSingle.length() >= MIN_LITERAL
                && (bestSingle.length() >= bestAltMin
                || (bestSingle.length() >= 4 && bestSingle.length() * 2 >= bestAltMin))) {
            return List.of(bestSingle);
        }
        return bestAlt;
    }

    private static int minLength(List<String> literals) {
        int min = Integer.MAX_VALUE;
        for (String lit : literals) {
            if (lit.length() < min) {
                min = lit.length();
            }
        }
        return min;
    }

    /** Removes duplicates and any literal that already contains a shorter literal in the set. */
    private static List<String> deduplicateAndSubsume(List<String> raw, boolean ignoreCase) {
        int n = raw.size();
        String[] folded = new String[n];
        for (int i = 0; i < n; i++) {
            folded[i] = ignoreCase ? foldAscii(raw.get(i)) : raw.get(i);
        }
        boolean[] drop = new boolean[n];
        for (int i = 0; i < n; i++) {
            if (drop[i]) {
                continue;
            }
            for (int j = 0; j < n; j++) {
                if (i == j || drop[j]) {
                    continue;
                }
                if (folded[i].equals(folded[j])) {
                    if (j > i) {
                        drop[j] = true;
                    }
                } else if (folded[i].length() > folded[j].length() && folded[i].contains(folded[j])) {
                    drop[i] = true;
                    break;
                }
            }
        }
        List<String> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            if (!drop[i]) {
                out.add(raw.get(i));
            }
        }
        return out;
    }

    /** Longest substring (length &gt;= {@value #MIN_LITERAL}) common to all {@code literals}, or null. */
    private static String longestCommonSubstring(List<String> literals, boolean ignoreCase) {
        int n = literals.size();
        String[] folded = new String[n];
        int shortestIdx = 0;
        for (int i = 0; i < n; i++) {
            folded[i] = ignoreCase ? foldAscii(literals.get(i)) : literals.get(i);
            if (folded[i].length() < folded[shortestIdx].length()) {
                shortestIdx = i;
            }
        }
        String base = folded[shortestIdx];
        if (base.length() > MAX_LCS_BASE) {
            return null;
        }
        int lo = MIN_LITERAL;
        int hi = base.length();
        int bestStart = -1;
        int bestLen = 0;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int foundStart = -1;
            for (int s = 0; s <= base.length() - mid; s++) {
                String sub = base.substring(s, s + mid);
                boolean all = true;
                for (int i = 0; i < n; i++) {
                    if (i != shortestIdx && !folded[i].contains(sub)) {
                        all = false;
                        break;
                    }
                }
                if (all) {
                    foundStart = s;
                    break;
                }
            }
            if (foundStart >= 0) {
                bestStart = foundStart;
                bestLen = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return bestStart >= 0 ? literals.get(shortestIdx).substring(bestStart, bestStart + bestLen) : null;
    }

    /** ASCII-only case fold so subsumption/LCS never discard non-ASCII forms that ByteQuick does not fold to ASCII. */
    private static String foldAscii(String s) {
        char[] out = new char[s.length()];
        for (int i = 0; i < out.length; i++) {
            char c = s.charAt(i);
            out[i] = (c >= 'A' && c <= 'Z') ? (char) (c | 0x20) : c;
        }
        return new String(out);
    }

    private static void flush(StringBuilder current, List<String> runs) {
        if (!current.isEmpty()) {
            runs.add(current.toString());
            current.setLength(0);
        }
    }

    private static FlagState inspectInlineFlags(String p, int start, int end) {
        boolean ignoreCase = false;
        boolean unicodeCase = false;
        for (int i = start; i < end; i++) {
            char c = p.charAt(i);
            if (c == '\\') {
                int after = skipEscape(p, i, end, false);
                if (after < 0) {
                    return FlagState.UNSAFE;
                }
                i = after - 1;
                continue;
            }
            if (c == '[') {
                int cls = findClassEnd(p, i, end);
                if (cls < 0) {
                    return FlagState.UNSAFE;
                }
                i = cls;
                continue;
            }
            if (c == '(' && i + 1 < end && p.charAt(i + 1) == '?') {
                int term = parseInlineFlags(p, i, end);
                if (term == -2) {
                    return FlagState.UNSAFE;
                }
                if (term >= 0) {
                    if (enablesFlag(p, i + 2, term, 'i')) {
                        ignoreCase = true;
                    }
                    if (enablesFlag(p, i + 2, term, 'u') || enablesFlag(p, i + 2, term, 'U')) {
                        unicodeCase = true;
                    }
                    i = term;
                    continue;
                }
                // Not an inline flag group: must be one of (?:, (?>, (?=, (?!, (?<=, (?<!, (?<name>
                if (i + 2 >= end) {
                    return FlagState.UNSAFE;
                }
                char t = p.charAt(i + 2);
                if (t == ':' || t == '>' || t == '=' || t == '!') {
                    continue;
                }
                if (t == '<' && i + 3 < end) {
                    char t2 = p.charAt(i + 3);
                    if (t2 == '=' || t2 == '!' || Character.isLetter(t2)) {
                        continue;
                    }
                }
                return FlagState.UNSAFE;
            }
        }
        if (!ignoreCase) {
            return FlagState.CASE_SENSITIVE;
        }
        return unicodeCase ? FlagState.IGNORE_CASE_UNICODE : FlagState.IGNORE_CASE;
    }

    /**
     * Parses an inline flag header starting at {@code open} ({@code "(?..."}). Returns the index of the terminating
     * {@code ')'} or {@code ':'} when it is a safe flag header (only {@code i d m s u U -}, no {@code x}), {@code -1}
     * when it is a non-flag {@code "(?"} construct (e.g. {@code (?:}, {@code (?=}, {@code (?<}), or {@code -2} when
     * it contains {@code x} or is malformed/unknown.
     */
    private static int parseInlineFlags(String p, int open, int end) {
        if (open + 2 >= end || p.charAt(open) != '(' || p.charAt(open + 1) != '?') {
            return -2;
        }
        char first = p.charAt(open + 2);
        if (first == ':' || first == '>' || first == '=' || first == '!' || first == '<') {
            return -1;
        }
        boolean negated = false;
        boolean any = false;
        boolean anyAfterDash = false;
        for (int i = open + 2; i < end; i++) {
            char f = p.charAt(i);
            if (f == ')' || f == ':') {
                if (!any || (negated && !anyAfterDash)) {
                    return -2;
                }
                return i;
            }
            if (f == '-') {
                if (negated) {
                    return -2;
                }
                negated = true;
            } else if (f == 'i' || f == 'd' || f == 'm' || f == 's' || f == 'u' || f == 'U') {
                any = true;
                if (negated) {
                    anyAfterDash = true;
                }
            } else {
                return -2; // 'x' (COMMENTS) or unknown flag
            }
        }
        return -2;
    }

    private static boolean enablesFlag(String p, int from, int to, char flag) {
        for (int i = from; i < to; i++) {
            char c = p.charAt(i);
            if (c == '-') {
                return false;
            }
            if (c == flag) {
                return true;
            }
        }
        return false;
    }

    private static boolean isStandaloneFlagGroup(String p, int open, int close) {
        if (open + 1 >= close || p.charAt(open + 1) != '?') {
            return false;
        }
        int term = parseInlineFlags(p, open, close + 1);
        return term == close && p.charAt(term) == ')';
    }

    private static boolean isTransparentGroup(String p, int open, int close) {
        if (open + 1 >= close || p.charAt(open + 1) != '?') {
            return true; // plain capturing group (...)
        }
        int term = parseInlineFlags(p, open, close + 1);
        if (term >= 0) {
            return p.charAt(term) == ':'; // scoped flag group (?i:...) is transparent; standalone (?i) is not
        }
        if (term == -2 || open + 2 >= close) {
            return false;
        }
        char t = p.charAt(open + 2);
        if (t == ':' || t == '>') {
            return true;
        }
        if (t == '<' && open + 3 < close) {
            char t2 = p.charAt(open + 3);
            // Named capturing group (?<name>...) is transparent; lookbehind (?<= / (?<!) is not.
            return t2 != '=' && t2 != '!';
        }
        return false;
    }

    private static int groupBodyStart(String p, int open, int close) {
        if (open + 1 >= close || p.charAt(open + 1) != '?') {
            return open + 1;
        }
        int term = parseInlineFlags(p, open, close + 1);
        if (term >= 0) {
            return p.charAt(term) == ':' ? term + 1 : -1;
        }
        char t = p.charAt(open + 2);
        if (t == ':' || t == '>') {
            return open + 3;
        }
        if (t == '<') {
            int gt = p.indexOf('>', open + 3);
            return gt >= 0 && gt < close ? gt + 1 : -1;
        }
        return -1;
    }

    /**
     * Advances past an escape sequence starting at {@code pos} ({@code p.charAt(pos) == '\\'}), including
     * {@code \Q...\E} and multi-character escapes such as {@code \cX}, {@code \x{...}}, 4-digit hex escapes,
     * {@code \p{...}}, and (outside character classes) {@code \k<...>}. Returns the index after the escape, or
     * {@code -1} when malformed (or when an unclosed {@code \Q} cannot be closed inside a group/class).
     */
    private static int skipEscape(String p, int pos, int end, boolean inClass) {
        if (pos + 1 >= end) {
            return -1;
        }
        char next = p.charAt(pos + 1);
        if (next == 'Q') {
            int q = p.indexOf("\\E", pos + 2);
            if (q < 0 || q + 2 > end) {
                return inClass ? -1 : end;
            }
            return q + 2;
        }
        if (next == 'E') {
            return pos + 2;
        }
        if (inClass && next == 'k') {
            return pos + 2; // inside [...], \k is not a named backreference
        }
        return escapeEnd(p, pos, end);
    }

    private static int findGroupEnd(String p, int open, int end) {
        int depth = 0;
        int i = open;
        while (i < end) {
            char c = p.charAt(i);
            if (c == '\\') {
                if (i + 1 < end && p.charAt(i + 1) == 'Q') {
                    int q = p.indexOf("\\E", i + 2);
                    if (q < 0 || q + 2 > end) {
                        return -1; // unclosed \Q quotes ')' as well
                    }
                    i = q + 2;
                    continue;
                }
                int after = skipEscape(p, i, end, false);
                if (after < 0) {
                    return -1;
                }
                i = after;
                continue;
            }
            if (c == '[') {
                int cls = findClassEnd(p, i, end);
                if (cls < 0) {
                    return -1;
                }
                i = cls + 1;
                continue;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
            i++;
        }
        return -1;
    }

    private static int findClassEnd(String p, int open, int end) {
        int depth = 0;
        int i = open;
        while (i < end) {
            char c = p.charAt(i);
            if (c == '\\') {
                int after = skipEscape(p, i, end, true);
                if (after < 0) {
                    return -1;
                }
                i = after;
                continue;
            }
            if (c == '[') {
                depth++;
                i++;
                if (i < end && p.charAt(i) == '^') {
                    i++;
                }
                if (i < end && p.charAt(i) == ']') {
                    i++;
                }
                continue;
            }
            if (c == ']') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
            i++;
        }
        return -1;
    }

    private static boolean hasQuantifier(String p, int pos, int end) {
        if (pos >= end) {
            return false;
        }
        char c = p.charAt(pos);
        return c == '*' || c == '+' || c == '?' || (c == '{' && braceQuantifierEnd(p, pos, end) >= 0);
    }

    private static boolean isOptionalQuantifier(String p, int pos, int end) {
        if (pos >= end) {
            return false;
        }
        char c = p.charAt(pos);
        if (c == '*' || c == '?') {
            return true;
        }
        if (c == '{') {
            int close = braceQuantifierEnd(p, pos, end);
            if (close < 0) {
                return false;
            }
            // {0} or {0,N} or {0,} -> optional; parse leading integer
            int min = 0;
            int k = pos + 1;
            while (k < close && p.charAt(k) >= '0' && p.charAt(k) <= '9') {
                min = Math.min(1, min * 10 + (p.charAt(k) - '0'));
                k++;
            }
            return min == 0;
        }
        return false;
    }

    private static int skipQuantifier(String p, int pos, int end) {
        if (pos >= end) {
            return pos;
        }
        char c = p.charAt(pos);
        int next = pos;
        if (c == '*' || c == '+' || c == '?') {
            next = pos + 1;
        } else if (c == '{') {
            int close = braceQuantifierEnd(p, pos, end);
            if (close < 0) {
                return pos;
            }
            next = close + 1;
        } else {
            return pos;
        }
        // Reluctant (?) or possessive (+) modifier
        if (next < end && (p.charAt(next) == '?' || p.charAt(next) == '+')) {
            next++;
        }
        return next;
    }

    private static int braceQuantifierEnd(String p, int open, int end) {
        int i = open + 1;
        if (i >= end || p.charAt(i) < '0' || p.charAt(i) > '9') {
            return -1;
        }
        while (i < end && p.charAt(i) >= '0' && p.charAt(i) <= '9') {
            i++;
        }
        if (i < end && p.charAt(i) == ',') {
            i++;
            while (i < end && p.charAt(i) >= '0' && p.charAt(i) <= '9') {
                i++;
            }
        }
        return i < end && p.charAt(i) == '}' ? i : -1;
    }

    /** Returns the decoded literal char for {@code p[pos..]}, or -1 if the escape is a class/anchor/backref. */
    private static int decodeEscape(String p, int pos, int end) {
        char next = p.charAt(pos + 1);
        return switch (next) {
            case 't' -> '\t';
            case 'f' -> '\f';
            case 'a' -> '\u0007';
            case 'e' -> '\u001B';
            // Character classes, anchors, linebreaks, backreferences, Unicode properties -> not a single literal
            case 'd', 'D', 's', 'S', 'w', 'W', 'b', 'B', 'A', 'G', 'Z', 'z', 'R', 'h', 'H', 'v', 'V',
                 'p', 'P', 'k', 'N', 'X', 'c', 'n', 'r',
                 '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> -1;
            case 'x' -> parseHex(p, pos + 2, end, 2);
            case 'u' -> parseHex(p, pos + 2, end, 4);
            default -> {
                // Escaped punctuation/metacharacter (e.g. \., \[, \(, \\, \+, \-, \/)
                if (!Character.isLetterOrDigit(next)) {
                    yield next;
                }
                yield -1;
            }
        };
    }

    private static int escapeEnd(String p, int pos, int end) {
        if (pos + 1 >= end) {
            return -1;
        }
        char next = p.charAt(pos + 1);
        if (next == 'x') {
            if (pos + 2 < end && p.charAt(pos + 2) == '{') {
                int close = p.indexOf('}', pos + 3);
                return close >= 0 && close < end ? close + 1 : -1;
            }
            return pos + 4 <= end ? pos + 4 : -1;
        }
        if (next == 'u') {
            return pos + 6 <= end ? pos + 6 : -1;
        }
        if (next == 'p' || next == 'P' || next == 'N') {
            if (pos + 2 < end && p.charAt(pos + 2) == '{') {
                int close = p.indexOf('}', pos + 3);
                return close >= 0 && close < end ? close + 1 : -1;
            }
            return pos + 3 <= end ? pos + 3 : -1;
        }
        if (next == 'k') {
            if (pos + 2 < end && p.charAt(pos + 2) == '<') {
                int close = p.indexOf('>', pos + 3);
                return close >= 0 && close < end ? close + 1 : -1;
            }
            return -1;
        }
        if (next == 'c') {
            return pos + 3 <= end ? pos + 3 : -1;
        }
        if (next == '0') {
            int i = pos + 2;
            int max = Math.min(end, pos + 5);
            while (i < max && p.charAt(i) >= '0' && p.charAt(i) <= '7') {
                i++;
            }
            return i;
        }
        return pos + 2;
    }

    private static int parseHex(String p, int start, int end, int digits) {
        if (start < end && p.charAt(start) == '{') {
            return -1; // \x{...} skipped safely
        }
        if (start + digits > end) {
            return -1;
        }
        int val = 0;
        for (int i = 0; i < digits; i++) {
            int d = Character.digit(p.charAt(start + i), 16);
            if (d < 0) {
                return -1;
            }
            val = (val << 4) | d;
        }
        return val;
    }
}
