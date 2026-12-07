package net.crafter.plugin.nukkit;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntConsumer;

/**
 * Remembers what to do when a player answers a form. Nukkit identifies a form response by an integer id that is
 * unique per player, so handlers are keyed by player and form id. A closed form (no choice) is dropped silently.
 */
final class FormRouter {

    private final Map<String, IntConsumer> handlers = new ConcurrentHashMap<>();

    private static String key(UUID player, int formId) {
        return player + "/" + formId;
    }

    void register(UUID player, int formId, IntConsumer onButton) {
        handlers.put(key(player, formId), onButton);
    }

    /** @param button the clicked button index, or -1 when the form was closed */
    boolean dispatch(UUID player, int formId, int button) {
        IntConsumer handler = handlers.remove(key(player, formId));
        if (handler == null) return false;
        if (button >= 0) handler.accept(button);
        return true;
    }

    /** Drops the handlers of a player who left */
    void forget(UUID player) {
        String prefix = player + "/";
        handlers.keySet().removeIf(k -> k.startsWith(prefix));
    }

    int size() {
        return handlers.size();
    }
}
