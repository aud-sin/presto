package android.util;

import java.util.ArrayList;
import java.util.TreeMap;

/** JVM storage for Media3 track selection overrides. */
public final class SparseArray<T> {
    private final TreeMap<Integer, T> entries = new TreeMap<>();

    public T get(int key) {
        return entries.get(key);
    }

    public void put(int key, T value) {
        entries.put(key, value);
    }

    public int size() {
        return entries.size();
    }

    public int keyAt(int index) {
        return new ArrayList<>(entries.keySet()).get(index);
    }

    public T valueAt(int index) {
        return entries.get(keyAt(index));
    }
}
