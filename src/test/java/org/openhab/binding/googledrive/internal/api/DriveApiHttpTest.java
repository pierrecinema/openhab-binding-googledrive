/*
 * Copyright (c) 2010-2026 Contributors to the openHAB project
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package org.openhab.binding.googledrive.internal.api;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openhab.binding.googledrive.internal.api.dto.DriveFile;

import com.google.gson.Gson;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Tests for the HTTP requests of {@link DriveApi} against a local server that imitates the Drive API.
 *
 * @author Pierrecinema - Initial contribution
 */
@NonNullByDefault
class DriveApiHttpTest {

    /** What the server received. */
    private record Received(String method, String uri, String authorization, String contentType, String contentRange,
            String body) {
    }

    private final List<Received> requests = new CopyOnWriteArrayList<>();
    private final List<String> ranges = new CopyOnWriteArrayList<>();
    private @Nullable HttpServer server;
    private @Nullable DriveApi api;
    private int chunksSeen;
    private byte[] content = new byte[0];
    private int serverErrors;

    @BeforeEach
    void start() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.start();
        this.server = server;
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        api = new DriveApi(client, new Gson(), forceRefresh -> "token-" + forceRefresh, base + "/drive/v3",
                base + "/upload/drive/v3/files");
    }

    @AfterEach
    void stop() {
        HttpServer server = this.server;
        if (server != null) {
            server.stop(0);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String uri = exchange.getRequestURI().toString();
        String range = exchange.getRequestHeaders().getFirst("Content-Range");
        requests.add(new Received(exchange.getRequestMethod(), uri,
                String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")),
                String.valueOf(exchange.getRequestHeaders().getFirst("Content-Type")), String.valueOf(range), body));

        String path = exchange.getRequestURI().getPath();
        if (path.equals("/drive/v3/files/backup1")) {
            sendContent(exchange);
            return;
        }
        int status = 200;
        String response = "{}";
        if (path.equals("/upload/drive/v3/files") && exchange.getRequestMethod().equals("POST")) {
            exchange.getResponseHeaders().add("Location",
                    "http://127.0.0.1:" + exchange.getLocalAddress().getPort() + "/session/1?upload_id=abc");
        } else if (path.equals("/session/1")) {
            if (chunksSeen++ == 0) {
                // The first chunk is only partly accepted, like Google does after a network problem.
                status = 308;
                exchange.getResponseHeaders().add("Range", "bytes=0-4");
            } else {
                status = 200;
                response = "{\"id\":\"file1\",\"name\":\"b.zip\",\"md5Checksum\":\"abc\"}";
            }
        } else if (path.equals("/drive/v3/files/gone")) {
            status = 404;
        } else if (path.equals("/drive/v3/files") && exchange.getRequestMethod().equals("GET")) {
            response = "{\"files\":[{\"id\":\"f1\",\"name\":\"a b.zip\"}]}";
        } else if (path.equals("/drive/v3/about")) {
            response = "{\"storageQuota\":{\"limit\":\"100\",\"usage\":\"40\"}}";
        }
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    /** Answers a download request with the requested range. */
    private void sendContent(HttpExchange exchange) throws IOException {
        if (serverErrors > 0) {
            serverErrors--;
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
            return;
        }
        String[] range = exchange.getRequestHeaders().getFirst("Range").substring("bytes=".length()).split("-");
        byte[] part = Arrays.copyOfRange(content, Integer.parseInt(range[0]), Integer.parseInt(range[1]) + 1);
        ranges.add(range[0] + "-" + range[1]);
        exchange.sendResponseHeaders(206, part.length);
        exchange.getResponseBody().write(part);
        exchange.close();
    }

    private DriveApi api() {
        DriveApi api = this.api;
        assertNotNull(api);
        return api;
    }

    @Test
    void quotaSendsTokenAndEncodedFields() throws GoogleDriveException {
        DriveApi.Quota quota = api().getQuota();
        assertEquals(40, quota.used());
        assertEquals(100L, quota.total());
        Received request = requests.get(0);
        assertEquals("GET", request.method());
        assertEquals("Bearer token-false", request.authorization());
        assertTrue(request.uri().contains("fields=storageQuota%28limit%2Cusage%29"), request.uri());
    }

    @Test
    void listFilesEncodesQueryAndParsesResult() throws GoogleDriveException {
        List<DriveFile> files = api().listFiles("folder'1");
        assertEquals(1, files.size());
        assertEquals("f1", files.get(0).id);
        String uri = requests.get(0).uri();
        assertTrue(uri.contains("q=%27folder%5C%271%27+in+parents"), uri);
        assertTrue(uri.contains("pageSize=1000"), uri);
    }

    @Test
    void missingFileIsNull() throws GoogleDriveException {
        assertNull(api().getFile("gone"));
    }

    @Test
    void trashUsesPatchWithJsonBody() throws GoogleDriveException {
        api().trash("f1");
        Received request = requests.get(0);
        assertEquals("PATCH", request.method());
        assertEquals("{\"trashed\":true}", request.body());
        assertTrue(request.contentType().startsWith("application/json"), request.contentType());
    }

    @Test
    void deleteOfMissingFileIsAccepted() throws GoogleDriveException {
        api().delete("gone");
        assertEquals("DELETE", requests.get(0).method());
    }

    @Test
    void resumableUploadContinuesAfterPartialChunk(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("b.zip");
        Files.writeString(file, "0123456789");

        DriveFile result = api().upload(file, "b.zip", "application/zip", "root", null);

        assertEquals("file1", result.id);
        Received start = requests.get(0);
        assertEquals("POST", start.method());
        assertTrue(start.uri().contains("uploadType=resumable"), start.uri());
        List<Received> puts = requests.stream().filter(r -> r.method().equals("PUT")).toList();
        assertEquals("bytes 0-9/10", puts.get(0).contentRange());
        assertEquals("0123456789", puts.get(0).body());
        // The server confirmed 5 bytes, so the rest is sent from offset 5.
        assertEquals(2, puts.size());
        assertEquals("bytes 5-9/10", puts.get(1).contentRange());
        assertEquals("56789", puts.get(1).body());
    }

    @Test
    void downloadReadsSeveralChunks(@TempDir Path dir) throws Exception {
        content = new byte[DriveApi.CHUNK_SIZE + 10];
        new Random(1).nextBytes(content);
        Path file = dir.resolve("b.zip.part");

        api().download("backup1", content.length, file, null);

        assertArrayEquals(content, Files.readAllBytes(file));
        assertEquals(List.of("0-" + (DriveApi.CHUNK_SIZE - 1), DriveApi.CHUNK_SIZE + "-" + (content.length - 1)),
                ranges);
        assertTrue(requests.get(0).uri().contains("alt=media"));
    }

    @Test
    void downloadContinuesInterruptedFile(@TempDir Path dir) throws Exception {
        content = "0123456789".getBytes(StandardCharsets.UTF_8);
        Path file = Files.writeString(dir.resolve("b.zip.part"), "0123");

        api().download("backup1", content.length, file, null);

        assertEquals("0123456789", Files.readString(file));
        assertEquals(List.of("4-9"), ranges);
    }

    @Test
    void downloadReplacesTooLongFile(@TempDir Path dir) throws Exception {
        content = "0123".getBytes(StandardCharsets.UTF_8);
        Path file = Files.writeString(dir.resolve("b.zip.part"), "something longer");

        api().download("backup1", content.length, file, null);

        assertEquals("0123", Files.readString(file));
    }

    @Test
    void downloadRetriesAfterServerError(@TempDir Path dir) throws Exception {
        content = "0123".getBytes(StandardCharsets.UTF_8);
        serverErrors = 1;
        Path file = dir.resolve("b.zip.part");

        api().download("backup1", content.length, file, null);

        assertEquals("0123", Files.readString(file));
    }

    @Test
    void downloadOfMissingFileFails(@TempDir Path dir) {
        GoogleDriveException e = assertThrows(GoogleDriveException.class,
                () -> api().download("gone", 4, dir.resolve("b.zip.part"), null));
        assertEquals(404, e.getHttpStatus());
    }
}
