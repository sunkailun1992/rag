package com.kellen.rag.client;

import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.exception.ExternalServiceException;
import com.kellen.rag.model.VectorPoint;
import com.kellen.resilience.CallRejectedException;
import com.kellen.resilience.FleetResilience;
import com.kellen.resilience.ResilienceMode;
import com.kellen.resilience.ResilienceSettings;
import com.kellen.resilience.ResilienceSettings.Limits;
import com.kellen.resilience.ResilienceSettings.WindowType;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * rag 调 Qdrant 的限时与熔断（服务间熔断设计稿“rag 调引擎和 Qdrant”）：文档列表、切片、删除与图谱是交互类（{@code qdrant.interactive}），
 * 每次请求限时；上传与校验是批量类（{@code qdrant.bulk}），两类各自熔断。限时管到正文；熔断只看到响应头为止，429、502、503、504 与没按时答
 * 算失败，其余状态码是对方答了。向量化走 LiteLLM，不加熔断。
 *
 * <p>Qdrant 与向量化服务是本机回环上的 JDK HttpServer 替身，每个用例独占随机端口，响应带 {@code Connection: close}。卡住的替身要到
 * {@link #ANSWER_AFTER} 以后才答：它比用例给交互类的限时（300 毫秒，停在正文的用例给 2 秒）长得多，又比缺省的 7 秒短，没用上配置的
 * 限时就会等到回答、用例失败。用例不卡耗时上限：每次失败只核对耗时不短于限时，“立刻失败”用拒绝原因证明。</p>
 */
class QdrantResilienceTest {

    private static final String COLLECTION = "resilience-collection";

    private static final String SCROLL = "POST /collections/" + COLLECTION + "/points/scroll";

    private static final String UPSERT = "PUT /collections/" + COLLECTION + "/points";

    private static final String EMBEDDINGS = "POST /v1/embeddings";

    private static final String INTERACTIVE = "qdrant.interactive";

    private static final String STABLE = "stable";

    private static final String EMPTY_PAGE = "{\"result\":{\"points\":[],\"next_page_offset\":null},\"status\":\"ok\"}";

    private static final String UPDATED = "{\"result\":{\"operation_id\":1,\"status\":\"completed\"},\"status\":\"ok\"}";

    private static final int INTERACTIVE_LIMIT_MILLIS = 300;

    /**
     * 先发响应头再停住的用例单用的限时。熔断记的是响应头，响应头要在限时之内到才记成对方答了；给足 2 秒，JVM 刚启动、垃圾回收或机器忙时
     * 响应头也来得及到。
     */
    private static final int STALLED_BODY_LIMIT_MILLIS = 2000;

    /** 核对“等满了限时”时给计时器留的误差。 */
    private static final long TIMER_SLACK_MILLIS = 50;

    private static final Duration ANSWER_AFTER = Duration.ofSeconds(5);

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private final FleetResilience resilience = new FleetResilience(enforce(), meters);

    private final List<String> received = new CopyOnWriteArrayList<>();

    /** 用例结束时放开所有还在等的替身线程。 */
    private final CountDownLatch finished = new CountDownLatch(1);

    private final ExecutorService handlers = Executors.newCachedThreadPool();

    private HttpServer upstream;

    @AfterEach
    void stop() {
        finished.countDown();
        // 换成 off 会停用全部熔断器，打开状态的定时转换不会拖到后面的用例里。
        resilience.apply(ResilienceSettings.DISABLED);
        if (upstream != null) {
            upstream.stop(0);
        }
        handlers.shutdownNow();
    }

    @Test
    void aStuckListingEndsAtItsLimit() throws IOException {
        start(Map.of(SCROLL, answerLate(EMPTY_PAGE)));
        QdrantVectorStoreClient client = client(INTERACTIVE_LIMIT_MILLIS);

        long started = System.nanoTime();
        assertThatThrownBy(() -> list(client)).isInstanceOfSatisfying(ExternalServiceException.class, failure -> {
            assertThat(failure.getServiceName()).isEqualTo("Qdrant");
            assertThat(timedOut(failure)).as("按交互类限时结束，没有等到替身的回答").isTrue();
        });
        assertThat(millisSince(started)).isGreaterThanOrEqualTo(INTERACTIVE_LIMIT_MILLIS - TIMER_SLACK_MILLIS);
        assertThat(calls(INTERACTIVE, "failed")).isEqualTo(1);
    }

    /**
     * 先发响应头再停住（计划补充 3：JDK 客户端的请求超时只管到响应头）：同样按交互类限时结束。熔断只看到响应头为止，记的是对方答了。
     */
    @Test
    void aStalledBodyEndsAtTheSameLimit() throws IOException {
        start(Map.of(SCROLL, stallBody(EMPTY_PAGE)));
        QdrantVectorStoreClient client = client(STALLED_BODY_LIMIT_MILLIS);

        long started = System.nanoTime();
        assertThatThrownBy(() -> list(client)).isInstanceOfSatisfying(ExternalServiceException.class,
                failure -> assertThat(timedOut(failure)).as("正文没收完就按限时结束").isTrue());
        assertThat(millisSince(started)).isGreaterThanOrEqualTo(STALLED_BODY_LIMIT_MILLIS - TIMER_SLACK_MILLIS);
        assertThat(calls(INTERACTIVE, "successful")).isEqualTo(1);
        assertThat(calls(INTERACTIVE, "failed")).isZero();
    }

    @Test
    void interactiveAndBulkOpenSeparately() throws IOException {
        start(Map.of(SCROLL, answerLate(EMPTY_PAGE), UPSERT, answer(200, UPDATED)));
        QdrantVectorStoreClient client = client(INTERACTIVE_LIMIT_MILLIS);

        for (int i = 0; i < 5; i++) {
            long attempt = System.nanoTime();
            assertThatThrownBy(() -> list(client)).isInstanceOfSatisfying(ExternalServiceException.class,
                    failure -> assertThat(timedOut(failure)).isTrue());
            assertThat(millisSince(attempt)).as("第 %d 次应等满交互类限时", i + 1)
                    .isGreaterThanOrEqualTo(INTERACTIVE_LIMIT_MILLIS - TIMER_SLACK_MILLIS);
        }
        assertThatThrownBy(() -> list(client)).isInstanceOf(ExternalServiceException.class)
                .cause().isInstanceOfSatisfying(CallRejectedException.class, rejected -> {
                    assertThat(rejected.reason()).isEqualTo(CallRejectedException.Reason.BREAKER);
                    assertThat(rejected.target()).isEqualTo(INTERACTIVE);
                    assertThat(rejected.lane()).isEqualTo(STABLE);
                });
        // 第 6 次就地被拒由上面的拒绝原因证明。前 5 次在 300 毫秒内未必都送到了替身（JVM 刚启动时建连接也可能超时），所以只核对上限。
        assertThat(received(SCROLL)).as("Qdrant 至多收到前 5 次").isLessThanOrEqualTo(5);

        client.upsert(VectorWorkload.BULK, List.of(new VectorPoint(UUID.randomUUID().toString(), new float[]{0.1F, 0.2F},
                Map.of("tenant_id", "t1", "content", "synthetic"))));
        assertThat(received(UPSERT)).as("交互类打开后，上传照常").isEqualTo(1);
    }

    @Test
    void ordinaryErrorsDoNotOpen() throws IOException {
        AtomicInteger status = new AtomicInteger();
        start(Map.of(SCROLL, exchange -> answer(status.get(), "{\"status\":{\"error\":\"synthetic\"}}").respond(exchange)));
        // 这里不测限时：给足 5 秒，免得 JVM 里第一个请求加载类的耗时被当成超时。
        QdrantVectorStoreClient client = client(5000);

        for (int code : new int[]{400, 404, 409, 500}) {
            status.set(code);
            for (int i = 0; i < 20; i++) {
                assertThatThrownBy(() -> list(client)).isInstanceOfSatisfying(ExternalServiceException.class,
                        failure -> assertThat(failure.getStatusCode()).isEqualTo(code));
            }
        }
        assertThat(received(SCROLL)).isEqualTo(80);
        assertThat(transitions(INTERACTIVE, "open")).isZero();
        assertThat(calls(INTERACTIVE, "successful")).as("这些都是对方答了").isEqualTo(80);
    }

    @Test
    void overloadedAnswersOpen() throws IOException {
        AtomicInteger status = new AtomicInteger();
        start(Map.of(SCROLL, exchange -> answer(status.get(), "{\"status\":{\"error\":\"synthetic\"}}").respond(exchange)));
        QdrantVectorStoreClient client = client(5000);

        for (int code : new int[]{429, 502, 503, 504}) {
            startOver();
            status.set(code);
            double opened = transitions(INTERACTIVE, "open");
            int sent = received(SCROLL);
            for (int i = 0; i < 5; i++) {
                assertThatThrownBy(() -> list(client)).isInstanceOfSatisfying(ExternalServiceException.class,
                        failure -> assertThat(failure.getStatusCode()).isEqualTo(code));
            }
            assertThat(transitions(INTERACTIVE, "open")).as("收到 5 次 %d 应打开", code).isEqualTo(opened + 1);
            assertThatThrownBy(() -> list(client)).isInstanceOf(ExternalServiceException.class)
                    .hasCauseInstanceOf(CallRejectedException.class);
            assertThat(received(SCROLL)).isEqualTo(sent + 5);
        }
    }

    @Test
    void embeddingHasNoBreaker() throws IOException {
        start(Map.of(EMBEDDINGS, answer(503, "{\"error\":{\"message\":\"synthetic\"}}")));
        RagVectorProperties properties = new RagVectorProperties();
        properties.setQwenBaseUrl("http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1");
        properties.setQwenApiKey(UUID.randomUUID().toString());
        QwenEmbeddingClient embedding = new QwenEmbeddingClient(new ObjectMapper(), properties);

        for (int i = 0; i < 20; i++) {
            assertThatThrownBy(() -> embedding.embedDocuments(List.of("synthetic text")))
                    .isInstanceOfSatisfying(ExternalServiceException.class, failure -> assertThat(failure.getStatusCode()).isEqualTo(503));
        }
        assertThat(received(EMBEDDINGS)).as("每次都真的发了请求").isEqualTo(20);
    }

    private void start(Map<String, Answer> answers) throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.setExecutor(handlers);
        upstream.createContext("/", exchange -> {
            String key = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
            received.add(key);
            try {
                exchange.getRequestBody().readAllBytes();
                answers.getOrDefault(key, answer(404, "{}")).respond(exchange);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // 客户端到点已经断开，替身晚到的回答写不出去。
            } finally {
                exchange.close();
            }
        });
        upstream.start();
    }

    private QdrantVectorStoreClient client(int interactiveTimeoutMillis) {
        RagVectorProperties properties = new RagVectorProperties();
        properties.setQdrantUrl("http://127.0.0.1:" + upstream.getAddress().getPort());
        properties.setCollectionName(COLLECTION);
        properties.setInteractiveTimeoutMillis(interactiveTimeoutMillis);
        return new QdrantVectorStoreClient(new ObjectMapper(), properties, resilience);
    }

    /** 文档列表读的那一种：交互类的分页读取。 */
    private static void list(QdrantVectorStoreClient client) {
        client.scroll(VectorWorkload.INTERACTIVE, Map.of("tenant_id", "t1"), 10, false);
    }

    private static Answer answer(int status, String body) {
        return exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("Connection", "close");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        };
    }

    private Answer answerLate(String body) {
        return exchange -> {
            finished.await(ANSWER_AFTER.toMillis(), TimeUnit.MILLISECONDS);
            answer(200, body).respond(exchange);
        };
    }

    private Answer stallBody(String body) {
        return exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            int half = bytes.length / 2;
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("Connection", "close");
            exchange.sendResponseHeaders(200, bytes.length);
            OutputStream output = exchange.getResponseBody();
            output.write(bytes, 0, half);
            output.flush();
            finished.await(ANSWER_AFTER.toMillis(), TimeUnit.MILLISECONDS);
            output.write(bytes, half, bytes.length - half);
        };
    }

    private int received(String key) {
        return Collections.frequency(received, key);
    }

    private void startOver() {
        resilience.apply(ResilienceSettings.DISABLED);
        resilience.apply(enforce());
    }

    private double calls(String target, String kind) {
        Timer timer = meters.find("resilience4j.circuitbreaker.calls").tags("target", target, "lane", STABLE, "kind", kind).timer();
        return timer == null ? 0 : timer.count();
    }

    private double transitions(String target, String state) {
        Counter counter = meters.find("fleet.resilience.transitions").tags("target", target, "lane", STABLE, "state", state).counter();
        return counter == null ? 0 : counter.count();
    }

    private static boolean timedOut(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof TimeoutException || current instanceof HttpTimeoutException) {
                return true;
            }
        }
        return false;
    }

    private static long millisSince(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    private static ResilienceSettings enforce() {
        return new ResilienceSettings(ResilienceMode.ENFORCE,
                new Limits(WindowType.COUNT, 10, 5, 50f, Duration.ofSeconds(10), 50), 32, Map.of());
    }

    /** 替身对一个请求的回答。 */
    @FunctionalInterface
    private interface Answer {
        void respond(HttpExchange exchange) throws IOException, InterruptedException;
    }
}
