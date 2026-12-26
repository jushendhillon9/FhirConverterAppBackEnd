package com.localhost.fhirconverter;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/** Fixed-window counters. Per server instance, so a backstop to the platform firewall. */
@Component
public class RateLimiter {
    private record Window(long id, int count) {}

    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    public boolean allow(String key, int max, long windowMillis) {
        long id = System.currentTimeMillis() / windowMillis;
        if (windows.size() > 10_000) {
            windows.keySet().removeIf(k -> k.startsWith("ip:"));
        }
        Window w = windows.compute(key, (k, old) ->
                old == null || old.id() != id ? new Window(id, 1) : new Window(id, old.count() + 1));
        return w.count() <= max;
    }
}
