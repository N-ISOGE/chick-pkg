package chickpkg.pkg;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.IntPredicate;
import java.util.regex.Pattern;

/** Matches slash-separated package paths without host filesystem or regex backtracking rules. */
final class GlobMatcher {
    private static final IntPredicate STAR = c -> c != '/';
    private static final IntPredicate TREE = c -> true;
    private static final IntPredicate PREFIX = c -> c == '/';
    private final List<IntPredicate> tokens = new ArrayList<>();

    static List<GlobMatcher> compile(String field, List<String> patterns) throws IOException {
        var result = new ArrayList<GlobMatcher>();
        for (String pattern : patterns) {
            try {
                result.add(new GlobMatcher(pattern.toLowerCase(Locale.ROOT)));
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid glob in " + field + " '" + pattern + "': " + e.getMessage(), e);
            }
        }
        return result;
    }

    private GlobMatcher(String pattern) {
        if (pattern.isEmpty()) throw new IllegalArgumentException("empty pattern");
        if (pattern.endsWith("/")) pattern += "**";
        int[] chars = pattern.codePoints().toArray();
        for (int i = 0; i < chars.length; i++) {
            int ch = chars[i];
            if (ch == '*') {
                if (i + 1 < chars.length && chars[i + 1] == '*' && (i == 0 || chars[i - 1] == '/')
                        && (i + 2 == chars.length || chars[i + 2] == '/')) {
                    i++;
                    if (i + 1 == chars.length) tokens.add(TREE);
                    else {
                        tokens.add(PREFIX);
                        i++;
                    }
                } else tokens.add(STAR);
            } else if (ch == '?') {
                tokens.add(c -> c != '/');
            } else if (ch == '[') {
                StringBuilder cls = new StringBuilder("[");
                if (++i < chars.length && chars[i] == '!') {
                    cls.append('^');
                    i++;
                }
                for (; i < chars.length && chars[i] != ']'; i++) {
                    if (chars[i] == '-') cls.append('-');
                    else {
                        if (chars[i] == '\\' && ++i == chars.length) break;
                        cls.append("\\x{").append(Integer.toHexString(chars[i])).append('}');
                    }
                }
                if (i == chars.length) throw new IllegalArgumentException("unclosed character class");
                Pattern range = Pattern.compile(cls.append(']').toString());
                tokens.add(c -> c != '/' && range.matcher(Character.toString(c)).matches());
            } else {
                if (ch == '\\' && ++i == chars.length) throw new IllegalArgumentException("dangling escape");
                int literal = chars[i];
                tokens.add(c -> c == literal);
            }
        }
    }

    // reachable[i] means that the tokens processed so far match exactly the first i code points.
    boolean matches(String path) {
        int[] chars = path.toLowerCase(Locale.ROOT).codePoints().toArray();
        boolean[] reachable = new boolean[chars.length + 1];
        reachable[0] = true;
        for (IntPredicate token : tokens) {
            if (token == STAR || token == TREE || token == PREFIX) {
                boolean active = false;
                for (int i = 0; i < chars.length; i++) {
                    active = (active || reachable[i]) && (token != STAR || chars[i] != '/');
                    reachable[i + 1] |= active && token.test(chars[i]);
                }
            } else {
                for (int i = chars.length; i > 0; i--)
                    reachable[i] = reachable[i - 1] && token.test(chars[i - 1]);
                reachable[0] = false;
            }
        }
        return reachable[chars.length];
    }
}
