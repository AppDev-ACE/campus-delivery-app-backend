package com.example.delivery_backend.storage;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.AppProperties;
import com.example.delivery_backend.common.ImageFiles;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real SDK and HTTP requests to a loopback-only, intentionally small S3 stand-in. */
class DirectPhotoTest {
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 1, 2, 3};
    private static final String TYPE = "image/png";
    private final Map<String, byte[]> files = new ConcurrentHashMap<>();
    private final AtomicInteger ranges = new AtomicInteger();
    private final AtomicInteger fullReads = new AtomicInteger();
    private final HttpClient client = HttpClient.newHttpClient();
    private final PhotoTransfer.Target chat = new PhotoTransfer.Target(PhotoTransfer.Kind.CHAT,
            UUID.randomUUID(), UUID.randomUUID(), "photo-1");
    private StorageService storage;
    private HttpServer bucket;

    @BeforeEach
    void start() throws IOException {
        bucket = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        bucket.createContext("/", this::handle);
        bucket.start();
        var s3 = new AppProperties.S3("http://127.0.0.1:" + bucket.getAddress().getPort(),
                "us-west-004", "private-test", "example", "stand-in");
        storage = new StorageService(new AppProperties(null, null, null,
                new AppProperties.Storage("s3", null, null, s3), null, null, null, null, null, null), Clock.systemUTC());
    }

    @AfterEach
    void stop() {
        bucket.stop(0);
    }

    @Test
    void validatesOnlyThePrefixAndNeverPresignsTheFinalKeyForWriting() throws Exception {
        var grant = storage.beginPhoto(chat, TYPE);
        String put = grant.get("putUrl").toString();
        assertThat(put).contains("/pending/chats/", "X-Amz-Expires=300", "X-Amz-Signature=", "content-type")
                .doesNotContain("stand-in");
        upload(put, PNG);
        var stored = storage.finishPhoto(chat, finish(grant));
        assertThat(stored.contentType()).isEqualTo(TYPE);
        assertThat(stored.size()).isEqualTo(PNG.length);
        assertThat(stored.key()).startsWith("chats/").doesNotContain("pending/");
        assertThat(files).hasSize(1);
        assertThat(ranges.get()).isEqualTo(1);
        assertThat(fullReads.get()).isZero();

        // Replaying an unexpired PUT can only create a new staging object.
        upload(put, new byte[]{9, 9});
        var download = storage.download(stored.key(), TYPE, Instant.now().plusSeconds(90)).orElseThrow();
        assertThat(download.getUrl().toString()).contains("X-Amz-Signature=").doesNotContain("X-Amz-Expires=300");
        assertThat(download.legacy().getStatusCode().value()).isEqualTo(302);
        assertThat(download.grant().getBody()).containsKey("getUrl").doesNotContainKey("file");
        assertThat(fullReads.get()).isZero();
        var image = client.send(HttpRequest.newBuilder(download.getUrl()).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(image.body()).isEqualTo(PNG);
        assertThat(fullReads.get()).isEqualTo(1);
        assertThat(storage.download(stored.key(), TYPE, Instant.now().minusSeconds(1))).isEmpty();
    }

    @Test
    void rejectsOtherUsersOrKindsAndDeletesInvalidFiles() throws Exception {
        var grant = storage.beginPhoto(chat, TYPE);
        upload(grant.get("putUrl").toString(), PNG);
        for (var stranger : new PhotoTransfer.Target[]{
                new PhotoTransfer.Target(chat.kind(), chat.request(), UUID.randomUUID(), chat.clientId()),
                new PhotoTransfer.Target(chat.kind(), UUID.randomUUID(), chat.user(), chat.clientId()),
                new PhotoTransfer.Target(chat.kind(), chat.request(), chat.user(), "different"),
                new PhotoTransfer.Target(PhotoTransfer.Kind.ATTACHMENT, chat.request(), chat.user(), chat.clientId())}) {
            assertThatThrownBy(() -> storage.finishPhoto(stranger, finish(grant))).isInstanceOf(ApiException.class);
        }
        assertThat(files).hasSize(1);
        storage.finishPhoto(chat, finish(grant));
        assertThat(files).hasSize(1);

        for (byte[] invalid : new byte[][]{new byte[]{1, 2, 3}, new byte[(int) ImageFiles.MAX_BYTES + 1]}) {
            var upload = storage.beginPhoto(chat, TYPE);
            upload(upload.get("putUrl").toString(), invalid);
            assertThatThrownBy(() -> storage.finishPhoto(chat, finish(upload)))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(
                            invalid.length > ImageFiles.MAX_BYTES ? "CHAT_IMAGE_SIZE" : "CHAT_IMAGE_INVALID"));
            assertThat(files).hasSize(1);
        }
        assertThatThrownBy(() -> storage.beginPhoto(chat, "text/html")).isInstanceOf(ApiException.class);
        assertThat(fullReads.get()).isZero();
    }

    private PhotoTransfer.Finish finish(Map<String, Object> grant) {
        return new PhotoTransfer.Finish((UUID) grant.get("uploadId"), TYPE);
    }

    private void upload(String url, byte[] bytes) throws Exception {
        var response = client.send(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", TYPE)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(), HttpResponse.BodyHandlers.discarding());
        assertThat(response.statusCode()).isEqualTo(200);
    }

    private void handle(HttpExchange request) throws IOException {
        try (request) {
            String path = request.getRequestURI().getPath();
            var headers = request.getResponseHeaders();
            byte[] data = files.get(path);
            String query = String.valueOf(request.getRequestURI().getQuery());
            if ("GET".equals(request.getRequestMethod()) && query.contains("versions")) {
                String prefix = path.replaceFirst("/$", "") + "/" + query.replaceFirst(".*prefix=([^&]*).*", "$1");
                String found = files.containsKey(prefix) ? "<Version><Key>"
                        + prefix.substring(prefix.indexOf('/', 1) + 1) + "</Key><VersionId>v1</VersionId></Version>" : "";
                byte[] xml = ("<ListVersionsResult><IsTruncated>false</IsTruncated>" + found + "</ListVersionsResult>")
                        .getBytes(StandardCharsets.UTF_8);
                headers.set("Content-Type", "application/xml");
                request.sendResponseHeaders(200, xml.length);
                request.getResponseBody().write(xml);
                return;
            }
            switch (request.getRequestMethod()) {
                case "PUT" -> {
                    String source = request.getRequestHeaders().getFirst("x-amz-copy-source");
                    if (source == null) {
                        files.put(path, request.getRequestBody().readAllBytes());
                        request.sendResponseHeaders(200, -1);
                    } else {
                        String from = "/" + source.replaceFirst("^/", "").split("[?]")[0];
                        files.put(path, files.get(from));
                        headers.set("Content-Type", "application/xml");
                        byte[] xml = "<CopyObjectResult><ETag>abc</ETag></CopyObjectResult>".getBytes(StandardCharsets.UTF_8);
                        request.sendResponseHeaders(200, xml.length);
                        request.getResponseBody().write(xml);
                    }
                }
                case "HEAD" -> {
                    if (data != null) {
                        headers.set("Content-Length", String.valueOf(data.length));
                        headers.set("Content-Type", TYPE);
                        headers.set("ETag", "\"abc\"");
                        headers.set("Last-Modified", DateTimeFormatter.RFC_1123_DATE_TIME
                                .format(Instant.now().atZone(ZoneOffset.UTC)));
                    }
                    request.sendResponseHeaders(data == null ? 404 : 200, -1);
                }
                case "GET" -> {
                    boolean range = "bytes=0-7".equals(request.getRequestHeaders().getFirst("Range"));
                    if (range) {
                        ranges.incrementAndGet();
                        data = Arrays.copyOf(data, Math.min(data.length, 8));
                    } else {
                        fullReads.incrementAndGet();
                    }
                    request.sendResponseHeaders(range ? 206 : 200, data.length);
                    request.getResponseBody().write(data);
                }
                case "DELETE" -> {
                    // Like B2: only a delete that names the version frees the file.
                    if (query.contains("versionId=v1")) files.remove(path);
                    request.sendResponseHeaders(204, -1);
                }
                default -> request.sendResponseHeaders(405, -1);
            }
        }
    }
}
