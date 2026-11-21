package org.quizly.quizly.core.util;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.log4j.Log4j2;

@Log4j2
public class TaskSlotLimiter {

    private final String name;
    private final int maxSlots;
    private final int maxWaitingRequests;
    private final long acquireTimeoutMillis;
    private final Semaphore slots;
    private final AtomicInteger waitingRequests = new AtomicInteger();

    public TaskSlotLimiter(String name, int maxSlots, int maxWaitingRequests,
        long acquireTimeoutMillis) {
        if (maxSlots <= 0 || maxWaitingRequests < 0 || acquireTimeoutMillis < 0) {
            throw new IllegalArgumentException("[TaskSlotLimiter] " + name + " 설정값이 올바르지 않습니다.");
        }
        this.name = name;
        this.maxSlots = maxSlots;
        this.maxWaitingRequests = maxWaitingRequests;
        this.acquireTimeoutMillis = acquireTimeoutMillis;
        this.slots = new Semaphore(maxSlots, true);
    }

    public int tryAcquire(int taskCount) {
        int needed = Math.max(taskCount, 1);
        if (needed > maxSlots) {
            throw new IllegalArgumentException(
                "[TaskSlotLimiter] " + name + " 작업 수(" + needed + ")가 최대 슬롯(" + maxSlots
                    + ")보다 많습니다.");
        }

        try {
            if (slots.tryAcquire(needed, 0, TimeUnit.MILLISECONDS)) {
                return needed;
            }

            if (waitingRequests.incrementAndGet() > maxWaitingRequests) {
                waitingRequests.decrementAndGet();
                log.warn("[TaskSlotLimiter] {} 대기 인원 초과로 요청을 거절합니다.", name);
                return 0;
            }

            try {
                if (slots.tryAcquire(needed, acquireTimeoutMillis, TimeUnit.MILLISECONDS)) {
                    return needed;
                }
                log.warn("[TaskSlotLimiter] {} 대기 시간 초과로 요청을 거절합니다.", name);
                return 0;
            } finally {
                waitingRequests.decrementAndGet();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        }
    }

    public void release(int acquired) {
        if (acquired > 0) {
            slots.release(acquired);
        }
    }

    public SlotLease lease(int acquired) {
        return new SlotLease(this, acquired);
    }

    public static final class SlotLease {

        private final TaskSlotLimiter limiter;
        private final AtomicInteger remaining;

        private SlotLease(TaskSlotLimiter limiter, int acquired) {
            this.limiter = limiter;
            this.remaining = new AtomicInteger(acquired);
        }

        public <T> CompletableFuture<T> track(CompletableFuture<T> future) {
            return future.whenComplete((result, ex) -> releaseOne());
        }

        private void releaseOne() {
            if (remaining.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                limiter.release(1);
            }
        }

        public void releaseAll() {
            limiter.release(remaining.getAndSet(0));
        }
    }

}
