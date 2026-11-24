package io.github.lincanyitse.telafati.reactive;

import java.util.Iterator;
import java.util.Objects;
import java.util.concurrent.Flow;

/**
 * JDK Flow 的最小发布者工厂，零依赖、不引入额外线程。
 */
public final class FlowPublishers {

    private FlowPublishers() {
    }

    /**
     * 把 Iterable 包装为 Publisher，按订阅者 demand 逐个发射。
     */
    public static <T> Flow.Publisher<T> fromIterable(Iterable<? extends T> source) {
        Objects.requireNonNull(source, "source must not be null");
        return subscriber -> {
            Objects.requireNonNull(subscriber, "subscriber must not be null");
            subscriber.onSubscribe(new IteratorSubscription<>(subscriber, source.iterator()));
        };
    }

    private static final class IteratorSubscription<T> implements Flow.Subscription {

        private final Flow.Subscriber<? super T> subscriber;
        private final Iterator<? extends T> iterator;

        private long demand;
        private boolean emitting;
        private boolean done;

        IteratorSubscription(Flow.Subscriber<? super T> subscriber, Iterator<? extends T> iterator) {
            this.subscriber = subscriber;
            this.iterator = iterator;
        }

        @Override
        public void request(long n) {
            if (n <= 0 || isDone()) {
                return;
            }
            synchronized (this) {
                if (done) {
                    return;
                }
                demand = demand + n < 0 ? Long.MAX_VALUE : demand + n;
                if (emitting) {
                    return;
                }
                emitting = true;
            }
            emitLoop();
        }

        private void emitLoop() {
            while (true) {
                T next;
                synchronized (this) {
                    if (done || demand == 0) {
                        emitting = false;
                        return;
                    }
                    if (!iterator.hasNext()) {
                        done = true;
                        emitting = false;
                        subscriber.onComplete();
                        return;
                    }
                    demand--;
                    next = iterator.next();
                }
                try {
                    subscriber.onNext(next);
                } catch (Throwable t) {
                    synchronized (this) {
                        done = true;
                        emitting = false;
                    }
                    subscriber.onError(t);
                    return;
                }
            }
        }

        private synchronized boolean isDone() {
            return done;
        }

        @Override
        public synchronized void cancel() {
            done = true;
        }
    }
}
