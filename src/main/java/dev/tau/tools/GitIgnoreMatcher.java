package dev.tau.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Minimal {@code .gitignore} support for Tau's file traversal and search tools.
 *
 * <p>Supports the common subset of gitignore syntax: comments, blank lines, negation with
 * {@code !}, directory-only rules with a trailing {@code /}, leading-{@code /} anchoring,
 * and {@code *}, {@code ?}, and {@code **} globs. Rules in a nested {@code .gitignore}
 * override outer ones, matching git's innermost-wins precedence.
 */
public final class GitIgnoreMatcher {

    /** Outcome of testing one matcher against a path. */
    public enum Verdict {
        IGNORE,
        ALLOW,
        NO_OPINION
    }

    private record Rule(Pattern pattern, boolean negated, boolean dirOnly) {}

    private final List<Rule> rules;

    private GitIgnoreMatcher(List<Rule> rules) {
        this.rules = rules;
    }

    public static GitIgnoreMatcher empty() {
        return new GitIgnoreMatcher(List.of());
    }

    /**
     * Parses the given {@code .gitignore} file. Returns an empty matcher when the file is
     * missing or unreadable.
     */
    public static GitIgnoreMatcher load(Path gitignoreFile) {
        if (gitignoreFile == null || !Files.isRegularFile(gitignoreFile)) {
            return empty();
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(gitignoreFile);
        } catch (IOException ex) {
            return empty();
        }
        List<Rule> parsed = new ArrayList<>();
        for (String line : lines) {
            Rule rule = parseLine(line);
            if (rule != null) {
                parsed.add(rule);
            }
        }
        return new GitIgnoreMatcher(List.copyOf(parsed));
    }

    public boolean isEmpty() {
        return rules.isEmpty();
    }

    /**
     * Tests a workspace-relative path (slash-separated, no leading {@code ./}) against this
     * matcher's rules. Like git, the last matching rule wins, so a later {@code !} negation
     * can reinstate an earlier ignore. Innermost-first evaluation is the caller's
     * responsibility; this method returns {@link Verdict#NO_OPINION} when no rule matches.
     */
    public Verdict check(String relativePath, boolean isDirectory) {
        if (relativePath == null || relativePath.isBlank() || ".".equals(relativePath)) {
            return Verdict.NO_OPINION;
        }
        String normalized = relativePath.startsWith("./") ? relativePath.substring(2) : relativePath;
        Verdict verdict = Verdict.NO_OPINION;
        for (Rule rule : rules) {
            if (rule.dirOnly() && !isDirectory) {
                continue;
            }
            if (rule.pattern().matcher(normalized).matches()) {
                verdict = rule.negated() ? Verdict.ALLOW : Verdict.IGNORE;
            }
        }
        return verdict;
    }

    public boolean isIgnored(String relativePath, boolean isDirectory) {
        return check(relativePath, isDirectory) == Verdict.IGNORE;
    }

    private static Rule parseLine(String rawLine) {
        String line = rawLine.strip();
        if (line.isEmpty() || line.startsWith("#")) {
            return null;
        }
        boolean negated = false;
        if (line.startsWith("!")) {
            negated = true;
            line = line.substring(1).strip();
            if (line.isEmpty()) {
                return null;
            }
        }
        boolean dirOnly = line.endsWith("/");
        if (dirOnly) {
            line = line.substring(0, line.length() - 1);
        }
        boolean anchored = line.startsWith("/");
        if (anchored) {
            line = line.substring(1);
        }
        if (line.isEmpty()) {
            return null;
        }
        // A leading slash or an interior slash anchors the pattern to the .gitignore's
        // directory; otherwise it matches at any depth.
        boolean containsInteriorSlash = line.indexOf('/') >= 0;
        String regexBody = buildRegex(line);
        if (regexBody == null) {
            return null;
        }
        String fullRegex = (anchored || containsInteriorSlash)
                ? "^" + regexBody + "$"
                : "(?:.*/)?" + regexBody + "$";
        try {
            return new Rule(Pattern.compile(fullRegex), negated, dirOnly);
        } catch (PatternSyntaxException ex) {
            return null;
        }
    }

    /**
     * Converts a gitignore glob into a regex body. {@code **} matches across path separators;
     * {@code *} and {@code ?} do not.
     */
    private static String buildRegex(String pattern) {
        StringBuilder regex = new StringBuilder();
        int i = 0;
        int len = pattern.length();
        while (i < len) {
            char c = pattern.charAt(i);
            if (c == '*') {
                int stars = 1;
                while (i + stars < len && pattern.charAt(i + stars) == '*') {
                    stars++;
                }
                if (stars >= 2) {
                    // "**/" matches zero or more leading path segments.
                    if (i + stars < len && pattern.charAt(i + stars) == '/') {
                        regex.append("(?:[^/]+/)*");
                        i += stars + 1;
                        continue;
                    }
                    regex.append(".*");
                } else {
                    regex.append("[^/]*");
                }
                i += stars;
                continue;
            }
            if (c == '?') {
                regex.append("[^/]");
                i++;
                continue;
            }
            if (c == '/') {
                // Collapse duplicate slashes.
                if (!regex.isEmpty() && regex.charAt(regex.length() - 1) != '/') {
                    regex.append('/');
                }
                i++;
                continue;
            }
            regex.append(Pattern.quote(String.valueOf(c)));
            i++;
        }
        String body = regex.toString();
        while (body.endsWith("/")) {
            body = body.substring(0, body.length() - 1);
        }
        return body.isEmpty() ? null : body;
    }
}