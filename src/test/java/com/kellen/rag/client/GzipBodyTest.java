package com.kellen.rag.client;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 压缩正文的解开与封顶。 */
class GzipBodyTest {

    private static final byte[] TEXT = "{\"result\":\"图谱\"}".getBytes(StandardCharsets.UTF_8);

    @Test
    void readsWhatTheServerCompressedAndLeavesTheRestAlone() throws IOException {
        assertThat(GzipBody.decode(encoded("gzip"), gzip(TEXT), 1024)).isEqualTo(TEXT);
        assertThat(GzipBody.decode(encoded("GZIP"), gzip(TEXT), 1024)).isEqualTo(TEXT);
        assertThat(GzipBody.decode(encoded(), TEXT, 1024)).isEqualTo(TEXT);
    }

    /** 几 KB 能解出几百 MB，所以上限管的是解开以后的大小；正好到上限的照常收。 */
    @Test
    void theLimitAppliesToTheDecodedSize() throws IOException {
        byte[] full = new byte[4096];
        assertThat(GzipBody.decode(encoded("gzip"), gzip(full), 4096)).hasSize(4096);
        assertThat(gzip(full)).hasSizeLessThan(100);
        assertThatThrownBy(() -> GzipBody.decode(encoded("gzip"), gzip(full), 4095)).isInstanceOf(IOException.class);
    }

    @Test
    void refusesWhatItCannotDecodeCompletely() {
        byte[] whole = gzip(TEXT);
        byte[] wrongChecksum = whole.clone();
        wrongChecksum[whole.length - 8] ^= 1;
        for (byte[] broken : List.of(Arrays.copyOf(whole, whole.length - 1), Arrays.copyOf(whole, whole.length / 2),
                wrongChecksum, TEXT, new byte[0])) {
            assertThatThrownBy(() -> GzipBody.decode(encoded("gzip"), broken, 1024)).isInstanceOf(IOException.class);
        }
    }

    /** 只说过收得下 gzip，回别的或者压了两层都不认。 */
    @Test
    void refusesEncodingsItNeverAskedFor() {
        for (HttpHeaders headers : List.of(encoded("br"), encoded("gzip, gzip"), encoded("gzip", "gzip"))) {
            assertThatThrownBy(() -> GzipBody.decode(headers, gzip(TEXT), 1024)).isInstanceOf(IOException.class);
        }
    }

    static byte[] gzip(byte[] plain) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream output = new GZIPOutputStream(bytes)) {
            output.write(plain);
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
        return bytes.toByteArray();
    }

    private static HttpHeaders encoded(String... encodings) {
        return HttpHeaders.of(encodings.length == 0 ? Map.of() : Map.of("Content-Encoding", List.of(encodings)),
                (name, value) -> true);
    }
}
