package io.github.lincanyitse.telafati.reactive;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/** 阻塞式收集 JDK {@link Flow.Publisher} 的工具：适用于测试与非响应式调用点。 */
public final class FlowCollectors {

    private FlowCollectors() {}

    /**
     * 阻塞收集发布者的全部元素，直至 onComplete。
     *
     * @param publisher 上游发布者
     * @return 不可变的元素列表
     * @throws CompletionException 上游 onError 时抛出
     */
    public static <T> List<T> collectList(Flow.Publisher<T> publisher) {
        return collect(publisher, null);
    }

    /**
     * 阻塞收集发布者的全部元素，直至 onComplete 或超时。
     *
     * @param publisher 上游发布者
     * @param timeout 超时时间；null 表示不限时
     * @return 不可变的元素列表
     * @throws CompletionException 上游 onError 或等待超时（并取消订阅）时抛出
     */
    public static <T> List<T> collectList(Flow.Publisher<T> publisher, Duration timeout) {
        return collect(publisher, timeout);
    }

    private static <T> List<T> collect(Flow.Publisher<T> publisher, Duration timeout) {
        Objects.requireNonNull(publisher, "publisher");
        List<T> result = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicReference<Flow.Subscription> subscriptionRef = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);

        publisher.subscribe(
                new Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        subscriptionRef.set(subscription);
                        subscription.request(Long.MAX_VALUE);
                    }

                    @Override
                    public void onNext(T item) {
                        result.add(item);
                    }

                    @Override
                    public void onError(Throwable throwable) {
                        error.set(throwable);
                        done.countDown();
                    }

                    @Override
                    public void onComplete() {
                        done.countDown();
                    }
                });

        boolean completed;
        boolean interrupted = false;
        try {
            if (timeout != null) {
                completed = done.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } else {
                boolean ok = false;
                while (!ok) {
                    try {
                        done.await();
                        ok = true;
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
                completed = true;
            }
        } catch (InterruptedException e) {
            interrupted = true;
            completed = false;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }

        if (!completed) {
            Flow.Subscription s = subscriptionRef.get();
            if (s != null) s.cancel();
            throw new CompletionException(
                    new TimeoutException("publisher did not complete within " + timeout));
        }
        Throwable t = error.get();
        if (t != null) throw new CompletionException("publisher terminated with onError", t);
        synchronized (result) {
            return List.copyOf(result);
        }
    }
}
