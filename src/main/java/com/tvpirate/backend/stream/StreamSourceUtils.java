package com.tvpirate.backend.stream;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Quality labels shared by the three replacement providers. */
final class StreamSourceUtils {

    private static final Pattern DIMENSIONS = Pattern.compile("(?i)^\\s*(\\d{3,4})\\s*[x×]\\s*(\\d{3,4})\\s*$");
    private static final Pattern HEIGHT = Pattern.compile("(?i)^\\s*(\\d{3,4})\\s*p?\\s*$");
    private static final Pattern EMBEDDED_HEIGHT = Pattern.compile("(?i)\\b(\\d{3,4})p\\b");

    private StreamSourceUtils() {
    }

    /** Turns a provider quality string into the frontend's "720p" / "auto" vocabulary. */
    static String normalizeQuality(String raw) {
        if (raw == null) return "auto";
        String value = raw.trim();
        if (value.isEmpty()) return "auto";
        if (value.equalsIgnoreCase("4k") || value.toLowerCase().matches(".*\\b4k\\b.*")
                || value.toLowerCase().matches(".*\\b2160p\\b.*")) {
            return "2160p";
        }
        Matcher dimensions = DIMENSIONS.matcher(value);
        if (dimensions.matches()) return Integer.parseInt(dimensions.group(2)) + "p";
        Matcher height = HEIGHT.matcher(value);
        if (height.matches()) return Integer.parseInt(height.group(1)) + "p";
        Matcher embedded = EMBEDDED_HEIGHT.matcher(value);
        if (embedded.find()) return Integer.parseInt(embedded.group(1)) + "p";
        return "auto";
    }

    /** Numeric height for ordering; unknown/auto sorts last. */
    static int qualityHeight(String quality) {
        if (quality == null) return Integer.MAX_VALUE;
        Matcher matcher = Pattern.compile("^(\\d{3,4})p$").matcher(quality.trim());
        return matcher.matches() ? Integer.parseInt(matcher.group(1)) : Integer.MAX_VALUE;
    }
}
