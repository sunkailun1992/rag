package com.kellen.rag.client;

import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.exception.ExternalServiceException;
import com.kellen.rag.model.StoredVectorPoint;
import com.kellen.rag.model.VectorPoint;
import com.kellen.resilience.FleetResilience;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QdrantVectorStoreClientTest {

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void shouldTreatMissingCollectionAsEmptyOnlyWhenQdrantApiIsHealthy() throws IOException {
        startServer(200);

        assertFalse(client().collectionExists(VectorWorkload.INTERACTIVE));
    }

    @Test
    void shouldReportConfiguredEndpointMismatchInsteadOfTreatingItAsEmptyCollection() throws IOException {
        startServer(404);

        ExternalServiceException exception = assertThrows(
                ExternalServiceException.class, () -> client().collectionExists(VectorWorkload.INTERACTIVE));

        assertEquals("Qdrant API", exception.getServiceName());
        assertEquals(404, exception.getStatusCode());
        assertEquals("Qdrant API 请求失败，HTTP 404", exception.getPublicMessage());
    }

    @Test
    void shouldProvisionReadinessSparseModelKeywordIndexWithoutChangingPoints() throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> indexes = new CopyOnWriteArrayList<>();
        List<String> indexQueries = new CopyOnWriteArrayList<>();
        List<String> unexpected = new CopyOnWriteArrayList<>();
        AtomicInteger collectionReads = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/collections/test-collection", exchange -> {
            if ("PUT".equals(exchange.getRequestMethod())
                    && "/collections/test-collection/index".equals(exchange.getRequestURI().getPath())) {
                indexes.add(mapper.readTree(exchange.getRequestBody()));
                indexQueries.add(exchange.getRequestURI().getQuery());
            } else if ("GET".equals(exchange.getRequestMethod())
                    && "/collections/test-collection".equals(exchange.getRequestURI().getPath())) {
                collectionReads.incrementAndGet();
            } else {
                unexpected.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            }
            byte[] response = "{\"result\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();

        client().ensureCollection(VectorWorkload.BULK);

        assertEquals(Map.of("tenant_id", "keyword", "knowledge_base", "keyword", "document_id", "keyword",
                        "document_code", "keyword", "document_status", "keyword", "file_sha256", "keyword",
                        "content_sha256", "keyword", "sparse_model", "keyword", "chunk_index", "integer"),
                indexes.stream().collect(Collectors.toMap(index -> index.path("field_name").asText(),
                        index -> index.path("field_schema").asText())));
        assertEquals(1, collectionReads.get());
        assertEquals(List.of(), unexpected);
        for (int i = 0; i < indexes.size(); i++) {
            assertEquals(2, indexes.get(i).size());
            assertEquals("wait=true", indexQueries.get(i));
        }
    }

    @Test
    void writingNeverTurnsAnActiveChunkBackIntoAStagedOne() throws IOException {
        List<JsonNode> requests = recordRequests("/collections/test-collection/points");

        client().upsert(VectorWorkload.BULK, List.of(new VectorPoint("p1", new float[]{1, 2}, Map.of("content", "正文"))));

        JsonNode request = requests.getFirst();
        assertEquals("p1", request.path("points").path(0).path("id").asText());
        assertEquals(new ObjectMapper().readTree("""
                {"must_not": [{"key": "document_status", "match": {"value": "ACTIVE"}}]}"""), request.path("update_filter"));
    }

    @Test
    void deletesOnlyWhatMatchesAndIsNotExcepted() throws IOException {
        List<JsonNode> requests = recordRequests("/collections/test-collection/points/delete");

        client().delete(VectorWorkload.BULK, new TreeMap<>(Map.of("document_id", "doc-1", "tenant_id", "100")),
                Map.of("document_revision", 7L));

        assertEquals(new ObjectMapper().readTree("""
                {"filter": {"must": [{"key": "document_id", "match": {"value": "doc-1"}},
                                     {"key": "tenant_id", "match": {"value": "100"}}],
                            "must_not": [{"key": "document_revision", "match": {"value": 7}}]}}"""), requests.getFirst());
    }

    /** 少一个条件就会删到别人的切片，所以条件里有空值时一个也不删。 */
    @Test
    void refusesToDeleteWithAnIncompleteCondition() throws IOException {
        List<JsonNode> requests = recordRequests("/collections/test-collection/points/delete");
        Map<String, Object> missingDocument = new HashMap<>(Map.of("tenant_id", "100"));
        missingDocument.put("document_id", null);
        Map<String, Object> missingRevision = new HashMap<>();
        missingRevision.put("document_revision", null);

        assertThrows(IllegalArgumentException.class, () -> client().delete(VectorWorkload.BULK, Map.of(), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> client().delete(VectorWorkload.BULK, missingDocument, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> client().delete(VectorWorkload.BULK, Map.of("tenant_id", "100"), missingRevision));
        assertEquals(List.of(), requests);
    }

    /** 图谱页每次要取两遍来源身份，各几百 KB，压缩后只剩六分之一。 */
    @Test
    void asksForCompressedPagesAndReadsThem() throws IOException {
        List<String> accepted = new CopyOnWriteArrayList<>();
        scrollReturns(accepted, GzipBodyTest.gzip("""
                {"result": {"points": [{"id": "p1", "payload": {"chunk_id": "第一片"}}], "next_page_offset": null}}"""
                .getBytes(StandardCharsets.UTF_8)));
        Map<String, Object> tenant = Map.of("tenant_id", "100");

        assertEquals(List.of(new StoredVectorPoint("p1", Map.of("chunk_id", "第一片"), 0)),
                client().scrollPayload(VectorWorkload.INTERACTIVE, tenant, 10, Set.of("chunk_id")));
        assertEquals("第一片", client().scroll(VectorWorkload.BULK, tenant, 10, false).getFirst().payload().get("chunk_id"));
        assertEquals(1, client().scrollPage(VectorWorkload.INTERACTIVE, tenant, 10, null).points().size());

        assertEquals(List.of("gzip", "gzip", "gzip"), accepted);
    }

    /** 几十 KB 也能解出几十 MB，上限管的是解开以后。 */
    @Test
    void refusesAPageThatUnpacksBeyondTheLimit() throws IOException {
        byte[] page = new byte[32 * 1024 * 1024 + 1];
        Arrays.fill(page, (byte) ' ');
        byte[] json = "{\"result\": {\"points\": [], \"next_page_offset\": null}}".getBytes(StandardCharsets.UTF_8);
        System.arraycopy(json, 0, page, 0, json.length);
        scrollReturns(new CopyOnWriteArrayList<>(), GzipBodyTest.gzip(page));

        ExternalServiceException refused = assertThrows(ExternalServiceException.class,
                () -> client().scrollPayload(VectorWorkload.BULK, Map.of("tenant_id", "100"), 10, Set.of("chunk_id")));

        assertEquals("Qdrant", refused.getServiceName());
    }

    /** 长切片连同稠密、稀疏两种向量，一条能有一百多 KB，一页 256 条会超过 32 MiB。 */
    @Test
    void asksForSmallerPagesWhenVectorsComeAlong() throws IOException {
        List<JsonNode> requests = recordRequests("/collections/test-collection/points/scroll");

        client().scroll(VectorWorkload.BULK, Map.of("tenant_id", "100"), 1000, true);
        client().scroll(VectorWorkload.BULK, Map.of("tenant_id", "100"), 1000, false);

        assertEquals(List.of(64, 256), requests.stream().map(request -> request.path("limit").asInt()).toList());
    }

    private void scrollReturns(List<String> accepted, byte[] compressed) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/collections/test-collection/points/scroll", exchange -> {
            accepted.add(String.valueOf(exchange.getRequestHeaders().getFirst("Accept-Encoding")));
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            exchange.sendResponseHeaders(200, compressed.length);
            exchange.getResponseBody().write(compressed);
            exchange.close();
        });
        server.start();
    }

    private List<JsonNode> recordRequests(String path) throws IOException {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(path, exchange -> {
            requests.add(new ObjectMapper().readTree(exchange.getRequestBody()));
            byte[] response = "{\"result\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        return requests;
    }

    @Test
    void shouldCreateMissingCollectionWithPayloadKeptInMemory() throws IOException {
        // NAS 机械盘上 payload 放磁盘时，重启或空闲后首个检索的召回与图扩展回读会冷读变慢（实测召回 672 ms）；
        // 知识库切片规模小，payload 常驻内存，向量与索引配置不变。
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> created = new CopyOnWriteArrayList<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/collections/test-collection", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("GET".equals(exchange.getRequestMethod()) && "/collections/test-collection".equals(path)) {
                respond(exchange, 404);
                return;
            }
            if ("PUT".equals(exchange.getRequestMethod()) && "/collections/test-collection".equals(path)) {
                created.add(mapper.readTree(exchange.getRequestBody()));
            }
            byte[] response = "{\"result\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();

        client().ensureCollection(VectorWorkload.BULK);

        assertEquals(1, created.size());
        JsonNode schema = created.getFirst();
        assertTrue(schema.path("on_disk_payload").isBoolean());
        assertFalse(schema.path("on_disk_payload").asBoolean());
        assertEquals("Cosine", schema.path("vectors").path("distance").asText());
        assertEquals(new RagVectorProperties().getEmbeddingDimension(), schema.path("vectors").path("size").asInt());
    }

    private void startServer(int collectionsStatus) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/collections/test-collection", exchange -> respond(exchange, 404));
        server.createContext("/collections", exchange -> respond(exchange, collectionsStatus));
        server.start();
    }

    private QdrantVectorStoreClient client() {
        RagVectorProperties properties = new RagVectorProperties();
        properties.setQdrantUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setCollectionName("test-collection");
        return new QdrantVectorStoreClient(new ObjectMapper(), properties, FleetResilience.disabled());
    }

    private void respond(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }
}
