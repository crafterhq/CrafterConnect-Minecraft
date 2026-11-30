package net.crafter.plugin.core.transport;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.crafter.plugin.core.delivery.CommandStore;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Acks and nacks waiting for the backend (protocol sections 4.5 and 9.5), on top of the persisted outbox of
 * {@link CommandStore} ({@code data/commands.json}). An entry leaves the outbox only after the backend confirmed it
 * ({@code response.ok} on the socket, 2xx on HTTP); entries taken for a send that failed go back. Shared by both
 * transports, so an ack is never lost in a switch or a restart. Thread-safe.
 */
public final class AckOutbox {
    /** Entries taken for one send; give it back to {@link #confirm} or {@link #release}. */
    public static final class Batch {
        private final List<CommandStore.Outgoing> acks;
        private final List<CommandStore.Outgoing> nacks;

        private Batch(List<CommandStore.Outgoing> acks, List<CommandStore.Outgoing> nacks) {
            this.acks = acks;
            this.nacks = nacks;
        }

        public List<CommandStore.Outgoing> acks() {
            return acks;
        }

        public List<CommandStore.Outgoing> nacks() {
            return nacks;
        }

        public boolean isEmpty() {
            return acks.isEmpty() && nacks.isEmpty();
        }

        /** {@code {acks: [{commandId, status}], nacks: [{commandId, reason}]}} */
        public JsonObject toJson() {
            JsonArray a = new JsonArray();
            for (CommandStore.Outgoing o : acks) {
                JsonObject item = new JsonObject();
                item.addProperty("commandId", o.commandId);
                item.addProperty("status", o.status == null ? "executed" : o.status);
                a.add(item);
            }
            JsonArray n = new JsonArray();
            for (CommandStore.Outgoing o : nacks) {
                JsonObject item = new JsonObject();
                item.addProperty("commandId", o.commandId);
                item.addProperty("reason", o.reason == null ? "command_failed" : o.reason);
                n.add(item);
            }
            JsonObject body = new JsonObject();
            body.add("acks", a);
            body.add("nacks", n);
            return body;
        }
    }

    private final CommandStore store;
    private final Object lock = new Object();
    /** Entries currently in a send (identity, so a re-ack of the same id is a separate entry). */
    private final Set<CommandStore.Outgoing> sending = Collections.newSetFromMap(new IdentityHashMap<>());

    public AckOutbox(CommandStore store) {
        this.store = store;
    }

    /** Takes up to {@code maxAcks} acks and {@code maxNacks} nacks that are not already being sent. */
    public Batch take(int maxAcks, int maxNacks) {
        synchronized (lock) {
            List<CommandStore.Outgoing> acks = new ArrayList<>();
            List<CommandStore.Outgoing> nacks = new ArrayList<>();
            for (CommandStore.Outgoing o : store.outgoing()) {
                if (sending.contains(o)) continue;
                if (o.isAck()) {
                    if (acks.size() < maxAcks) acks.add(o);
                } else if (nacks.size() < maxNacks) {
                    nacks.add(o);
                }
                if (acks.size() >= maxAcks && nacks.size() >= maxNacks) break;
            }
            sending.addAll(acks);
            sending.addAll(nacks);
            return new Batch(acks, nacks);
        }
    }

    /** The backend accepted the batch: its entries leave the outbox. */
    public void confirm(Batch batch) {
        if (batch == null || batch.isEmpty()) return;
        List<CommandStore.Outgoing> done = new ArrayList<>(batch.acks);
        done.addAll(batch.nacks);
        synchronized (lock) {
            done.forEach(sending::remove);
            store.removeOutgoing(done);
        }
    }

    /** The send failed or got no confirmation: the entries are sent again later. */
    public void release(Batch batch) {
        if (batch == null) return;
        synchronized (lock) {
            batch.acks.forEach(sending::remove);
            batch.nacks.forEach(sending::remove);
        }
    }

    /** Entries not yet confirmed (being sent or not). */
    public int size() {
        return store.outgoingCount();
    }

    /** Whether there is anything that is not already being sent. */
    public boolean hasUnsent() {
        synchronized (lock) {
            return store.outgoingCount() > sending.size();
        }
    }
}
