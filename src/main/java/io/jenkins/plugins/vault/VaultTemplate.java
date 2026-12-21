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
 * and {@code b} that exists. Nothing else is interpreted (no Groovy, no escapes),
 * so a template cannot run code on the controller.
 */
final class VaultTemplate {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{([^{}]*)}}");

    private VaultTemplate() {
    }

    /**
     * Renders {@code template} with the fields of {@code data}. Fails, naming every
     * placeholder that has no field (never a value), if any is missing.
     */
    static String render(String template, JsonObject data, String path) throws VaultPluginException {
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder();
        List<String> missing = new ArrayList<>();
        int end = 0;
        while (m.find()) {
            out.append(template, end, m.start());
            String value = lookup(m.group(1), data);
            if (value == null) {
                missing.add(m.group(1).trim());
            } else {
                out.append(value);
            }
            end = m.end();
        }
        out.append(template.substring(end));
        if (!missing.isEmpty()) {
            throw new VaultPluginException(String.format(
                    "Template field(s) %s not found at Vault path '%s'", missing, path));
        }
        return out.toString();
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
