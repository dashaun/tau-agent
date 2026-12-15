package dev.tau.tools;

import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Translates user-supplied shell-style glob filters into regular expressions for Tau's
 * {@code listFiles} and {@code searchText} tools.
 *
 * <p>Glob semantics are intentionally forgiving for path filtering:
 * <ul>
 *   <li>{@code *} matches any run of characters, including path separators.</li>
 *   <li>{@code **} also matches any run of characters (accepted for gitignore familiarity).</li>
 *   <li>{@code ?} matches exactly one character that is not a {@code /}.</li>
 *   <li>All other characters are matched literally.</li>
 * </ul>
 *
 * <p>Because {@code *} spans separators, a filter such as {@code *.java} matches
 * {@code src/main/java/Foo.java} at any depth.
 */
public final class GlobMatcher {

    private GlobMatcher() {}

    /**
     * Returns {@code true} when {@code path} (slash-separated, workspace-relative) matches
     * {@code glob}. An empty or blank {@code glob} matches everything.
     */
    public static boolean matches(String glob, String path) {
        if (glob == null || glob.isBlank()) {
            return true;
        }
        if (path == null) {
            return false;
        }
        String normalized = path.startsWith("./") ? path.substring(2) : path;
        Pattern pattern = compile(glob);
        if (pattern == null) {
            return false;
        }
        return pattern.matcher(normalized).matches();
    }

    /**
     * Compiles {@code glob} into an anchored regex, or returns {@code null} when the glob is
     * invalid. Results are cheap to recompute; callers filtering many paths may compile once.
     */
    public static Pattern compile(String glob) {
        if (glob == null || glob.isBlank()) {
            return null;
        }
        try {
            return Pattern.compile(toRegex(glob));
        } catch (PatternSyntaxException ex) {
            return null;
        }
    }

    private static String toRegex(String glob) {
        StringBuilder regex = new StringBuilder(glob.length() + 16);
        regex.append('^');
        int i = 0;
        int len = glob.length();
        while (i < len) {
            char c = glob.charAt(i);
            if (c == '*') {
                int stars = 1;
                while (i + stars < len && glob.charAt(i + stars) == '*') {
                    stars++;
                }
                // Both "*" and "**" span path separators for user-facing filtering.
                regex.append(".*");
                i += stars;
                continue;
            }
            if (c == '?') {
                regex.append("[^/]");
                i++;
                continue;
            }
            regex.append(Pattern.quote(String.valueOf(c)));
            i++;
        }
        regex.append('$');
        return regex.toString();
    }
}