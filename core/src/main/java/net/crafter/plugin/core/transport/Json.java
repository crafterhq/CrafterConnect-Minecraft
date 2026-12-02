package net.crafter.plugin.core.transport;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/** Null-safe Gson accessors for protocol bodies. */
final class Json {
    private Json() {
    }

    static String str(JsonObject obj, String key) {
        if (obj == null) return null;
        JsonElement value = obj.get(key);
        if (value == null || !value.isJsonPrimitive()) return null;
        return value.getAsString();
    }

    static JsonObject obj(JsonObject obj, String key) {
        if (obj == null) return null;
        JsonElement value = obj.get(key);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
    }

    static JsonArray arr(JsonObject obj, String key) {
        if (obj == null) return null;
        JsonElement value = obj.get(key);
        return value != null && value.isJsonArray() ? value.getAsJsonArray() : null;
    }

    static Boolean bool(JsonObject obj, String key) {
        if (obj == null) return null;
        JsonElement value = obj.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) return null;
        return value.getAsBoolean();
    }

    /** A positive number up to {@code Integer.MAX_VALUE}, otherwise {@code fallback}. */
    static long positive(JsonObject obj, String key, long fallback) {
        if (obj == null) return fallback;
        JsonElement value = obj.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return fallback;
        double number = value.getAsDouble();
        return number > 0 && number <= Integer.MAX_VALUE ? (long) number : fallback;
    }
}
