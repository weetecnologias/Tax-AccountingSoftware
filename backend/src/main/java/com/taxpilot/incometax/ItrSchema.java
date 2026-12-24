package com.taxpilot.incometax;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The department's published return schema (JSON Schema draft 4) and a check of the parts of the standard it uses. */
final class ItrSchema {

    final JsonNode root;

    private ItrSchema(JsonNode root) {
        this.root = root;
    }

    static ItrSchema load(JsonMapper json, String form, int assessmentYear) {
        try (InputStream in = ItrSchema.class.getResourceAsStream("/itr/" + form + "_" + assessmentYear + ".json")) {
            return in == null ? null : new ItrSchema(json.readTree(in));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Problems as "path: what is wrong". Empty when the file follows the schema. */
    List<String> check(JsonNode value) {
        List<String> out = new ArrayList<>();
        check(root, value, "", out);
        return out;
    }

    private JsonNode resolve(JsonNode n) {
        while (n.has("$ref")) n = root.path("definitions").path(n.path("$ref").asString().replaceFirst("^#/definitions/", ""));
        return n;
    }

    /** Description or list of values of a field, by its path from the root. */
    JsonNode field(String... path) {
        JsonNode n = resolve(root);
        for (String p : path) n = resolve(n.path("properties").path(p));
        return n;
    }

    private void check(JsonNode schema, JsonNode v, String path, List<String> out) {
        JsonNode s = resolve(schema);
        String type = s.path("type").asString("");
        boolean ok = switch (type) {
            case "object" -> v.isObject();
            case "array" -> v.isArray();
            case "integer" -> v.isIntegralNumber();
            case "number" -> v.isNumber();
            case "string" -> v.isString();
            default -> true;
        };
        if (!ok) {
            out.add(path + ": must be " + type);
            return;
        }
        if (s.has("enum") && s.path("enum").valueStream().noneMatch(e -> e.asString().equals(v.asString()))) out.add(path + ": not an accepted value");
        if (s.has("pattern") && !v.asString("").matches(s.path("pattern").asString())) out.add(path + ": wrong format");
        if (v.isString()) {
            if (s.has("minLength") && v.asString().length() < s.path("minLength").asInt()) out.add(path + ": too short");
            if (s.has("maxLength") && v.asString().length() > s.path("maxLength").asInt()) out.add(path + ": longer than " + s.path("maxLength").asInt() + " characters");
        }
        if (v.isNumber()) {
            BigDecimal n = v.decimalValue();
            if (s.has("minimum") && n.compareTo(s.path("minimum").decimalValue()) < 0) out.add(path + ": less than " + s.path("minimum").asString());
            if (s.has("maximum") && n.compareTo(s.path("maximum").decimalValue()) > 0) out.add(path + ": more than " + s.path("maximum").asString());
        }
        JsonNode properties = s.path("properties");
        if (v.isObject()) {
            s.path("required").valueStream().map(JsonNode::asString).filter(k -> !v.has(k)).forEach(k -> out.add(join(path, k) + ": missing"));
            for (Map.Entry<String, JsonNode> e : v.properties()) {
                if (properties.has(e.getKey())) check(properties.path(e.getKey()), e.getValue(), join(path, e.getKey()), out);
                else if (s.path("additionalProperties").isBoolean() && !s.path("additionalProperties").asBoolean()) out.add(join(path, e.getKey()) + ": not part of the form");
            }
        }
        if (v.isArray() && s.has("items")) for (int i = 0; i < v.size(); i++) check(s.path("items"), v.get(i), path + "[" + (i + 1) + "]", out);
    }

    private static String join(String path, String key) {
        return path.isEmpty() ? key : path + "." + key;
    }
}
