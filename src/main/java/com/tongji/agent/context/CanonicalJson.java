package com.tongji.agent.context;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

public final class CanonicalJson {
    private CanonicalJson() {}

    public static String serialize(JsonNode node) {
        return normalize(node).toString();
    }

    private static JsonNode normalize(JsonNode node) {
        if (node.isObject()) {
            var result = JsonNodeFactory.instance.objectNode();
            node.properties().stream().sorted(java.util.Map.Entry.comparingByKey())
                    .forEach(field -> result.set(field.getKey(), normalize(field.getValue())));
            return result;
        }
        if (node.isArray()) {
            var result = JsonNodeFactory.instance.arrayNode();
            node.forEach(element -> result.add(normalize(element)));
            return result;
        }
        return node;
    }
}
