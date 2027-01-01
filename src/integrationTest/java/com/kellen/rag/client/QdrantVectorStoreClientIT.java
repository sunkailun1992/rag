package com.kellen.rag.client;

import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.model.StoredVectorPoint;
import com.kellen.rag.model.VectorPoint;
import com.kellen.resilience.FleetResilience;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.kellen.rag.client.VectorWorkload.BULK;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 摄取用到的写、改、删在真实 Qdrant 上的效果。处理流程的用例用的是内存版向量库，它的行为以这里为准。
 */
@Testcontainers(disabledWithoutDocker = true)
class QdrantVectorStoreClientIT {

    /** 版本与 NAS、流水线里引擎用例用的一致。 */
    @Container
    private static final GenericContainer<?> QDRANT = new GenericContainer<>(DockerImageName.parse(
            "qdrant/qdrant:v1.20.0@sha256:9bfc89f9914fc14876a88c05270685921a55b8877b254a98bcc1cc2f0a424cd2"))
            .withExposedPorts(6333).waitingFor(Wait.forHttp("/readyz").forPort(6333));

    private QdrantVectorStoreClient vectors;
    private String collection;

    @BeforeEach
    void freshCollection() {
        RagVectorProperties properties = new RagVectorProperties();
        properties.setQdrantUrl("http://" + QDRANT.getHost() + ":" + QDRANT.getMappedPort(6333));
        properties.setCollectionName("it-" + UUID.randomUUID());
        collection = properties.getQdrantUrl() + "/collections/" + properties.getCollectionName();
        properties.setEmbeddingDimension(2);
        properties.setHybridWriteEnabled(true);
        vectors = new QdrantVectorStoreClient(new ObjectMapper(), properties, FleetResilience.disabled());
        assertThat(vectors.collectionExists(BULK)).isFalse();
        vectors.ensureCollection(BULK);
        vectors.ensureCollection(BULK); // 每次上传都会确认一遍，已有的不受影响
        assertThat(vectors.collectionExists(BULK)).isTrue();
    }

    @Test
    void aLateWriteReplacesStagedChunksButNeverActiveOnes() {
        vectors.upsert(BULK, List.of(point("a", 0, 1), point("b", 1, 1)));
        vectors.setPayload(BULK, Map.of("tenant_id", "100", "chunk_index", 0), Map.of("document_status", "ACTIVE"));

        vectors.upsert(BULK, List.of(point("a", 0, 2), point("b", 1, 2), point("c", 2, 2)));

        assertThat(stored()).as("启用的原样留着，暂存的换新，没有的照常写入")
                .isEqualTo(Map.of("a", "ACTIVE 1", "b", "STAGING 2", "c", "STAGING 2"));
    }

    @Test
    void deletingOneDocumentKeepsTheRevisionToKeep() {
        vectors.upsert(BULK, List.of(point("a", 0, 1), point("b", 1, 2)));

        vectors.delete(BULK, Map.of("tenant_id", "200"), Map.of());
        assertThat(stored()).hasSize(2);
        vectors.delete(BULK, Map.of("tenant_id", "100"), Map.of("document_revision", 2L));

        assertThat(stored()).isEqualTo(Map.of("b", "STAGING 2"));
    }

    @Test
    void theFirstChunkStandsForTheDocumentWithoutItsText() {
        vectors.upsert(BULK, List.of(point("a", 0, 1), point("b", 1, 1)));

        assertThat(vectors.scrollPayload(BULK, Map.of("tenant_id", "100", "chunk_index", 0), 100, Set.of("chunk_id")))
                .extracting(StoredVectorPoint::payload).containsExactly(Map.of("chunk_id", "a"));
        assertThat(vectors.count(BULK, Map.of("tenant_id", "100"))).isEqualTo(2);
        assertThat(vectors.scroll(BULK, Map.of("chunk_id", "a"), 10, true)).singleElement()
                .extracting(StoredVectorPoint::vectorDimension).isEqualTo(2);
    }

    /** 真的 Qdrant 按请求头压缩，客户端解得开；哪天它不压了，图谱页会变慢，这里先看得到。 */
    @Test
    void qdrantCompressesThePagesTheClientAsksFor() throws Exception {
        vectors.upsert(BULK, List.of(point("a", 0, 1)));

        try (HttpClient http = HttpClient.newHttpClient()) {
            HttpResponse<Void> page = http.send(HttpRequest.newBuilder(URI.create(collection + "/points/scroll"))
                    .header("Content-Type", "application/json").header("Accept-Encoding", "gzip")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"limit\": 10, \"with_payload\": true}")).build(),
                    HttpResponse.BodyHandlers.discarding());
            assertThat(page.headers().firstValue("Content-Encoding")).contains("gzip");
        }
        assertThat(stored()).isEqualTo(Map.of("a", "STAGING 1"));
    }

    /** 每片的状态与版次。 */
    private Map<String, String> stored() {
        Map<String, String> stored = new HashMap<>();
        for (StoredVectorPoint point : vectors.scroll(BULK, Map.of(), 100, false)) {
            stored.put((String) point.payload().get("chunk_id"),
                    point.payload().get("document_status") + " " + point.payload().get("document_revision"));
        }
        return stored;
    }

    private static VectorPoint point(String chunk, int index, long revision) {
        return new VectorPoint(UUID.nameUUIDFromBytes(chunk.getBytes(StandardCharsets.UTF_8)).toString(), new float[]{1, index},
                Map.of("tenant_id", "100", "chunk_id", chunk, "chunk_index", index, "document_revision", revision,
                        "document_status", "STAGING", "content", "第 " + index + " 片"));
    }
}
