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
        int start = 0;
        while (start < template.length()) {
            int newline = template.indexOf('\n', start);
            int end = newline < 0 ? template.length() : newline + 1;  // the line with its line break
            renderLine(template.substring(start, end), data, out, missing);
            start = end;
        }
        if (!missing.isEmpty()) {
            throw new VaultPluginException(String.format(
                    "Template field(s) %s not found at Vault path '%s'", missing, path));
        }
        return out.toString();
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
