package dev.tau.tools;

import java.util.ArrayList;
import java.util.List;

/**
 * Small dependency-free unified diff generator used for approval previews of mutating file
 * tools. Produces standard {@code --- a/... / +++ b/...} output with {@code @@} hunk headers.
 */
public final class UnifiedDiff {

    public static final int DEFAULT_CONTEXT = 3;

    /** Guard against pathological DP sizes; larger inputs degrade to a single replacement block. */
    private static final int MAX_DP_CELLS = 4_000_000;

    private static final int EQUAL = 0;
    private static final int DELETE = 1;
    private static final int INSERT = 2;

    private UnifiedDiff() {}

    public static String unifiedDiff(String oldLabel, String newLabel, String oldText, String newText) {
        return unifiedDiff(oldLabel, newLabel, oldText, newText, DEFAULT_CONTEXT);
    }

    /**
     * Returns the unified diff between {@code oldText} and {@code newText}, or an empty string
     * when both sides are identical.
     */
    public static String unifiedDiff(String oldLabel, String newLabel, String oldText, String newText, int context) {
        List<String> oldLines = splitLines(oldText);
        List<String> newLines = splitLines(newText);
        if (oldLines.equals(newLines)) {
            return "";
        }

        // Trim the common prefix and suffix so the DP only covers the interesting middle.
        int prefix = 0;
        int maxPrefix = Math.min(oldLines.size(), newLines.size());
        while (prefix < maxPrefix && oldLines.get(prefix).equals(newLines.get(prefix))) {
            prefix++;
        }
        int suffix = 0;
        while (suffix < maxPrefix - prefix
                && oldLines.get(oldLines.size() - 1 - suffix).equals(newLines.get(newLines.size() - 1 - suffix))) {
            suffix++;
        }

        List<String> oldMid = oldLines.subList(prefix, oldLines.size() - suffix);
        List<String> newMid = newLines.subList(prefix, newLines.size() - suffix);

        List<int[]> middleOps = buildOps(oldMid, newMid);

        // Splice prefix/suffix equal runs around the middle ops into one flat op list.
        List<int[]> ops = new ArrayList<>(middleOps.size() + prefix + suffix);
        for (int i = 0; i < prefix; i++) {
            ops.add(new int[] {EQUAL, i, i});
        }
        int oldIndex = prefix;
        int newIndex = prefix;
        for (int[] op : middleOps) {
            switch (op[0]) {
                case EQUAL -> {
                    ops.add(new int[] {EQUAL, oldIndex, newIndex});
                    oldIndex++;
                    newIndex++;
                }
                case DELETE -> {
                    ops.add(new int[] {DELETE, oldIndex, -1});
                    oldIndex++;
                }
                case INSERT -> {
                    ops.add(new int[] {INSERT, -1, newIndex});
                    newIndex++;
                }
                default -> throw new IllegalStateException("Unknown op " + op[0]);
            }
        }
        // Trailing equal lines trimmed off the middle were never emitted; splice them back in
        // so hunk context and line counts stay correct.
        for (int s = 0; s < suffix; s++) {
            ops.add(new int[] {EQUAL, oldLines.size() - suffix + s, newLines.size() - suffix + s});
        }

        StringBuilder sb = new StringBuilder();
        sb.append("--- ").append(oldLabel).append('\n');
        sb.append("+++ ").append(newLabel).append('\n');
        appendHunks(sb, ops, oldLines, newLines, context);
        return sb.toString();
    }

    private static List<int[]> buildOps(List<String> oldMid, List<String> newMid) {
        int n = oldMid.size();
        int m = newMid.size();
        if (n == 0 && m == 0) {
            return List.of();
        }
        if ((long) (n + 1) * (m + 1) > MAX_DP_CELLS) {
            List<int[]> fallback = new ArrayList<>(n + m);
            for (int i = 0; i < n; i++) {
                fallback.add(new int[] {DELETE, i, -1});
            }
            for (int j = 0; j < m; j++) {
                fallback.add(new int[] {INSERT, -1, j});
            }
            return fallback;
        }

        int[][] dp = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                dp[i][j] = oldMid.get(i).equals(newMid.get(j))
                        ? dp[i + 1][j + 1] + 1
                        : Math.max(dp[i + 1][j], dp[i][j + 1]);
            }
        }
        List<int[]> ops = new ArrayList<>(n + m);
        int i = 0;
        int j = 0;
        while (i < n && j < m) {
            if (oldMid.get(i).equals(newMid.get(j))) {
                ops.add(new int[] {EQUAL, i, j});
                i++;
                j++;
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                ops.add(new int[] {DELETE, i, -1});
                i++;
            } else {
                ops.add(new int[] {INSERT, -1, j});
                j++;
            }
        }
        while (i < n) {
            ops.add(new int[] {DELETE, i, -1});
            i++;
        }
        while (j < m) {
            ops.add(new int[] {INSERT, -1, j});
            j++;
        }
        return ops;
    }

    private static void appendHunks(
            StringBuilder sb, List<int[]> ops, List<String> oldLines, List<String> newLines, int context) {

        int total = ops.size();
        // Collect runs of non-equal ops ("change groups").
        List<int[]> groups = new ArrayList<>();
        int i = 0;
        while (i < total) {
            if (ops.get(i)[0] != EQUAL) {
                int start = i;
                while (i < total && ops.get(i)[0] != EQUAL) {
                    i++;
                }
                groups.add(new int[] {start, i});
            } else {
                i++;
            }
        }
        if (groups.isEmpty()) {
            return;
        }

        // Merge groups separated by at most 2*context equal lines into single hunks.
        List<int[]> regions = new ArrayList<>();
        int[] current = groups.getFirst();
        for (int g = 1; g < groups.size(); g++) {
            int[] next = groups.get(g);
            if (next[0] - current[1] <= 2 * context) {
                current = new int[] {current[0], next[1]};
            } else {
                regions.add(current);
                current = next;
            }
        }
        regions.add(current);

        for (int[] region : regions) {
            int hunkStart = Math.max(0, region[0] - context);
            int hunkEnd = Math.min(total, region[1] + context);

            int aLine = 1;
            int bLine = 1;
            for (int k = 0; k < hunkStart; k++) {
                if (ops.get(k)[0] != INSERT) {
                    aLine++;
                }
                if (ops.get(k)[0] != DELETE) {
                    bLine++;
                }
            }
            int aLen = 0;
            int bLen = 0;
            for (int k = hunkStart; k < hunkEnd; k++) {
                switch (ops.get(k)[0]) {
                    case EQUAL -> {
                        aLen++;
                        bLen++;
                    }
                    case DELETE -> aLen++;
                    case INSERT -> bLen++;
                    default -> throw new IllegalStateException("Unknown op");
                }
            }
            int displayA = aLen == 0 ? Math.max(0, aLine - 1) : aLine;
            int displayB = bLen == 0 ? Math.max(0, bLine - 1) : bLine;
            sb.append("@@ -").append(displayA).append(',').append(aLen)
                    .append(" +").append(displayB).append(',').append(bLen)
                    .append(" @@\n");
            for (int k = hunkStart; k < hunkEnd; k++) {
                int[] op = ops.get(k);
                switch (op[0]) {
                    case EQUAL -> sb.append(' ').append(oldLines.get(op[1])).append('\n');
                    case DELETE -> sb.append('-').append(oldLines.get(op[1])).append('\n');
                    case INSERT -> sb.append('+').append(newLines.get(op[2])).append('\n');
                    default -> throw new IllegalStateException("Unknown op");
                }
            }
        }
    }

    private static List<String> splitLines(String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        String[] parts = text.split("\n", -1);
        List<String> lines = new ArrayList<>(parts.length);
        for (String part : parts) {
            lines.add(part);
        }
        if (lines.size() > 1 && lines.getLast().isEmpty()) {
            // Text ended with a newline; the trailing empty segment is not a real line.
            lines.removeLast();
        }
        return lines;
    }
}