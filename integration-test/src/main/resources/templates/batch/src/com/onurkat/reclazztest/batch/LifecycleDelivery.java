package com.onurkat.reclazztest.batch;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

public final class LifecycleDelivery {
    private static final Map<Object,String> instances = new WeakHashMap<>();
    private static final Map<String,List<Map<String,String>>> active = new HashMap<>();

    private LifecycleDelivery() { }

    public static synchronized void begin(String code) {
        if (active.containsKey(code)) throw new IllegalStateException("Nonce already in use");
        active.put(code, new ArrayList<>());
    }

    public static synchronized void record(String code, String role, Object listener) {
        var records = active.get(code);
        if (records == null) return;
        String id = instances.computeIfAbsent(listener, ignored -> UUID.randomUUID().toString());
        records.add(Map.of("role", role, "id", id));
    }

    public static synchronized List<Map<String,String>> read(String code) {
        return List.copyOf(active.getOrDefault(code, List.of()));
    }

    public static synchronized void clear(String code) { active.remove(code); }
}
