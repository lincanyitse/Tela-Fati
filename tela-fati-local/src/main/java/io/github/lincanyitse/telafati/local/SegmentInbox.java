package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.local.StreamingHttpSupport.PushSubscription;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 流式 ASR 的“上游 {@link Flow.Publisher} 语音段流 → 引擎工作线程”队列桥（包级私有，供三个 ASR 引擎共用）。
 *
 * <p>用 {@code request(1)} 按段取数的自然反压替代 {@code Long.MAX_VALUE} 无界堆积：上游每次只投递一段，消费方发送完该段后调 {@link
 * #requestNext()} 再取下一段。 任意终止（complete/fail/cancel）时通过 {@code sub.bindCloser} 自动取消上游订阅并清空队列残留 PCM。
 */
final class SegmentInbox {

    /** 上游正常结束哨兵。 */
    static final Object END = new Object();

    /** 上游异常信号（先于 {@link #END} 入队，消费端读取后立即终止）。 */
    record ErrorSignal(Throwable error) {}

    private final PushSubscription<TelaFatiEvent> sub;
    private final LinkedBlockingQueue<Object> queue = new LinkedBlockingQueue<>();
    private final AtomicReference<Flow.Subscription> upstream = new AtomicReference<>();

    private final Flow.Subscriber<SpeechSegment> subscriber =
            new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    if (sub.isTerminated() || !upstream.compareAndSet(null, subscription)) {
                        subscription.cancel();
                        return;
                    }
                    subscription.request(1);
                }

                @Override
                public void onNext(SpeechSegment item) {
                    if (item != null && !sub.isTerminated()) queue.offer(item);
                }

                @Override
                public void onError(Throwable throwable) {
                    if (sub.isTerminated()) return;
                    queue.offer(new ErrorSignal(throwable));
                    queue.offer(END);
                }

                @Override
                public void onComplete() {
                    if (!sub.isTerminated()) queue.offer(END);
                }
            };

    SegmentInbox(PushSubscription<TelaFatiEvent> sub) {
        this.sub = sub;
        sub.bindCloser(this::cancelUpstream);
    }

    Flow.Subscriber<SpeechSegment> subscriber() {
        return subscriber;
    }

    /** 最多等待 200ms 取下一个元素（SpeechSegment、ErrorSignal 或 END；超时无数据返回 null 以便消费循环检查终止状态）。 */
    Object poll() throws InterruptedException {
        return queue.poll(200, TimeUnit.MILLISECONDS);
    }

    /** 当前段处理完毕后向下游上游请求下一段。 */
    void requestNext() {
        Flow.Subscription u = upstream.get();
        if (u != null && !sub.isTerminated()) u.request(1);
    }

    /** 取消上游订阅并丢弃队列中尚未发送的语音段（终止/取消/关闭时自动执行）。 */
    void cancelUpstream() {
        Flow.Subscription u = upstream.getAndSet(null);
        if (u != null) u.cancel();
        queue.clear();
    }
}
