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

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.googledrive.internal.api.dto.About;
import org.openhab.binding.googledrive.internal.api.dto.ApiError;
import org.openhab.binding.googledrive.internal.api.dto.DriveFile;
import org.openhab.binding.googledrive.internal.api.dto.FileList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;

/**
 * The {@link DriveApi} is a small client for the Google Drive REST API v3.
 *
 * @author Pierrecinema - Initial contribution
 */
@NonNullByDefault
public class DriveApi {

    /** Storage quota in bytes; total is null for unlimited storage. */
    public record Quota(long used, @Nullable Long total) {
    }

    /** Receives the progress of an upload. */
    @FunctionalInterface
    public interface ProgressListener {
        void progress(long bytesSent, long bytesTotal);
    }

    public static final String FOLDER_MIME_TYPE = "application/vnd.google-apps.folder";
    public static final String ROOT_FOLDER = "root";

    /** Chunk size for resumable uploads, must be a multiple of 256 KiB. */
    static final int CHUNK_SIZE = 8 * 1024 * 1024;

    private static final String DEFAULT_API_URL = "https://www.googleapis.com/drive/v3";
    private static final String DEFAULT_UPLOAD_URL = "https://www.googleapis.com/upload/drive/v3/files";
    private static final String JSON = "application/json; charset=UTF-8";
    private static final int TIMEOUT_SECONDS = 30;
    private static final int CHUNK_TIMEOUT_SECONDS = 300;
    private static final int MAX_CHUNK_RETRIES = 5;
    private static final int HTTP_OK = 200;
    private static final int HTTP_CREATED = 201;
    private static final int HTTP_PARTIAL_CONTENT = 206;
    private static final int HTTP_RESUME_INCOMPLETE = 308;
    private static final int HTTP_UNAUTHORIZED = 401;
    private static final int HTTP_NOT_FOUND = 404;

    private final Logger logger = LoggerFactory.getLogger(DriveApi.class);

    private final HttpClient httpClient;
    private final Gson gson;
    private final TokenProvider tokenProvider;
    private final String apiUrl;
    private final String uploadUrl;

    @FunctionalInterface
    private interface RequestFactory {
        HttpRequest create(String accessToken);
    }

    /** State of a resumable upload session: the next offset, or the finished file. */
    private record UploadState(long offset, @Nullable DriveFile file) {
    }

    public DriveApi(HttpClient httpClient, Gson gson, TokenProvider tokenProvider) {
        this(httpClient, gson, tokenProvider, DEFAULT_API_URL, DEFAULT_UPLOAD_URL);
    }

    /** Constructor with other server addresses, for tests. */
    DriveApi(HttpClient httpClient, Gson gson, TokenProvider tokenProvider, String apiUrl, String uploadUrl) {
        this.httpClient = httpClient;
        this.gson = gson;
        this.tokenProvider = tokenProvider;
        this.apiUrl = apiUrl;
        this.uploadUrl = uploadUrl;
    }

    /**
     * Reads the storage quota of the account.
     */
    public Quota getQuota() throws GoogleDriveException {
        String body = executeOk(
                token -> request(apiUrl + "/about", Map.of("fields", "storageQuota(limit,usage)"), token).GET()
                        .build());
        return parseQuota(gson, body);
    }

    /**
     * Returns the file or folder with the given id, or null if it does not exist (or is not visible to the binding).
     */
    public @Nullable DriveFile getFile(String id) throws GoogleDriveException {
        HttpResponse<String> response = execute(
                token -> request(apiUrl + "/files/" + id, Map.of("fields", DriveFile.FIELDS), token).GET().build());
        if (response.statusCode() == HTTP_NOT_FOUND) {
            return null;
        }
        return fromJson(checkOk(response), DriveFile.class);
    }

    /**
     * Finds a folder by name inside a parent folder. Only folders created by the binding are visible.
     */
    public @Nullable DriveFile findFolder(String name, String parentId) throws GoogleDriveException {
        String query = "name = '" + escapeQuery(name) + "' and mimeType = '" + FOLDER_MIME_TYPE + "' and '"
                + escapeQuery(parentId) + "' in parents and trashed = false";
        List<DriveFile> folders = list(query, "createdTime");
        return folders.isEmpty() ? null : folders.get(0);
    }

    /**
     * Creates a folder inside a parent folder.
     */
    public DriveFile createFolder(String name, String parentId) throws GoogleDriveException {
        String metadata = gson.toJson(Map.of("name", name, "mimeType", FOLDER_MIME_TYPE, "parents", List.of(parentId)));
        String body = executeOk(token -> request(apiUrl + "/files", Map.of("fields", DriveFile.FIELDS), token)
                .header("Content-Type", JSON).POST(BodyPublishers.ofString(metadata, StandardCharsets.UTF_8)).build());
        return requireFile(fromJson(body, DriveFile.class));
    }

    /**
     * Lists all files (no folders) in a folder, oldest first.
     */
    public List<DriveFile> listFiles(String folderId) throws GoogleDriveException {
        String query = "'" + escapeQuery(folderId) + "' in parents and trashed = false and mimeType != '"
                + FOLDER_MIME_TYPE + "'";
        return list(query, "createdTime");
    }

    /**
     * Moves a file to the trash of the Drive (it can be restored for 30 days).
     */
    public void trash(String id) throws GoogleDriveException {
        String body = gson.toJson(Map.of("trashed", true));
        HttpResponse<String> response = execute(
                token -> request(apiUrl + "/files/" + id, Map.of("fields", "id"), token).header("Content-Type", JSON)
                        .method("PATCH", BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build());
        if (response.statusCode() != HTTP_NOT_FOUND) {
            checkOk(response);
        }
    }

    /**
     * Deletes a file permanently.
     */
    public void delete(String id) throws GoogleDriveException {
        HttpResponse<String> response = execute(
                token -> request(apiUrl + "/files/" + id, Map.of(), token).DELETE().build());
        if (response.statusCode() != HTTP_NOT_FOUND) {
            checkOk(response);
        }
    }

    /**
     * Downloads a file into a local file, in chunks. If the local file already contains the first bytes of a
     * download that was interrupted, the download continues behind them. After a network or server error the
     * chunk is requested again.
     *
     * @param id the Drive file id
     * @param size the size of the file in bytes, as reported by Drive
     * @param target the local file; it is created or continued
     * @param listener receives the progress, may be null
     * @throws GoogleDriveException if the download fails
     */
    public void download(String id, long size, Path target, @Nullable ProgressListener listener)
            throws GoogleDriveException, IOException {
        try (FileChannel channel = FileChannel.open(target, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            long offset = channel.size();
            if (offset > size) {
                // More than the file holds: not a part of this file, start again.
                channel.truncate(0);
                offset = 0;
            }
            int failures = 0;
            while (offset < size) {
                long start = offset;
                long end = Math.min(start + CHUNK_SIZE, size) - 1;
                byte[] chunk;
                try {
                    chunk = readChunk(id, start, end, size);
                } catch (GoogleDriveException e) {
                    if (!e.isRetryable() || ++failures > MAX_CHUNK_RETRIES) {
                        throw e;
                    }
                    long delay = 1L << Math.min(failures, 5);
                    logger.debug("Download chunk failed ({}), retry {} in {}s", e.getMessage(), failures, delay);
                    sleep(delay);
                    continue;
                }
                channel.write(ByteBuffer.wrap(chunk), start);
                failures = 0;
                offset = start + chunk.length;
                if (listener != null) {
                    listener.progress(offset, size);
                }
            }
            channel.truncate(size);
        }
        if (listener != null) {
            listener.progress(size, size);
        }
    }

    /**
     * Reads the bytes {@code start} to {@code end} (both inclusive) of a file.
     */
    private byte[] readChunk(String id, long start, long end, long size) throws GoogleDriveException {
        HttpResponse<byte[]> response = executeBytes(
                token -> request(apiUrl + "/files/" + id, Map.of("alt", "media"), token)
                        .timeout(Duration.ofSeconds(CHUNK_TIMEOUT_SECONDS))
                        .header("Range", "bytes=" + start + "-" + end).GET().build());
        int status = response.statusCode();
        byte[] body = response.body();
        if (status != HTTP_OK && status != HTTP_PARTIAL_CONTENT) {
            throw toException(gson, status, new String(body, StandardCharsets.UTF_8));
        }
        // 200 means the server ignored the range and sent the whole file; that is only usable for the first chunk.
        boolean whole = status == HTTP_OK && start == 0 && body.length == size;
        if (status == HTTP_PARTIAL_CONTENT ? body.length != end - start + 1 : !whole) {
            throw new GoogleDriveException("Unexpected size of the downloaded data: " + body.length + " bytes");
        }
        return body;
    }

    /**
     * Uploads a local file into a folder with a resumable upload. The file is sent in chunks; after a network or
     * server error the upload continues from the last byte Google has confirmed.
     *
     * @return the created file, including its MD5 checksum
     * @throws GoogleDriveException if the upload fails; an HTTP status 404 or 410 means the upload session expired
     *             and the upload has to be started again
     */
    public DriveFile upload(Path file, String name, String mimeType, String folderId,
            @Nullable ProgressListener listener) throws GoogleDriveException, IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            long total = channel.size();
            String sessionUrl = startUpload(name, mimeType, folderId, total);
            ByteBuffer buffer = ByteBuffer.allocate((int) Math.min(CHUNK_SIZE, Math.max(total, 1)));
            long offset = 0;
            int failures = 0;

            while (true) {
                int length = (int) Math.min(buffer.capacity(), total - offset);
                buffer.clear();
                buffer.limit(length);
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer, offset + buffer.position()) < 0) {
                        throw new IOException("File " + file + " became shorter during the upload");
                    }
                }
                buffer.flip();

                UploadState state;
                try {
                    state = sendChunk(sessionUrl, buffer, offset, length, total);
                } catch (GoogleDriveException e) {
                    if (!e.isRetryable() || ++failures > MAX_CHUNK_RETRIES) {
                        throw e;
                    }
                    long delay = 1L << Math.min(failures, 5);
                    logger.debug("Upload chunk failed ({}), retry {} in {}s", e.getMessage(), failures, delay);
                    sleep(delay);
                    try {
                        state = queryUpload(sessionUrl, total);
                    } catch (GoogleDriveException queryError) {
                        if (!queryError.isRetryable()) {
                            throw queryError;
                        }
                        // Still no connection: send the same chunk again on the next pass.
                        state = new UploadState(offset, null);
                    }
                }

                DriveFile result = state.file();
                if (result != null) {
                    if (listener != null) {
                        listener.progress(total, total);
                    }
                    return result;
                }
                if (state.offset() > offset) {
                    failures = 0;
                }
                offset = state.offset();
                if (listener != null) {
                    listener.progress(offset, total);
                }
            }
        }
    }

    private String startUpload(String name, String mimeType, String folderId, long total) throws GoogleDriveException {
        String metadata = gson.toJson(Map.of("name", name, "parents", List.of(folderId)));
        HttpResponse<String> response = execute(
                token -> request(uploadUrl, Map.of("uploadType", "resumable", "fields", DriveFile.FIELDS), token)
                        .header("X-Upload-Content-Type", mimeType)
                        .header("X-Upload-Content-Length", String.valueOf(total)).header("Content-Type", JSON)
                        .POST(BodyPublishers.ofString(metadata, StandardCharsets.UTF_8)).build());
        checkOk(response);
        String location = response.headers().firstValue("Location").orElse(null);
        if (location == null || location.isBlank()) {
            throw new GoogleDriveException("Upload session URL missing in response", response.statusCode());
        }
        return location;
    }

    private UploadState sendChunk(String sessionUrl, ByteBuffer chunk, long offset, int length, long total)
            throws GoogleDriveException {
        String range = length == 0 ? "bytes */" + total : "bytes " + offset + "-" + (offset + length - 1) + "/" + total;
        // The buffer is heap based, so the bytes of this chunk are a slice of its backing array.
        HttpResponse<String> response = execute(
                token -> request(sessionUrl, Map.of(), token)
                        .timeout(Duration.ofSeconds(CHUNK_TIMEOUT_SECONDS)).header("Content-Range", range)
                        .header("Content-Type", "application/octet-stream").PUT(BodyPublishers
                                .ofByteArray(chunk.array(), chunk.arrayOffset() + chunk.position(), chunk.remaining()))
                        .build());
        return toUploadState(response);
    }

    private UploadState queryUpload(String sessionUrl, long total) throws GoogleDriveException {
        HttpResponse<String> response = execute(token -> request(sessionUrl, Map.of(), token)
                .header("Content-Range", "bytes */" + total).PUT(BodyPublishers.noBody()).build());
        return toUploadState(response);
    }

    private UploadState toUploadState(HttpResponse<String> response) throws GoogleDriveException {
        int status = response.statusCode();
        if (status == HTTP_OK || status == HTTP_CREATED) {
            return new UploadState(0, requireFile(fromJson(response.body(), DriveFile.class)));
        }
        if (status == HTTP_RESUME_INCOMPLETE) {
            return new UploadState(parseRange(response.headers().firstValue("Range").orElse(null)), null);
        }
        throw toException(gson, status, response.body());
    }

    private List<DriveFile> list(String query, String orderBy) throws GoogleDriveException {
        List<DriveFile> result = new ArrayList<>();
        String pageToken = null;
        do {
            String currentToken = pageToken;
            Map<String, String> params = new LinkedHashMap<>();
            params.put("q", query);
            params.put("orderBy", orderBy);
            params.put("pageSize", "1000");
            params.put("spaces", "drive");
            params.put("fields", "nextPageToken,files(" + DriveFile.FIELDS + ")");
            if (currentToken != null) {
                params.put("pageToken", currentToken);
            }
            String body = executeOk(token -> request(apiUrl + "/files", params, token).GET().build());
            FileList page = fromJson(body, FileList.class);
            List<DriveFile> files = page != null ? page.files : null;
            if (files != null) {
                result.addAll(files);
            }
            pageToken = page != null ? page.nextPageToken : null;
        } while (pageToken != null);
        return result;
    }

    private HttpRequest.Builder request(String url, Map<String, String> params, String accessToken) {
        return HttpRequest.newBuilder(URI.create(withQuery(url, params))).timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                .header("Authorization", "Bearer " + accessToken);
    }

    /**
     * Sends a request; on HTTP 401 the token is refreshed and the request is sent once more.
     */
    private HttpResponse<String> execute(RequestFactory factory) throws GoogleDriveException {
        HttpResponse<String> response = send(factory.create(tokenProvider.getAccessToken(false)));
        if (response.statusCode() == HTTP_UNAUTHORIZED) {
            // The token may have been revoked or expired early, try once with a fresh one.
            response = send(factory.create(tokenProvider.getAccessToken(true)));
        }
        if (response.statusCode() == HTTP_UNAUTHORIZED) {
            throw new GoogleDriveAuthException(errorMessage(gson, response.statusCode(), response.body()));
        }
        return response;
    }

    private String executeOk(RequestFactory factory) throws GoogleDriveException {
        return checkOk(execute(factory));
    }

    private String checkOk(HttpResponse<String> response) throws GoogleDriveException {
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            throw toException(gson, status, response.body());
        }
        return response.body();
    }

    /**
     * Like {@link #execute(RequestFactory)}, but returns the body as bytes.
     */
    private HttpResponse<byte[]> executeBytes(RequestFactory factory) throws GoogleDriveException {
        HttpResponse<byte[]> response = sendBytes(factory.create(tokenProvider.getAccessToken(false)));
        if (response.statusCode() == HTTP_UNAUTHORIZED) {
            response = sendBytes(factory.create(tokenProvider.getAccessToken(true)));
        }
        if (response.statusCode() == HTTP_UNAUTHORIZED) {
            throw new GoogleDriveAuthException(
                    errorMessage(gson, response.statusCode(), new String(response.body(), StandardCharsets.UTF_8)));
        }
        return response;
    }

    private HttpResponse<byte[]> sendBytes(HttpRequest request) throws GoogleDriveException {
        try {
            return httpClient.send(request, BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GoogleDriveException("Request interrupted", e);
        } catch (IOException e) {
            throw new GoogleDriveException("Cannot reach Google Drive: " + e.getMessage(), e);
        }
    }

    private HttpResponse<String> send(HttpRequest request) throws GoogleDriveException {
        try {
            return httpClient.send(request, BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GoogleDriveException("Request interrupted", e);
        } catch (IOException e) {
            throw new GoogleDriveException("Cannot reach Google Drive: " + e.getMessage(), e);
        }
    }

    /**
     * Appends query parameters to a URL.
     */
    static String withQuery(String url, Map<String, String> params) {
        if (params.isEmpty()) {
            return url;
        }
        return url + (url.contains("?") ? "&" : "?") + encodeParams(params);
    }

    /**
     * Encodes parameters as {@code name=value} pairs joined by {@code &}, for a query string or a form body.
     */
    static String encodeParams(Map<String, String> params) {
        StringBuilder result = new StringBuilder();
        params.forEach((name, value) -> {
            if (result.length() > 0) {
                result.append('&');
            }
            result.append(URLEncoder.encode(name, StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(value, StandardCharsets.UTF_8));
        });
        return result.toString();
    }

    private <T> @Nullable T fromJson(String body, Class<T> type) throws GoogleDriveException {
        try {
            return gson.fromJson(body, type);
        } catch (JsonParseException e) {
            throw new GoogleDriveException("Invalid response from Google Drive", e);
        }
    }

    private static DriveFile requireFile(@Nullable DriveFile file) throws GoogleDriveException {
        if (file == null || file.id == null) {
            throw new GoogleDriveException("File missing in response");
        }
        return file;
    }

    private static void sleep(long seconds) throws GoogleDriveException {
        try {
            TimeUnit.SECONDS.sleep(seconds);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GoogleDriveException("Transfer interrupted", e);
        }
    }

    static Quota parseQuota(Gson gson, String body) throws GoogleDriveException {
        About about;
        try {
            about = gson.fromJson(body, About.class);
        } catch (JsonParseException e) {
            throw new GoogleDriveException("Invalid quota response", e);
        }
        About.StorageQuota quota = about != null ? about.storageQuota : null;
        if (quota == null) {
            throw new GoogleDriveException("Quota missing in response");
        }
        Long used = parseLong(quota.usage);
        return new Quota(used != null ? used : 0, parseLong(quota.limit));
    }

    /**
     * Returns the next upload offset from the Range header of a 308 response ("bytes=0-1234" means 1235 bytes
     * were received). A missing header means nothing was received yet.
     */
    static long parseRange(@Nullable String range) {
        if (range == null) {
            return 0;
        }
        int dash = range.lastIndexOf('-');
        if (dash < 0) {
            return 0;
        }
        try {
            return Long.parseLong(range.substring(dash + 1).trim()) + 1;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * Escapes a value for use inside single quotes in a Drive API query.
     */
    static String escapeQuery(String value) {
        return value.replace("\\", "\\\\").replace("'", "\\'");
    }

    /**
     * Builds an exception from a Drive API error body.
     */
    static GoogleDriveException toException(Gson gson, int status, String body) {
        String reason = null;
        try {
            ApiError apiError = gson.fromJson(body, ApiError.class);
            ApiError.Error error = apiError != null ? apiError.error : null;
            List<ApiError.Detail> details = error != null ? error.errors : null;
            reason = details != null && !details.isEmpty() ? details.get(0).reason : null;
        } catch (JsonParseException e) {
            // no structured error
        }
        return new GoogleDriveException(errorMessage(gson, status, body), status, reason, null);
    }

    /**
     * Builds a readable message from a Drive API error body.
     */
    static String errorMessage(Gson gson, int status, String body) {
        try {
            ApiError apiError = gson.fromJson(body, ApiError.class);
            ApiError.Error error = apiError != null ? apiError.error : null;
            if (error != null) {
                String message = error.message;
                List<ApiError.Detail> details = error.errors;
                String reason = details != null && !details.isEmpty() ? details.get(0).reason : null;
                return "HTTP " + status + (reason != null ? " " + reason : "")
                        + (message != null ? ": " + message : "");
            }
        } catch (JsonParseException e) {
            // fall through to the plain status
        }
        return "HTTP " + status;
    }

    private static @Nullable Long parseLong(@Nullable String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
