package io.jenkins.plugins.vault;

import io.github.jopenlibs.vault.json.Json;
import io.github.jopenlibs.vault.json.JsonArray;
import io.github.jopenlibs.vault.json.JsonObject;
import io.github.jopenlibs.vault.json.JsonValue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** JSON handling shared by the steps: pipeline values to and from the driver's JSON, and Vault error bodies. */
final class VaultJson {

    private VaultJson() {
    }

    /** Pipeline values (maps, lists, strings, numbers, booleans) to JSON. */
    static JsonValue toJson(Object value) {
        if (value == null) {
            return Json.NULL;
        }
        if (value instanceof JsonValue) {
            return (JsonValue) value;
        }
        if (value instanceof Boolean) {
            return Json.value((Boolean) value);
        }
        if (value instanceof Integer || value instanceof Long || value instanceof Short
                || value instanceof Byte) {
            return Json.value(((Number) value).longValue());
        }
        if (value instanceof Number) {
            return Json.value(((Number) value).doubleValue());
        }
        if (value instanceof Map) {
            JsonObject object = Json.object();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) {
                object.add(String.valueOf(e.getKey()), toJson(e.getValue()));
            }
            return object;
        }
        if (value instanceof Collection || value instanceof Object[]) {
            JsonArray array = new JsonArray();
            Iterable<?> items = value instanceof Collection
                    ? (Collection<?>) value : java.util.Arrays.asList((Object[]) value);
            for (Object item : items) {
                array.add(toJson(item));
            }
            return array;
        }
        // Strings and GStrings (CharSequence) and anything else: as text.
        return Json.value(value.toString());
    }

    /** JSON from Vault to plain, serializable Java values for the pipeline. */
    static Object toJava(JsonValue value) {
        if (value.isObject()) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (JsonObject.Member m : value.asObject()) {
                map.put(m.getName(), toJava(m.getValue()));
            }
            return map;
        }
        if (value.isArray()) {
            List<Object> list = new ArrayList<>();
            for (JsonValue item : value.asArray()) {
                list.add(toJava(item));
            }
            return list;
        }
        if (value.isString()) {
            return value.asString();
        }
        if (value.isBoolean()) {
            return value.asBoolean();
        }
        if (value.isNumber()) {
            String text = value.toString();
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException e) {
                return Double.parseDouble(text);
            }
        }
        return null;
    }

    /** Vault's "errors" messages from an error response, e.g. " (permission denied)"; "" if none. */
    static String vaultErrors(byte[] body) {
        if (body == null || body.length == 0) {
            return "";
        }
        try {
            JsonValue errors = Json.parse(new String(body, StandardCharsets.UTF_8)).asObject().get("errors");
            if (errors == null || !errors.isArray()) {
                return "";
            }
            List<String> messages = new ArrayList<>();
            for (JsonValue e : errors.asArray()) {
                messages.add(e.isString() ? e.asString() : e.toString());
            }
            String joined = String.join("; ", messages);
            return messages.isEmpty() ? "" : " (" + (joined.length() > 500 ? joined.substring(0, 500) + "..." : joined) + ")";
        } catch (RuntimeException e) {  // not JSON
            return "";
        }
    }
}
