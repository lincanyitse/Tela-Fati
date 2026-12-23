package io.github.lincanyitse.telafati.codec;

import io.github.lincanyitse.telafati.audio.PcmFrames;
import java.util.Arrays;
import java.util.concurrent.Flow;
import java.util.function.Function;

/** 把任意分块的 PCM16 字节流重组为定长帧流；流结束时不足一帧的部分补零（避免丢失句尾音节）。 */
final class ReframingSubscriber implements Flow.Subscriber<byte[]> {

    private final int frameBytes;
    private final Function<byte[], byte[]> frameEncoder;
    private final Flow.Subscriber<? super byte[]> downstream;

    private byte[] pending = new byte[0];
    private boolean cancelled;
    private boolean terminated;

    ReframingSubscriber(
            int frameBytes,
            Function<byte[], byte[]> frameEncoder,
            Flow.Subscriber<? super byte[]> downstream) {
        this.frameBytes = frameBytes;
        this.frameEncoder = frameEncoder;
        this.downstream = downstream;
    }

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
        downstream.onSubscribe(
                new Flow.Subscription() {
                    @Override
                    public void request(long n) {
                        subscription.request(n);
                    }

                    @Override
                    public void cancel() {
                        cancelled = true;
                        subscription.cancel();
                    }
                });
        subscription.request(Long.MAX_VALUE);
    }

    @Override
    public synchronized void onNext(byte[] chunk) {
        if (cancelled || terminated || chunk == null || chunk.length == 0) return;
        try {
            byte[] merged = pending.length == 0 ? chunk : PcmFrames.concat(pending, chunk);
            int offset = 0;
            while (!cancelled && merged.length - offset >= frameBytes) {
                byte[] frame = Arrays.copyOfRange(merged, offset, offset + frameBytes);
                downstream.onNext(frameEncoder.apply(frame));
                offset += frameBytes;
            }
            pending =
                    offset < merged.length
                            ? Arrays.copyOfRange(merged, offset, merged.length)
                            : new byte[0];
        } catch (Throwable t) {
            onError(t);
        }
    }

    @Override
    public synchronized void onError(Throwable throwable) {
        if (cancelled || terminated) return;
        terminated = true;
        pending = new byte[0];
        downstream.onError(throwable);
    }

    @Override
    public synchronized void onComplete() {
        if (cancelled || terminated) return;
        terminated = true;
        try {
            if (pending.length >= 2) {
                byte[] padded = Arrays.copyOf(pending, frameBytes);
                pending = new byte[0];
                downstream.onNext(frameEncoder.apply(padded));
            }
            downstream.onComplete();
        } catch (Throwable t) {
            downstream.onError(t);
        }
    }
}
