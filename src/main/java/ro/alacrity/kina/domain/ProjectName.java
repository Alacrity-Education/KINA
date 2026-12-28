package ro.alacrity.kina.domain;

import java.util.Locale;

/**
 * The name of the project a request is for (DESIGN.md 3.9 "Audit log"): free text, trimmed, inner whitespace
 * collapsed to one space, at most {@value #MAX_LENGTH} characters, no control characters. {@code display} is the
 * normalised spelling, {@code key} its lower case (grouping and filtering). It is recorded in the audit log only and
 * never reaches the search: no cache key, parser, ranker or field index sees it.
 */
public record ProjectName(String display, String key) {

    public static final int MAX_LENGTH = 100;

    public ProjectName {
        if (display == null || display.isBlank() || key == null || key.isBlank()) {
            throw new IllegalArgumentException("project must not be blank");
        }
    }

    /**
     * The normalised project, null when {@code raw} is null or blank.
     *
     * @throws IllegalArgumentException when it is longer than {@value #MAX_LENGTH} characters or holds a control
     *                                  character
     */
    public static ProjectName parse(String raw) {
        if (raw == null) {
            return null;
        }
        StringBuilder out = new StringBuilder(raw.length());
        boolean space = false;
        for (int i = 0; i < raw.length(); ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            boolean control = Character.isISOControl(cp) && "\t\n\u000B\f\r".indexOf(cp) < 0;
            if (!control && (Character.isWhitespace(cp) || Character.isSpaceChar(cp))) {
                space = !out.isEmpty();
                continue;
            }
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT) {
                throw new IllegalArgumentException("project must not contain control characters");
            }
            if (space) {
                out.append(' ');
                space = false;
            }
            out.appendCodePoint(cp);
        }
        if (out.isEmpty()) {
            return null;
        }
        String display = out.toString();
        if (display.codePointCount(0, display.length()) > MAX_LENGTH) {
            throw new IllegalArgumentException("project must be at most " + MAX_LENGTH + " characters");
        }
        return new ProjectName(display, display.toLowerCase(Locale.ROOT));
    }

    /** The display spelling of {@code project}, null for null. */
    public static String displayOf(ProjectName project) {
        return project == null ? null : project.display();
    }
}
