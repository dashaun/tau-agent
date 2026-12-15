import java.io.IOException;
import java.lang.module.ModuleDescriptor.Version;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Run by Maven in Java source-file mode. Git is never needed by the installed CLI. */
class BuildVersion {
    public static void main(String[] args) throws InterruptedException {
        String fallback = args[0];
        try {
            System.out.print(Files.exists(Path.of(".git")) ? version(fallback) : fallback);
        } catch (IOException unavailable) {
            System.out.print(fallback);
        }
    }

    private static String version(String fallback) throws IOException, InterruptedException {
        String release = latestTag("--points-at");
        if (release != null && git("status", "--porcelain").isBlank()) {
            return release;
        }
        String base = latestTag("--merged");
        if (base == null) {
            return fallback;
        }
        int patch = base.lastIndexOf('.') + 1;
        return base.substring(0, patch) + new BigInteger(base.substring(patch)).add(BigInteger.ONE) + "-SNAPSHOT";
    }

    private static String latestTag(String filter) throws IOException, InterruptedException {
        return git("tag", filter, "HEAD").lines()
                .filter(tag -> tag.matches("v?[0-9]+\\.[0-9]+\\.[0-9]+"))
                .map(tag -> tag.replaceFirst("^v", ""))
                .map(Version::parse)
                .max(Version::compareTo)
                .map(Version::toString)
                .orElse(null);
    }

    private static String git(String... args) throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder("git", "--no-optional-locks");
        builder.command().addAll(Arrays.asList(args));
        Process process = builder.redirectError(ProcessBuilder.Redirect.DISCARD).start();
        String output = process.inputReader().readAllAsString();
        if (process.waitFor() != 0) {
            throw new IOException("Cannot read Git history");
        }
        return output;
    }
}
