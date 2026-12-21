package io.jenkins.plugins.vault;

import com.datapipe.jenkins.vault.exception.VaultPluginException;
import io.github.jopenlibs.vault.json.JsonObject;
import io.github.jopenlibs.vault.json.JsonValue;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Plain-text templates for {@code vaultFile}: {@code {{name}}} is replaced by the
 * field {@code name} of the Vault data, {@code {{a|b}}} by the first of {@code a}
 * and {@code b} that exists. {@code {{?name}}} (or {@code {{?a|b}}}) is optional:
 * if the field is missing, the whole line it is on is left out. Nothing else is
 * interpreted (no Groovy, no escapes), so a template cannot run code on the controller.
 *
 * <p>A template written as an indented Groovy {@code '''...'''} string works as
 * expected: before the fields are filled in, {@link #stripIndent} removes the line
 * break after the opening quotes and the indentation all lines share.
 */
final class VaultTemplate {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{([^{}]*)}}");

    private VaultTemplate() {
    }

    /**
     * Renders {@code template} with the fields of {@code data}, line by line. Fails,
     * naming every required placeholder that has no field (never a value), if any is
     * missing, also on a line that a missing optional field leaves out.
     */
    static String render(String template, JsonObject data, String path) throws VaultPluginException {
        StringBuilder out = new StringBuilder();
        List<String> missing = new ArrayList<>();
        // Before filling in fields, so that values (e.g. a multi-line key) keep their own indentation.
        for (String line : lines(stripIndent(template))) {
            renderLine(line, data, out, missing);
        }
        if (!missing.isEmpty()) {
            throw new VaultPluginException(String.format(
                    "Template field(s) %s not found at Vault path '%s'", missing, path));
        }
        return out.toString();
    }

    /**
     * Like Groovy's {@code stripIndent()}: drops the first line if it is blank (the line
     * break after an opening {@code '''}), then removes the leading spaces and tabs all
     * non-blank lines share, compared as characters, so a tab never matches a space.
     * Blank lines (only spaces and tabs) do not count and become empty. Relative
     * indentation and the line breaks, also {@code \r\n}, are kept.
     */
    static String stripIndent(String template) {
        List<String> lines = lines(template);
        if (!lines.isEmpty() && isBlank(content(lines.get(0)))) {
            lines.remove(0);
        }
        String common = null;
        for (String line : lines) {
            String content = content(line);
            if (!isBlank(content)) {
                String indent = content.substring(0, indentLength(content));
                common = common == null ? indent : sharedPrefix(common, indent);
            }
        }
        StringBuilder out = new StringBuilder();
        for (String line : lines) {
            String content = content(line);
            String lineBreak = line.substring(content.length());
            out.append(isBlank(content) ? "" : content.substring(common.length())).append(lineBreak);
        }
        return out.toString();
    }

    /** The lines of {@code text}, each with its line break ({@code \n} or {@code \r\n}), the last maybe without. */
    private static List<String> lines(String text) {
        List<String> lines = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            int newline = text.indexOf('\n', start);
            int end = newline < 0 ? text.length() : newline + 1;
            lines.add(text.substring(start, end));
            start = end;
        }
        return lines;
    }

    /** A line without its line break. */
    private static String content(String line) {
        if (line.endsWith("\r\n")) {
            return line.substring(0, line.length() - 2);
        }
        return line.endsWith("\n") ? line.substring(0, line.length() - 1) : line;
    }

    /** The number of leading spaces and tabs. */
    private static int indentLength(String s) {
        int i = 0;
        while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) {
            i++;
        }
        return i;
    }

    /** Only spaces and tabs, or nothing. */
    private static boolean isBlank(String s) {
        return indentLength(s) == s.length();
    }

    private static String sharedPrefix(String a, String b) {
        int i = 0;
        while (i < a.length() && i < b.length() && a.charAt(i) == b.charAt(i)) {
            i++;
        }
        return a.substring(0, i);
    }

    /** Appends the rendered line to {@code out}, unless a missing optional field leaves it out. */
    private static void renderLine(String line, JsonObject data, StringBuilder out, List<String> missing) {
        Matcher m = PLACEHOLDER.matcher(line);
        StringBuilder rendered = new StringBuilder();
        boolean drop = false;
        int end = 0;
        while (m.find()) {
            rendered.append(line, end, m.start());
            String names = m.group(1).trim();
            boolean optional = names.startsWith("?");
            if (optional) {
                names = names.substring(1).trim();
            }
            String value = lookup(names, data);
            if (value != null) {
                rendered.append(value);
            } else if (optional) {
                drop = true;
            } else {
                missing.add(names);
            }
            end = m.end();
        }
        rendered.append(line.substring(end));
        if (!drop) {
            out.append(rendered);
        }
    }

    /** The first of the '|'-separated names that is a non-null field, as text; null if none is. */
    private static String lookup(String names, JsonObject data) {
        for (String name : names.split("\\|", -1)) {
            String text = text(data.get(name.trim()));
            if (text != null) {
                return text;
            }
        }
        return null;
    }

    /** A field's value as written to a file: a string as is, anything else as JSON; null if absent or null. */
    static String text(JsonValue value) {
        if (value == null || value.isNull()) {
            return null;
        }
        return value.isString() ? value.asString() : value.toString();
    }
}
