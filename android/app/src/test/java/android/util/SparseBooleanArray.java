package android.util;

import java.util.TreeMap;

/** JVM storage for Media3 renderer-disable parameters. */
public final class SparseBooleanArray {
    private final TreeMap<Integer, Boolean> entries = new TreeMap<>();

    public boolean get(int key) {
        return entries.getOrDefault(key, false);
    }

    public void put(int key, boolean value) {
        entries.put(key, value);
    }

    @Override
    public SparseBooleanArray clone() {
        SparseBooleanArray copy = new SparseBooleanArray();
        copy.entries.putAll(entries);
        return copy;
    }
}
