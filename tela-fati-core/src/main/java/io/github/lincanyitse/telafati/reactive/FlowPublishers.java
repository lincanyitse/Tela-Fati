package io.github.lincanyitse.telafati.reactive;

import java.util.Arrays;
import java.util.Iterator;
import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.function.Function;

/** 零依赖 JDK {@link Flow.Publisher} 工厂，支持背压 demand 与取消语义。 */
public final class FlowPublishers {

    private FlowPublishers() {}

    /**
     * 从可迭代对象创建发布者，逐个推送元素并遵循背压需求。
     *
     * @param source 元素来源
     * @return 发布者
     */
    public static <T> Flow.Publisher<T> fromIterable(Iterable<? extends T> source) {
        Objects.requireNonNull(source, "source");
        return subscriber -> {
            Objects.requireNonNull(subscriber, "subscriber");
            Iterator<? extends T> it;
            try {
                it = source.iterator();
            } catch (Throwable t) {
                subscriber.onSubscribe(EmptySubscription.INSTANCE);
                subscriber.onError(t);
                return;
            }
            subscriber.onSubscribe(new IteratorSubscription<>(subscriber, it));
        };
    }

    /**
     * 从若干元素创建发布者（一次性克隆入参数组）。
     *
     * @param items 要发布的元素
     * @return 发布者
     */
    @SafeVarargs
    public static <T> Flow.Publisher<T> of(T... items) {
        Objects.requireNonNull(items, "items");
        return fromIterable(Arrays.asList(items.clone()));
    }

    /**
     * 将上游 {@link Flow.Publisher} 的每个元素映射为另一个类型后转发给下游。
     *
     * <p>透传上游 {@link Flow.Subscription}，由下游的 {@code request(n)} 直接控制上游需求；映射函数抛出的异常会转发给 {@link
     * Flow.Subscriber#onError}。
     */
    public static <T, R> Flow.Publisher<R> map(
            Flow.Publisher<T> source, Function<? super T, ? extends R> mapper) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(mapper, "mapper");
        return downstream ->
                source.subscribe(
                        new Flow.Subscriber<>() {
                            @Override
                            public void onSubscribe(Flow.Subscription subscription) {
                                downstream.onSubscribe(subscription);
                            }

                            @Override
                            public void onNext(T item) {
                                R mapped;
                                try {
                                    mapped = mapper.apply(item);
                                } catch (Throwable t) {
                                    downstream.onError(t);
                                    return;
                                }
                                downstream.onNext(mapped);
                            }

                            @Override
                            public void onError(Throwable throwable) {
                                downstream.onError(throwable);
                            }

                            @Override
                            public void onComplete() {
                                downstream.onComplete();
                            }
                        });
    }

    /**
     * 立即 onComplete 的空发布者。
     *
     * @return 空发布者
     */
    public static <T> Flow.Publisher<T> empty() {
        return subscriber -> {
            subscriber.onSubscribe(EmptySubscription.INSTANCE);
            subscriber.onComplete();
        };
    }

    /** 共享的空订阅：request 与 cancel 均为无操作，用于空流或异常路径。 */
    public enum EmptySubscription implements Flow.Subscription {
        INSTANCE;

        @Override
        public void request(long n) {}

        @Override
        public void cancel() {}
    }

    private static final class IteratorSubscription<T> implements Flow.Subscription {
        private final Flow.Subscriber<? super T> subscriber;
        private final Iterator<? extends T> iterator;
        private long demand;
        private boolean emitting;
        private boolean done;

        IteratorSubscription(
                Flow.Subscriber<? super T> subscriber, Iterator<? extends T> iterator) {
            this.subscriber = subscriber;
            this.iterator = iterator;
        }

        @Override
        public void request(long n) {
            if (n <= 0) {
                boolean signal;
                synchronized (this) {
                    signal = !done;
                    done = true;
                }
                if (signal)
                    subscriber.onError(
                            new IllegalArgumentException("Rule 3.9: non-positive request: " + n));
                return;
            }
            synchronized (this) {
                if (done) return;
                long next = demand + n;
                demand = next < 0 ? Long.MAX_VALUE : next;
                if (emitting) return;
                emitting = true;
            }
            emitLoop();
        }

        private void emitLoop() {
            for (; ; ) {
                T next;
                synchronized (this) {
                    if (done || demand == 0) {
                        emitting = false;
                        return;
                    }
                    final boolean hasNext;
                    try {
                        hasNext = iterator.hasNext();
                    } catch (Throwable t) {
                        done = true;
                        emitting = false;
                        subscriber.onError(t);
                        return;
                    }
                    if (!hasNext) {
                        done = true;
                        emitting = false;
                        subscriber.onComplete();
                        return;
                    }
                    try {
                        next = iterator.next();
                    } catch (Throwable t) {
                        done = true;
                        emitting = false;
                        subscriber.onError(t);
                        return;
                    }
                    demand--;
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

        @Override
        public void cancel() {
            synchronized (this) {
                done = true;
            }
        }
    }
}
