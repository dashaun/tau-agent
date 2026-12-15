package dev.tau.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(value = Resources.SYSTEM_PROPERTIES, mode = ResourceAccessMode.READ)
class BuildVersionTests {

    @TempDir
    static Path classes;

    @TempDir
    Path repo;

    @BeforeAll
    static void compileBuildScriptOnce() {
        int result = ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-d", classes.toString(), ".mvn/BuildVersion.java");
        assertThat(result).isZero();
    }

    @Test
    void usesThePomFallbackWithoutGitHistoryOrReleaseTags() throws Exception {
        assertThat(version()).isEqualTo("0.1.0-SNAPSHOT");
        init();
        run("git", "tag", "v1.0.0-rc1");
        run("git", "commit", "--allow-empty", "-m", "Unrelated release");
        run("git", "tag", "v9.0.0");
        run("git", "checkout", "-q", "HEAD^");
        assertThat(version()).isEqualTo("0.1.0-SNAPSHOT");
    }

    @Test
    void onlyCleanReleaseCommitsGetTheExactVersion() throws Exception {
        init();
        run("git", "tag", "-a", "v1.2.9", "-m", "Release");
        assertThat(version()).isEqualTo("1.2.9");

        Files.writeString(repo.resolve("source"), "changed");
        assertThat(version()).isEqualTo("1.2.10-SNAPSHOT");
        run("git", "commit", "-am", "Next change");
        run("git", "tag", "v2.0.0-rc1");
        assertThat(version()).isEqualTo("1.2.10-SNAPSHOT");

        run("git", "tag", "1.2.10");
        assertThat(version()).isEqualTo("1.2.10");
        run("git", "commit", "--allow-empty", "-m", "After release");
        assertThat(version()).isEqualTo("1.2.11-SNAPSHOT");
    }

    private void init() throws Exception {
        run("git", "init", "-q");
        run("git", "config", "user.name", "Test");
        run("git", "config", "user.email", "test@example.com");
        run("git", "config", "commit.gpgSign", "false");
        run("git", "config", "tag.gpgSign", "false");
        Files.writeString(repo.resolve("source"), "initial");
        run("git", "add", "source");
        run("git", "commit", "-m", "Initial");
    }

    private String version() throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        return run(java.toString(), "-cp", classes.toString(), "BuildVersion", "0.1.0-SNAPSHOT");
    }

    private String run(String... command) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(command).directory(repo.toFile());
        builder.environment().keySet().removeIf(key -> key.startsWith("GIT_"));
        Process process = builder.redirectError(ProcessBuilder.Redirect.INHERIT).start();
        String output = process.inputReader().readAllAsString().trim();
        assertThat(process.waitFor()).as("%s: %s", String.join(" ", command), output).isZero();
        return output;
    }
}
