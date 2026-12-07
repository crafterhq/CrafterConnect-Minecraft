package net.crafter.plugin.nukkit;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class FormRouterTest {

    @Test
    void dispatchesOnceToTheRightPlayerAndForm() {
        FormRouter router = new FormRouter();
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        List<Integer> got = new ArrayList<>();
        router.register(a, 1, got::add);
        router.register(b, 1, i -> got.add(100 + i));

        assertTrue(router.dispatch(a, 1, 3));
        assertFalse(router.dispatch(a, 1, 3), "a handler is used once");
        assertTrue(router.dispatch(b, 1, 2));
        assertEquals(List.of(3, 102), got);
        assertEquals(0, router.size());
    }

    @Test
    void closedFormDropsTheHandlerWithoutRunningIt() {
        FormRouter router = new FormRouter();
        UUID a = UUID.randomUUID();
        List<Integer> got = new ArrayList<>();
        router.register(a, 7, got::add);
        assertTrue(router.dispatch(a, 7, -1));
        assertTrue(got.isEmpty());
        assertEquals(0, router.size());
    }

    @Test
    void forgetRemovesOnlyThatPlayersForms() {
        FormRouter router = new FormRouter();
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        router.register(a, 1, i -> {});
        router.register(a, 2, i -> {});
        router.register(b, 1, i -> {});
        router.forget(a);
        assertEquals(1, router.size());
    }
}
