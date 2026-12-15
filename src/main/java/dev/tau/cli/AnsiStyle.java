package dev.tau.cli;

/**
 * Lightweight ANSI escape helpers for crisp terminal rendering.
 */
public final class AnsiStyle {

    public static final String RESET = "\u001B[0m";
    public static final String BOLD = "\u001B[1m";
    public static final String DIM = "\u001B[2m";

    public static final String RED = "\u001B[31m";
    public static final String GREEN = "\u001B[32m";
    public static final String YELLOW = "\u001B[33m";
    public static final String MAGENTA = "\u001B[35m";
    public static final String CYAN = "\u001B[36m";
    public static final String BRIGHT_CYAN = "\u001B[96m";
    public static final String GRAY = "\u001B[90m";
    public static final String SPRING_GREEN = "\u001B[38;2;109;179;63m";
    public static final String SPRING_GREEN_SHADOW = "\u001B[38;2;67;120;37m";

    private AnsiStyle() {}

    public static String bold(String text) {
        return BOLD + text + RESET;
    }

    public static String dim(String text) {
        return DIM + text + RESET;
    }

    public static String gray(String text) {
        return GRAY + text + RESET;
    }

    public static String cyan(String text) {
        return CYAN + text + RESET;
    }

    public static String brightCyan(String text) {
        return BRIGHT_CYAN + text + RESET;
    }

    public static String green(String text) {
        return GREEN + text + RESET;
    }

    public static String yellow(String text) {
        return YELLOW + text + RESET;
    }

    public static String red(String text) {
        return RED + text + RESET;
    }

    public static String magenta(String text) {
        return MAGENTA + text + RESET;
    }

    public static String boldCyan(String text) {
        return BOLD + CYAN + text + RESET;
    }

    public static String boldYellow(String text) {
        return BOLD + YELLOW + text + RESET;
    }

    public static String boldGreen(String text) {
        return BOLD + GREEN + text + RESET;
    }

    public static String springGreen(String text) {
        return SPRING_GREEN + text + RESET;
    }

    public static String boldSpringGreen(String text) {
        return BOLD + SPRING_GREEN + text + RESET;
    }

    /**
     * Styles an ANSI block-art logo line in Spring Framework green ({@code #6db33f}) with
     * deeper Spring green shadow characters for box-drawing edges.
     */
    public static String styleAnsiLogoLine(String line) {
        if (line == null || line.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(line.length() * 2);
        int mode = 0; // 0 = plain, 1 = foreground block, 2 = shadow box-drawing
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            int nextMode;
            if (ch == '█' || ch == '▀' || ch == '▄' || ch == '▌' || ch == '▐') {
                nextMode = 1;
            } else if (ch == '╗' || ch == '╔' || ch == '═' || ch == '║' || ch == '╚' || ch == '╝') {
                nextMode = 2;
            } else {
                nextMode = 0;
            }
            if (nextMode != mode) {
                if (mode != 0) {
                    sb.append(RESET);
                }
                if (nextMode == 1) {
                    sb.append(BOLD).append(SPRING_GREEN);
                } else if (nextMode == 2) {
                    sb.append(SPRING_GREEN_SHADOW);
                }
                mode = nextMode;
            }
            sb.append(ch);
        }
        if (mode != 0) {
            sb.append(RESET);
        }
        return sb.toString();
    }
}
