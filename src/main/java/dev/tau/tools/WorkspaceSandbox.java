package dev.tau.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Enforces strict filesystem sandboxing within the active workspace directory and any
 * explicitly configured additional allowed roots (e.g. a shared memory vault).
 * Rejects path traversal attempts and symlink escapes outside all allowed roots.
 */
public final class WorkspaceSandbox {

    private static final int MAX_SYMLINK_HOPS = 16;

    private final Path root;
    private final List<Path> allowedRoots;

    public WorkspaceSandbox(Path workspaceRoot) {
        this(workspaceRoot, List.of());
    }

    public WorkspaceSandbox(Path workspaceRoot, List<Path> additionalAllowedRoots) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        Path normalizedRoot = workspaceRoot.toAbsolutePath().normalize();
        this.root = canonicalizeLenient(normalizedRoot);

        if (additionalAllowedRoots == null || additionalAllowedRoots.isEmpty()) {
            this.allowedRoots = List.of();
        } else {
            Set<Path> unique = new LinkedHashSet<>();
            for (Path candidate : additionalAllowedRoots) {
                if (candidate == null) {
                    continue;
                }
                Path normalized = candidate.isAbsolute()
                        ? candidate.normalize()
                        : this.root.resolve(candidate).normalize();
                Path canonical = canonicalizeLenient(normalized);
                if (!canonical.equals(this.root)) {
                    unique.add(canonical);
                }
            }
            this.allowedRoots = List.copyOf(unique);
        }
    }

    public Path root() {
        return this.root;
    }

    /**
     * Returns additional explicitly allowed roots beyond {@link #root()}.
     */
    public List<Path> allowedRoots() {
        return this.allowedRoots;
    }

    /**
     * Returns {@code true} if the given path resides within the primary workspace root
     * (as opposed to an additional allowed root).
     */
    public boolean isWithinWorkspace(Path path) {
        if (path == null) {
            return false;
        }
        return path.toAbsolutePath().normalize().startsWith(this.root);
    }

    /**
     * Resolves a user- or model-supplied path strictly within the workspace root or one of
     * the configured {@link #allowedRoots()}. Supports leading {@code ~} home expansion.
     *
     * @param inputPath relative or absolute path string (blank/null resolves to root when allowBlank is true)
     * @param allowBlank whether null/blank maps to the workspace root
     * @return canonicalized path verified to remain inside {@link #root()} or {@link #allowedRoots()}
     * @throws SecurityException if the target escapes all allowed roots
     * @throws IllegalArgumentException if path is blank when not allowed
     */
    public Path resolveSafe(String inputPath, boolean allowBlank) {
        if (inputPath == null || inputPath.isBlank()) {
            if (allowBlank) {
                return this.root;
            }
            throw new IllegalArgumentException("Path must not be empty.");
        }

        Path candidate = expandUserHome(inputPath);
        Path resolved = candidate.isAbsolute()
                ? candidate.normalize()
                : this.root.resolve(candidate).normalize();

        Path canonical;
        try {
            canonical = resolveCanonical(resolved);
        } catch (IOException ex) {
            throw new SecurityException(
                    "Unable to verify real path for '%s': %s".formatted(inputPath, ex.getMessage()), ex);
        }

        if (!isWithinAnyAllowedRoot(canonical)) {
            if (isWithinAnyAllowedRoot(resolved) || hasAllowedAncestor(resolved)) {
                throw new SecurityException(formatSymlinkDeniedMessage(inputPath));
            }
            throw new SecurityException(formatEscapeDeniedMessage(inputPath));
        }

        return canonical;
    }

    public Path resolveSafe(String inputPath) {
        return resolveSafe(inputPath, false);
    }

    public String relativize(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        if (normalized.equals(this.root)) {
            return ".";
        }
        if (normalized.startsWith(this.root)) {
            return this.root.relativize(normalized).toString().replace('\\', '/');
        }
        return normalized.toString();
    }

    /**
     * Expands a leading {@code ~} (or {@code ~/} / {@code ~\}) to {@code user.home}.
     */
    public static Path expandUserHome(String rawPath) {
        Objects.requireNonNull(rawPath, "rawPath must not be null");
        if (rawPath.equals("~") || rawPath.startsWith("~/") || rawPath.startsWith("~\\")) {
            String userHome = System.getProperty("user.home");
            if (userHome != null && !userHome.isBlank()) {
                Path home = Path.of(userHome);
                if (rawPath.length() == 1) {
                    return home;
                }
                return home.resolve(rawPath.substring(2));
            }
        }
        return Path.of(rawPath);
    }

    private boolean hasAllowedAncestor(Path resolved) {
        Path parent = resolved.getParent();
        while (parent != null) {
            if (Files.exists(parent)) {
                try {
                    if (isWithinAnyAllowedRoot(parent.toRealPath())) {
                        return true;
                    }
                } catch (IOException ignored) {
                    // Continue walking up
                }
            }
            parent = parent.getParent();
        }
        return false;
    }

    private boolean isWithinAnyAllowedRoot(Path path) {
        if (path.startsWith(this.root)) {
            return true;
        }
        for (Path allowed : this.allowedRoots) {
            if (path.startsWith(allowed)) {
                return true;
            }
        }
        return false;
    }

    private String formatEscapeDeniedMessage(String inputPath) {
        if (this.allowedRoots.isEmpty()) {
            return "Access denied: path '%s' escapes workspace root '%s'".formatted(inputPath, this.root);
        }
        return "Access denied: path '%s' escapes workspace root '%s' and allowed roots %s"
                .formatted(inputPath, this.root, this.allowedRoots);
    }

    private String formatSymlinkDeniedMessage(String inputPath) {
        if (this.allowedRoots.isEmpty()) {
            return "Access denied: path '%s' resolves via symlink outside workspace root '%s'"
                    .formatted(inputPath, this.root);
        }
        return "Access denied: path '%s' resolves via symlink outside workspace root '%s' and allowed roots %s"
                .formatted(inputPath, this.root, this.allowedRoots);
    }

    private static Path canonicalizeLenient(Path path) {
        try {
            return resolveCanonical(path);
        } catch (IOException ignored) {
            return path;
        }
    }

    private static Path resolveCanonical(Path path) throws IOException {
        Path candidate = path.toAbsolutePath().normalize();
        for (int hop = 0; hop < MAX_SYMLINK_HOPS; hop++) {
            Path current = candidate;
            while (current != null && !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                current = current.getParent();
            }
            if (current == null) {
                return candidate;
            }
            Path remainder = current.equals(candidate) ? null : current.relativize(candidate);
            if (Files.isSymbolicLink(current) && !Files.exists(current)) {
                Path linkTarget = Files.readSymbolicLink(current);
                Path base = current.getParent();
                Path realBase = base != null ? base.toRealPath() : null;
                Path next = realBase != null ? realBase.resolve(linkTarget) : linkTarget;
                if (remainder != null) {
                    next = next.resolve(remainder);
                }
                candidate = next.toAbsolutePath().normalize();
                continue;
            }
            Path realExisting = current.toRealPath();
            return remainder == null ? realExisting : realExisting.resolve(remainder).normalize();
        }
        throw new IOException("Too many levels of symbolic links");
    }
}
