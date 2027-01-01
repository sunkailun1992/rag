package com.kellen.rag.client;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.zip.GZIPInputStream;

/**
 * 收下可能压缩过的响应正文。JDK 的 HTTP 客户端不会自己解压，请求头说了收得下 gzip，就由这里解开。
 *
 * <p>大小上限管两次：收的时候按传过来的字节数，解的时候按解开以后的字节数（几十 KB 能解出几十 MB）。解不开、不完整、超限、用了没要过的编码，
 * 都让收正文失败，调用方按连接失败处理，不会拿到半截内容。</p>
 */
final class GzipBody {

    private GzipBody() {
    }

    /**
     * 收完并解开正文。
     *
     * @param info    响应头
     * @param maximum 正文上限，字节；解开前后都按它算
     * @return 正文的接收者
     */
    static HttpResponse.BodySubscriber<byte[]> of(HttpResponse.ResponseInfo info, int maximum) {
        return HttpResponse.BodySubscribers.mapping(new LimitedBody(maximum), body -> {
            try {
                return decode(info.headers(), body, maximum);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        });
    }

    static byte[] decode(HttpHeaders headers, byte[] body, int maximum) throws IOException {
        List<String> encodings = headers.allValues("Content-Encoding");
        if (encodings.isEmpty()) {
            return body;
        }
        if (encodings.size() > 1 || !encodings.getFirst().equalsIgnoreCase("gzip")) {
            throw new IOException("unexpected content encoding");
        }
        try (InputStream input = new GZIPInputStream(new ByteArrayInputStream(body))) {
            byte[] decoded = input.readNBytes(maximum + 1);
            if (decoded.length > maximum) {
                throw new IOException("response too large");
            }
            return decoded;
        }
    }

    /** 收到超限数据立即取消订阅，不能先把完整恶意响应读入内存再校验。 */
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {

        private final int maximum;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private Flow.Subscription subscription;

        private LimitedBody(int maximum) {
            this.maximum = maximum;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            value.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > maximum - bytes.size()) {
                    subscription.cancel();
                    body.completeExceptionally(new IllegalStateException("response too large"));
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable error) {
            body.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            body.complete(bytes.toByteArray());
        }
    }
}
