package me.trae.foundation.database.holder.event;

import me.trae.foundation.database.api.event.ChangeEvent;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class EventMailbox {

    private final ConcurrentHashMap<UUID, Slot> slotMap = new ConcurrentHashMap<>();

    private final ExecutorService executor;
    private final Consumer<ChangeEvent> applier;
    private final boolean coalescing;

    public EventMailbox(final ExecutorService executor, final Consumer<ChangeEvent> applier, final boolean coalescing) {
        this.executor = executor;
        this.applier = applier;
        this.coalescing = coalescing;
    }

    public EventMailbox(final ExecutorService executor, final Consumer<ChangeEvent> applier) {
        this(executor, applier, false);
    }

    public boolean accept(final ChangeEvent event) {
        final UUID id = event.getKey().getId();

        final Slot slot = this.slotMap.compute(id, (_, current) -> this.queue(current, event));

        if (!slot.getScheduled().compareAndSet(false, true)) {
            return true;
        }

        return this.schedule(id, slot);
    }

    public int getPending() {
        int pending = 0;

        for (final Slot slot : this.slotMap.values()) {
            pending += slot.getQueue().size();
        }

        return pending;
    }

    private boolean schedule(final UUID id, final Slot slot) {
        try {
            this.executor.execute(() -> this.drain(id, slot));

            return true;
        } catch (final RejectedExecutionException exception) {
            slot.getScheduled().set(false);

            this.slotMap.compute(id, (_, current) -> drop(current, slot));

            return false;
        }
    }

    private void drain(final UUID id, final Slot slot) {
        try {
            ChangeEvent event = slot.getQueue().poll();

            while (event != null) {
                this.applier.accept(event);

                event = slot.getQueue().poll();
            }
        } finally {
            slot.getScheduled().set(false);

            this.slotMap.compute(id, (_, current) -> retain(current, slot));

            if (!slot.getQueue().isEmpty() && slot.getScheduled().compareAndSet(false, true)) {
                this.schedule(id, slot);
            }
        }
    }

    private Slot queue(final Slot current, final ChangeEvent event) {
        final Slot slot = current == null ? new Slot() : current;

        if (this.coalescing) {
            slot.getQueue().clear();
        }

        slot.getQueue().add(event);

        return slot;
    }

    private static Slot drop(final Slot current, final Slot rejected) {
        if (current != rejected) {
            return current;
        }

        current.getQueue().clear();

        return null;
    }

    private static Slot retain(final Slot current, final Slot drained) {
        if (current != drained) {
            return current;
        }

        return current.getQueue().isEmpty() ? null : current;
    }

    private static final class Slot {

        private final ConcurrentLinkedQueue<ChangeEvent> queue = new ConcurrentLinkedQueue<>();
        private final AtomicBoolean scheduled = new AtomicBoolean();

        private ConcurrentLinkedQueue<ChangeEvent> getQueue() {
            return this.queue;
        }

        private AtomicBoolean getScheduled() {
            return this.scheduled;
        }
    }
}