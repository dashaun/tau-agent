package dev.tau.cli;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tau.agent.AgentSession.ApprovalMode;
import java.nio.file.Path;
import java.util.List;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStyle;
import org.junit.jupiter.api.Test;

class FooterStateTests {

    @Test
    void formatsTokenCountsAndContextPercentage() {
        assertThat(FooterState.formatTokenCount(0)).isEqualTo("0");
        assertThat(FooterState.formatTokenCount(840)).isEqualTo("840");
        assertThat(FooterState.formatTokenCount(1_000)).isEqualTo("1k");
        assertThat(FooterState.formatTokenCount(12_400)).isEqualTo("12.4k");
        assertThat(FooterState.formatTokenCount(200_000)).isEqualTo("200k");
        assertThat(FooterState.formatTokenCount(1_000_000)).isEqualTo("1M");
        assertThat(FooterState.formatTokenCount(1_250_000)).isEqualTo("1.3M");

        FooterState normal = footer(12_400, ApprovalMode.AUTO_APPROVE);
        assertThat(normal.contextPercent()).isEqualTo(6);
        assertThat(normal.formattedContext()).isEqualTo("12.4k/200k (6%)");
        assertThat(footer(250_000, ApprovalMode.ASK_ALWAYS).contextPercent()).isEqualTo(100);
    }

    @Test
    void abbreviatesCwdWithHomeTildeAndMiddleEllipsis() {
        Path project = Path.of("/Users/developer/projects/tau-agent");
        assertThat(FooterState.abbreviateCwd(project, "/Users/developer", 80)).isEqualTo("~/projects/tau-agent");
        assertThat(FooterState.abbreviateCwd(Path.of("/Users/developer"), "/Users/developer", 80)).isEqualTo("~");
        assertThat(FooterState.abbreviateCwd(project, "/Users/developer", 16)).startsWith("~/...").hasSize(16);
    }

    @Test
    void rendersSingleRowAndWrapsCleanlyOnNarrowTerminals() {
        List<AttributedString> wide = footer(12_400, ApprovalMode.AUTO_APPROVE).renderFooter(120, "/Users/developer");
        assertThat(wide).hasSize(1);
        assertThat(wide.getFirst().columnLength()).isLessThanOrEqualTo(120);
        assertThat(wide.getFirst().toString())
                .contains("claude-sonnet-4-6")
                .contains("12.4k/200k (6%)")
                .contains("~/projects/tau-agent")
                .contains("a1b2c3d4")
                .contains("auto-approve");

        List<AttributedString> narrow = footer(150_000, ApprovalMode.ASK_ALWAYS).renderFooter(65, "/Users/developer");
        assertThat(narrow).hasSize(2);
        assertThat(narrow.get(0).columnLength()).isLessThanOrEqualTo(65);
        assertThat(narrow.get(1).columnLength()).isLessThanOrEqualTo(65);
        assertThat(narrow.get(0) + "\n" + narrow.get(1))
                .contains("claude-sonnet-4-6")
                .contains("150k/200k (75%)")
                .contains("ask-always")
                .contains("tau-agent")
                .contains("a1b2c3d4");
    }

    @Test
    void highlightsHighContextUsageInRedAndAskAlwaysInGreen() {
        AttributedString row = footer(190_000, ApprovalMode.ASK_ALWAYS).renderFooter(120, "/Users/developer").getFirst();
        String text = row.toString();

        assertThat(row.styleAt(text.indexOf("190k/200k (95%)")))
                .isEqualTo(AttributedStyle.DEFAULT.bold().foreground(AttributedStyle.RED));
        assertThat(row.styleAt(text.indexOf("ask-always")))
                .isEqualTo(AttributedStyle.DEFAULT.bold().foreground(AttributedStyle.GREEN));
    }

    @Test
    void rendersAnimatedSpringGreenActivityStatusInFooter() {
        FooterState base = footer(24_000, ApprovalMode.AUTO_APPROVE);
        String frame0 = FooterState.formatActivityStatus("thinking...", 0);
        String frame1 = FooterState.formatActivityStatus("thinking...", 1);
        assertThat(frame0).startsWith("⠋ thinking...").contains("(Esc cancel)");
        assertThat(frame1).startsWith("⠙ thinking...").contains("(Esc cancel)");

        List<AttributedString> wide = base.withActivityStatus(frame0).renderFooter(140, "/Users/developer");
        assertThat(wide).hasSize(1);
        String wideText = wide.getFirst().toString();
        assertThat(wideText).contains("⠋ thinking...").contains("(Esc cancel)").contains("24k/200k (12%)");
        assertThat(wide.getFirst().styleAt(wideText.indexOf('⠋')))
                .isEqualTo(AttributedStyle.DEFAULT.bold().foreground(109, 179, 63));

        List<AttributedString> narrow = base.withActivityStatus(frame1).renderFooter(75, "/Users/developer");
        assertThat(narrow).hasSize(2);
        assertThat(narrow.get(0).toString()).contains("⠙ thinking...").contains("24k/200k (12%)");
        assertThat(narrow.get(1).toString()).contains("a1b2c3d4").contains("auto-approve");
    }

    private static FooterState footer(long tokensUsed, ApprovalMode mode) {
        return new FooterState(
                "claude-sonnet-4-6",
                tokensUsed,
                200_000,
                Path.of("/Users/developer/projects/tau-agent"),
                "a1b2c3d4-9999-0000",
                mode);
    }
}
