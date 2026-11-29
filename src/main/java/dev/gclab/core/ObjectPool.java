package dev.gclab.core;

import java.util.ArrayDeque;
import java.util.function.Supplier;

/** Bounded reuse pool. Never grows past the cap, never blocks. */
public final class ObjectPool<T> {
    private final ArrayDeque<T> free;
    private final Supplier<T> factory;
    private final int cap;

    public ObjectPool(int cap, Supplier<T> factory) {
        this.cap = cap;
        this.factory = factory;
        this.free = new ArrayDeque<>(cap);
        for (int i = 0; i < cap; i++) free.add(factory.get());
    }

    public T borrow() {
        T t = free.pollFirst();
        return t != null ? t : factory.get();
    }

    public void release(T t) {
        if (t != null && free.size() < cap) free.addLast(t);
    }

    public int freeCount() { return free.size(); }
}
