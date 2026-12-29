package dev.dokimos.core.internal;

/**
 * Prepares text from a model, a tool or a server for messages that end up in the log of a CI system. Internal API.
 */
public final class LogTexts {

    private LogTexts() {}

    /**
     * Cuts a text and puts it on one line. Without line breaks and control characters, and without {@code ##}, it
     * cannot pose as a command of GitHub Actions or Azure Pipelines.
     *
     * @param value the value, written with {@code String.valueOf}
     * @param maxLength the most characters to keep
     * @return the text, with {@code ...} at the end if it was cut
     */
    public static String oneLine(Object value, int maxLength) {
        String text = String.valueOf(value);
        if (text.codePointCount(0, text.length()) > maxLength) {
            text = text.substring(0, text.offsetByCodePoints(0, maxLength)) + "...";
        }
        return text.replaceAll("[\\p{Cc}\\p{Cf}\\u2028\\u2029]+", " ").replaceAll("#(?=#)", "# ");
    }
}
