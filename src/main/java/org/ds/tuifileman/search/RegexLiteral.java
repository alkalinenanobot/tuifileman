package org.ds.tuifileman.search;

import java.util.ArrayList;
import java.util.List;

/**
 * Conservatively extracts a required literal substring from a Java regular expression so a byte-level Horspool
 * prefilter can skip non-matching lines. Only returns a literal that MUST occur verbatim (under the query's case
 * sensitivity) in every matching line; returns {@code null} whenever unsure (top-level alternation, inline flag
 * modifiers such as {@code (?i)} / {@code (?x)}, lookarounds, optional quantifiers, etc.).
 */
final class RegexLiteral {
    private RegexLiteral() { }

    /**
     * Returns the longest required literal substring of {@code pattern} (length &gt;= 2), or {@code null} when no
     * safe literal can be extracted.
     */
    static String required(String pattern) {
        if (pattern == null || pattern.length() < 2) {
            return null;
        }
        String best = extract(pattern, 0, pattern.length());
        return best != null && best.length() >= 2 ? best : null;
    }

    /**
     * Parses {@code pattern[start..end)} as a sequence of atoms with no top-level alternation. Returns the longest
     * guaranteed literal inside the sequence, or {@code null} if a construct makes extraction unsafe (top-level
     * {@code |}, inline flag change, backreference/lookaround ambiguity, etc.).
     */
    private static String extract(String p, int start, int end) {
        // Reject any top-level alternation or inline flag modifiers anywhere in the pattern up front:
        // (?x) changes whitespace semantics; (?i)/(?-i) changes case sensitivity relative to ByteQuick.
        if (hasUnsafeInlineFlags(p, start, end)) {
            return null;
        }
        List<String> runs = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int i = start;
        while (i < end) {
            char c = p.charAt(i);
            if (c == '|') {
                // Top-level alternation: no single literal is guaranteed across branches.
                return null;
            }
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
                    if (hasQuantifier(p, close + 1, end)) {
                        // (ab)+ or (ab){2}: the body is there, but not just once between its neighbours
                        flush(current, runs);
                        String inner = extract(p, bodyStart, close);
                        if (inner != null) {
                            runs.add(inner);
                        }
                    } else if (extractGroupConcat(p, bodyStart, close, current, runs) == null) {
                        flush(current, runs);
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
                // Dangling quantifier
                return null;
            }
            if (c == '\\') {
                if (i + 1 >= end) {
                    return null;
                }
                char next = p.charAt(i + 1);
                if (next == 'Q') {
                    int endQuote = p.indexOf("\\E", i + 2);
                    int qEnd = endQuote < 0 || endQuote > end ? end : endQuote;
                    int nextPos = endQuote < 0 || endQuote + 2 > end ? end : endQuote + 2;
                    String quoted = p.substring(i + 2, qEnd);
                    if (isOptionalQuantifier(p, nextPos, end)) {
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
                    i += 2;
                    continue;
                }
                int lit = decodeEscape(p, i, end);
                int atomEnd = escapeEnd(p, i, end);
                if (atomEnd < 0) {
                    return null;
                }
                if (lit >= 0 && lit <= 0xFFFF && !Character.isSurrogate((char) lit) && lit != '\n' && lit != '\r') {
                    boolean optional = isOptionalQuantifier(p, atomEnd, end);
                    if (optional) {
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
            // Plain literal character
            int atomEnd = i + 1;
            if (isOptionalQuantifier(p, atomEnd, end)) {
                flush(current, runs);
            } else if (c == '\n' || c == '\r' || Character.isSurrogate(c)) {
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
        String best = null;
        for (String run : runs) {
            if (best == null || run.length() > best.length()) {
                best = run;
            }
        }
        return best;
    }

    /**
     * Handles a required capturing/non-capturing group {@code p[bodyStart..close)}: if it has no top-level {@code |},
     * extracts required literals inside it. If the whole group is pure literal, appends into {@code current} so it
     * merges with surrounding text; otherwise flushes and records any required inner literal.
     */
    private static String extractGroupConcat(String p, int bodyStart, int close,
                                             StringBuilder current, List<String> runs) {
        String inner = extract(p, bodyStart, close);
        if (inner == null) {
            return null;
        }
        // Check if the group body itself is just a pure literal (no metacharacters/breaks)
        if (inner.length() == close - bodyStart && p.regionMatches(bodyStart, inner, 0, inner.length())) {
            current.append(inner);
            return inner;
        }
        flush(current, runs);
        runs.add(inner);
        return inner;
    }

    private static void flush(StringBuilder current, List<String> runs) {
        if (!current.isEmpty()) {
            runs.add(current.toString());
            current.setLength(0);
        }
    }

    private static boolean hasUnsafeInlineFlags(String p, int start, int end) {
        boolean inClass = false;
        for (int i = start; i < end; i++) {
            char c = p.charAt(i);
            if (c == '\\') {
                if (i + 1 < end && p.charAt(i + 1) == 'Q') {
                    int q = p.indexOf("\\E", i + 2);
                    if (q < 0 || q >= end) {
                        return false;
                    }
                    i = q + 1;
                } else {
                    i++;
                }
                continue;
            }
            if (inClass) {
                if (c == ']') {
                    inClass = false;
                }
                continue;
            }
            if (c == '[') {
                inClass = true;
                if (i + 1 < end && p.charAt(i + 1) == '^') {
                    i++;
                }
                if (i + 1 < end && p.charAt(i + 1) == ']') {
                    i++;
                }
                continue;
            }
            if (c == '(' && i + 1 < end && p.charAt(i + 1) == '?') {
                if (i + 2 < end) {
                    char t = p.charAt(i + 2);
                    // Only allow pure non-capturing (?:...), named (?<name>...), atomic (?>...), lookarounds (?=/?!/?<=/?<!)
                    if (t == ':' || t == '>' || t == '=' || t == '!') {
                        continue;
                    }
                    if (t == '<' && i + 3 < end) {
                        char t2 = p.charAt(i + 3);
                        if (t2 == '=' || t2 == '!' || Character.isLetter(t2)) {
                            continue;
                        }
                    }
                    // Anything else like (?i), (?-i), (?x), (?u), (?d), (?s), (?m), (?i:...)
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isTransparentGroup(String p, int open, int close) {
        if (open + 1 >= close || p.charAt(open + 1) != '?') {
            return true; // plain capturing group (...)
        }
        if (open + 2 >= close) {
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

    private static int findGroupEnd(String p, int open, int end) {
        int depth = 0;
        for (int i = open; i < end; i++) {
            char c = p.charAt(i);
            if (c == '\\') {
                if (i + 1 < end && p.charAt(i + 1) == 'Q') {
                    int q = p.indexOf("\\E", i + 2);
                    if (q < 0 || q >= end) {
                        return -1;
                    }
                    i = q + 1;
                } else {
                    i++;
                }
            } else if (c == '[') {
                int cls = findClassEnd(p, i, end);
                if (cls < 0) {
                    return -1;
                }
                i = cls;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static int findClassEnd(String p, int open, int end) {
        int depth = 0;
        int i = open;
        while (i < end) {
            char c = p.charAt(i);
            if (c == '\\') {
                i += 2;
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
