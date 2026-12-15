package dev.tau.cli;

import dev.tau.tools.WorkspaceSandbox;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Expands {@code @path} mentions in user prompts into inline file or directory attachments so
 * the model sees the content without an extra tool round-trip. Mentions that do not resolve to
 * a readable file or directory inside the sandbox are left untouched in the prompt.
 */
public final class PathMentions {

    private static final Pattern MENTION = Pattern.compile("@[^\\s@]+");
    private static final int MAX_FILE_BYTES = 200_000;
    private static final int MAX_TOTAL_BYTES = 500_000;
    private static final int MAX_DIR_ENTRIES = 200;

    private final WorkspaceSandbox sandbox;

    public PathMentions(WorkspaceSandbox sandbox) {
        this.sandbox = sandbox;
    }

    /**
     * Returns the prompt with every resolvable {@code @path} token replaced by its attachment
     * block. Unresolvable tokens (missing, binary, or outside the sandbox) remain verbatim.
     */
    public String expand(String prompt) {
        if (sandbox == null || prompt == null || prompt.indexOf('@') < 0) {
            return prompt;
        }
        Matcher matcher = MENTION.matcher(prompt);
        StringBuilder expanded = new StringBuilder(prompt.length());
        int last = 0;
        int attachedBytes = 0;
        while (matcher.find()) {
            String attachment = renderMention(matcher.group().substring(1));
            if (attachment == null || attachedBytes + attachment.length() > MAX_TOTAL_BYTES) {
                continue;
            }
            attachedBytes += attachment.length();
            expanded.append(prompt, last, matcher.start()).append(attachment);
            last = matcher.end();
        }
        expanded.append(prompt, last, prompt.length());
        return expanded.toString();
    }

    private String renderMention(String mention) {
        Path target;
        try {
            target = sandbox.resolveSafe(mention);
        } catch (RuntimeException ex) {
            return null;
        }
        if (Files.isDirectory(target)) {
            return renderDirectory(mention, target);
        }
        if (!Files.isRegularFile(target)) {
            return null;
        }
        return renderFile(target);
    }

    private String renderFile(Path file) {
        String displayPath = sandbox.relativize(file);
        byte[] raw;
        try {
            raw = readLimited(file, MAX_FILE_BYTES + 1);
        } catch (IOException ex) {
            return null;
        }
        boolean truncated = raw.length > MAX_FILE_BYTES;
        byte[] contentBytes = truncated ? Arrays.copyOf(raw, MAX_FILE_BYTES) : raw;
        String content = new String(contentBytes, StandardCharsets.UTF_8);
        if (content.indexOf('\0') >= 0) {
            return "<attached-file path=\"%s\" note=\"binary file omitted\"/>".formatted(displayPath);
        }
        if (truncated) {
            return ("<attached-file path=\"%s\" note=\"truncated to %d bytes\">\n%s\n</attached-file>")
                    .formatted(displayPath, MAX_FILE_BYTES, content);
        }
        return ("<attached-file path=\"%s\">\n%s\n</attached-file>").formatted(displayPath, content);
    }

    private String renderDirectory(String mention, Path dir) {
        String displayPath = sandbox.relativize(dir);
        StringBuilder listing = new StringBuilder();
        int count = 0;
        try (Stream<Path> entries = Files.list(dir)) {
            List<Path> sorted = entries
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
            for (Path entry : sorted) {
                if (count >= MAX_DIR_ENTRIES) {
                    listing.append("... (truncated at ").append(MAX_DIR_ENTRIES).append(" entries)\n");
                    break;
                }
                String name = entry.getFileName().toString();
                listing.append(name).append(Files.isDirectory(entry) ? "/\n" : "\n");
                count++;
            }
        } catch (IOException ex) {
            return null;
        }
        return ("<attached-directory path=\"%s\">\n%s</attached-directory>")
                .formatted(displayPath, listing);
    }

    private static byte[] readLimited(Path file, int limit) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[limit];
            int read = in.readNBytes(buffer, 0, limit);
            return Arrays.copyOf(buffer, read);
        }
    }
}