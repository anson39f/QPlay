package com.qplay.legacy;

import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * java.util.concurrent.CompletableFuture（API 24）的替身：rules.txt 把 SDK dex 里的这个类型整体改名到这里，
 * 所以新老系统走的都是它。只实现 SDK 实际用到的那几个方法（改写器会核对有没有漏）：
 * supplyAsync / completedFuture / complete / completeExceptionally / get。
 */
public final class QFuture<T> implements Future<T> {
    private static final ExecutorService POOL = Executors.newCachedThreadPool(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "qlegacy-async");
            t.setDaemon(true);
            return t;
        }
    });

    private final Object lock = new Object();
    private boolean done;
    private boolean cancelled;
    private T value;
    private Throwable error;

    public QFuture() {}

    public static <U> QFuture<U> supplyAsync(final Supplier<U> supplier) {
        final QFuture<U> f = new QFuture<U>();
        POOL.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    f.complete(supplier.get());
                } catch (Throwable t) {
                    f.completeExceptionally(t);
                }
            }
        });
        return f;
    }

    public static <U> QFuture<U> completedFuture(U value) {
        QFuture<U> f = new QFuture<U>();
        f.complete(value);
        return f;
    }

    /** 已经有结果时返回 false、不改结果（与 CompletableFuture 一致）。 */
    public boolean complete(T v) {
        synchronized (lock) {
            if (done) return false;
            value = v;
            done = true;
            lock.notifyAll();
            return true;
        }
    }

    public boolean completeExceptionally(Throwable t) {
        if (t == null) throw new NullPointerException();
        synchronized (lock) {
            if (done) return false;
            error = t;
            done = true;
            lock.notifyAll();
            return true;
        }
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
        synchronized (lock) {
            if (done) return cancelled;
            cancelled = true;
            error = new CancellationException();
            done = true;
            lock.notifyAll();
            return true;
        }
    }

    @Override
    public boolean isCancelled() {
        synchronized (lock) {
            return cancelled;
        }
    }

    @Override
    public boolean isDone() {
        synchronized (lock) {
            return done;
        }
    }

    public boolean isCompletedExceptionally() {
        synchronized (lock) {
            return done && error != null;
        }
    }

    private T report() throws ExecutionException {
        if (cancelled) throw new CancellationException();
        if (error != null) throw new ExecutionException(error);
        return value;
    }

    @Override
    public T get() throws InterruptedException, ExecutionException {
        synchronized (lock) {
            while (!done) lock.wait();
            return report();
        }
    }

    @Override
    public T get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        synchronized (lock) {
            while (!done) {
                long left = deadline - System.nanoTime();
                if (left <= 0) throw new TimeoutException();
                TimeUnit.NANOSECONDS.timedWait(lock, left);
            }
            return report();
        }
    }

    public T getNow(T valueIfAbsent) {
        synchronized (lock) {
            if (!done) return valueIfAbsent;
            if (cancelled) throw new CancellationException();
            if (error != null) throw new RuntimeException(error);
            return value;
        }
    }
}
