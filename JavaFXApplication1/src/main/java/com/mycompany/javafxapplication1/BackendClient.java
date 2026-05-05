package com.mycompany.javafxapplication1;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Flow;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

/**
 * HTTP client for load balancer: health, file and folder APIs.
 * Paths are encoded for query params. Progress is reported via callback where supported.
 */
public final class BackendClient {
    private final HttpClient http;
    private final String baseUrl;
    private volatile String lastStorageNode; // set from X-Storage-Node response header

    public BackendClient(String baseUrl) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    }

    public String getHealth() throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/health"))
            .timeout(Duration.ofSeconds(8))
            .GET()
            .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        return resp.statusCode() + " " + resp.body();
    }

    private static String encodePath(String path) {
        if (path == null || path.isEmpty()) return "/";
        return URLEncoder.encode(path, StandardCharsets.UTF_8);
    }

    /** Last storage node that served a response (from X-Storage-Node header). */
    public String getLastStorageNode() { return lastStorageNode; }

    /**
     * List directory contents. Returns parsed entries (name, type, size, modified).
     * Sets lastStorageNode from response header.
     */
    public List<FileEntry> listFiles(String path) throws IOException, InterruptedException {
        String q = "?path=" + encodePath(path);
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/files" + q))
            .timeout(Duration.ofSeconds(90))
            .GET();
        addUserContextHeaders(builder);
        HttpRequest req = builder.build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        lastStorageNode = resp.headers().firstValue("X-Storage-Node").orElse(null);
        if (resp.statusCode() != 200) {
            System.out.println("[BACKEND] List failed: " + resp.statusCode() + " " + resp.body());
            throw new IOException("List failed: " + resp.statusCode() + " " + resp.body());
        }
        System.out.println("[BACKEND] List success: " + resp.body());
        return parseListJson(resp.body());
    }

    /**
     * Create a directory.
     */
    public void createFolder(String path) throws IOException, InterruptedException {
        String q = "?path=" + encodePath(path);
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/folders" + q))
            .timeout(Duration.ofSeconds(30))
            .POST(HttpRequest.BodyPublishers.noBody());
        addUserContextHeaders(builder);
        HttpRequest req = builder.build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        lastStorageNode = resp.headers().firstValue("X-Storage-Node").orElse(null);
        if (resp.statusCode() != 201 && resp.statusCode() != 200) {
            throw new IOException("Create folder failed: " + resp.statusCode() + " " + resp.body());
        }
    }

    /** Callback for byte-level progress: (bytesSent, totalBytes). */
    public interface ProgressCallback {
        void onProgress(long bytesSent, long totalBytes);
    }

    /**
     * Create a file with content (POST). Reports byte-level progress via callback.
     */
    public void createFile(String path, byte[] content, ProgressCallback progress) throws IOException, InterruptedException {
        byte[] body = content != null ? content : new byte[0];
        String q = "?path=" + encodePath(path);
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/files" + q))
            .timeout(Duration.ofSeconds(60))
            .header("Content-Type", "application/octet-stream")
            .POST(byteArrayPublisherWithProgress(body, progress));
        addUserContextHeaders(builder);
        HttpRequest req = builder.build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        lastStorageNode = resp.headers().firstValue("X-Storage-Node").orElse(null);
        if (resp.statusCode() != 201 && resp.statusCode() != 200) {
            throw new IOException("Create file failed: " + resp.statusCode() + " " + resp.body());
        }
    }

    /**
     * Create a file with content (POST). No progress callback.
     */
    public void createFile(String path, byte[] content) throws IOException, InterruptedException {
        createFile(path, content, null);
    }

    /**
     * Overwrite file content (PUT) with byte-level progress.
     */
    public void saveFileContent(String path, byte[] content, ProgressCallback progress) throws IOException, InterruptedException {
        byte[] body = content != null ? content : new byte[0];
        String q = "?path=" + encodePath(path);
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/files" + q))
            .timeout(Duration.ofSeconds(60))
            .header("Content-Type", "application/octet-stream")
            .PUT(byteArrayPublisherWithProgress(body, progress));
        addUserContextHeaders(builder);
        HttpRequest req = builder.build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        lastStorageNode = resp.headers().firstValue("X-Storage-Node").orElse(null);
        if (resp.statusCode() != 200) {
            throw new IOException("Save file failed: " + resp.statusCode() + " " + resp.body());
        }
    }

    /** Overwrite file content (PUT). No progress callback. */
    public void saveFileContent(String path, byte[] content) throws IOException, InterruptedException {
        saveFileContent(path, content, null);
    }

    private static HttpRequest.BodyPublisher byteArrayPublisherWithProgress(byte[] body, ProgressCallback progress) {
        if (progress == null || body.length == 0)
            return HttpRequest.BodyPublishers.ofByteArray(body);
        final int chunkSize = 64 * 1024;
        return HttpRequest.BodyPublishers.fromPublisher(new Flow.Publisher<ByteBuffer>() {
            @Override
            public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
                subscriber.onSubscribe(new Flow.Subscription() {
                    int pos = 0;
                    @Override
                    public void request(long n) {
                        while (n > 0 && pos < body.length) {
                            int len = (int) Math.min(chunkSize, body.length - pos);
                            ByteBuffer buf = ByteBuffer.wrap(body, pos, len);
                            pos += len;
                            subscriber.onNext(buf);
                            progress.onProgress(pos, body.length);
                            n--;
                            if (pos >= body.length) {
                                subscriber.onComplete();
                                return;
                            }
                        }
                        if (pos >= body.length)
                            subscriber.onComplete();
                    }
                    @Override
                    public void cancel() {}
                });
            }
        });
    }

    /**
     * Get file content as bytes.
     */
    public byte[] getFileContent(String path) throws IOException, InterruptedException {
        String q = "?path=" + encodePath(path);
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/files" + q))
            .timeout(Duration.ofSeconds(60))
            .GET();
        addUserContextHeaders(builder);
        HttpRequest req = builder.build();
        HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        lastStorageNode = resp.headers().firstValue("X-Storage-Node").orElse(null);
        if (resp.statusCode() != 200) {
            throw new IOException("Get file failed: " + resp.statusCode());
        }
        return resp.body();
    }


    /**
     * Delete a file.
     */
    public void deleteFile(String path) throws IOException, InterruptedException {
        String q = "?path=" + encodePath(path);
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/files" + q))
            .timeout(Duration.ofSeconds(30))
            .DELETE();
        addUserContextHeaders(builder);
        HttpRequest req = builder.build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        lastStorageNode = resp.headers().firstValue("X-Storage-Node").orElse(null);
        if (resp.statusCode() != 200 && resp.statusCode() != 204) {
            throw new IOException("Delete file failed: " + resp.statusCode() + " " + resp.body());
        }
    }

    /**
     * Delete a folder (recursive).
     */
    public void deleteFolder(String path) throws IOException, InterruptedException {
        String q = "?path=" + encodePath(path);
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/folders" + q))
            .timeout(Duration.ofSeconds(30))
            .DELETE();
        addUserContextHeaders(builder);
        HttpRequest req = builder.build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        lastStorageNode = resp.headers().firstValue("X-Storage-Node").orElse(null);
        if (resp.statusCode() != 200 && resp.statusCode() != 204) {
            throw new IOException("Delete folder failed: " + resp.statusCode() + " " + resp.body());
        }
    }

    /**
     * Move file or folder from one path to another.
     */
    public void moveFile(String fromPath, String toPath) throws IOException, InterruptedException {
        String q = "?from=" + encodePath(fromPath) + "&to=" + encodePath(toPath);
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/files/move" + q))
            .timeout(Duration.ofSeconds(60))
            .POST(HttpRequest.BodyPublishers.noBody());
        addUserContextHeaders(builder);
        HttpRequest req = builder.build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        lastStorageNode = resp.headers().firstValue("X-Storage-Node").orElse(null);
        if (resp.statusCode() != 200) {
            throw new IOException("Move failed: " + resp.statusCode() + " " + resp.body());
        }
    }

    /**
     * Copy file or folder from one path to another.
     */
    public void copyFile(String fromPath, String toPath) throws IOException, InterruptedException {
        String q = "?from=" + encodePath(fromPath) + "&to=" + encodePath(toPath);
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/files/copy" + q))
            .timeout(Duration.ofSeconds(60))
            .POST(HttpRequest.BodyPublishers.noBody());
        addUserContextHeaders(builder);
        HttpRequest req = builder.build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        lastStorageNode = resp.headers().firstValue("X-Storage-Node").orElse(null);
        if (resp.statusCode() != 200) {
            throw new IOException("Copy failed: " + resp.statusCode() + " " + resp.body());
        }
    }

    /**
     * Get ACL entries for a path. Returns list of (user, read, write).
     */
    public List<AclEntry> getAcls(String path) throws IOException, InterruptedException {
        String q = "?path=" + encodePath(path);
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/acls" + q))
            .timeout(Duration.ofSeconds(10))
            .GET();
        addUserContextHeaders(builder);
        HttpRequest req = builder.build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) throw new IOException("Get ACLs failed: " + resp.statusCode());
        return parseAclJson(resp.body());
    }

    /**
     * Get chunk placement info for a path. Returns null if not chunked or on error.
     * chunked: true/false; if true: numChunks, totalSize, chunkSize, chunksByNode (node -> count).
     */
    public ChunkInfo getChunkInfo(String path) throws IOException, InterruptedException {
        String q = "?path=" + encodePath(path);
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/files/chunk-info" + q))
            .timeout(Duration.ofSeconds(10))
            .GET();
        addUserContextHeaders(builder);
        HttpRequest req = builder.build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) return null;
        return parseChunkInfoJson(resp.body());
    }

    /**
     * Fetch JSON metrics from the load balancer (/metrics endpoint).
     */
    public String getMetrics() throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/metrics"))
            .timeout(Duration.ofSeconds(10))
            .GET();
        addUserContextHeaders(builder);
        HttpRequest req = builder.build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new IOException("Metrics request failed: " + resp.statusCode() + " " + resp.body());
        }
        return resp.body();
    }

    public static final class ChunkInfo {
        public final String path;
        public final boolean chunked;
        public final int numChunks;
        public final long totalSize;
        public final int chunkSize;
        public final java.util.Map<String, Integer> chunksByNode; // node name -> count

        public ChunkInfo(String path, boolean chunked, int numChunks, long totalSize, int chunkSize, java.util.Map<String, Integer> chunksByNode) {
            this.path = path;
            this.chunked = chunked;
            this.numChunks = numChunks;
            this.totalSize = totalSize;
            this.chunkSize = chunkSize;
            this.chunksByNode = chunksByNode != null ? chunksByNode : new java.util.HashMap<>();
        }
    }

    private static ChunkInfo parseChunkInfoJson(String json) {
        if (json == null || !json.contains("\"path\"")) return null;
        String path = extractJsonString(json, "path");
        boolean chunked = json.contains("\"chunked\":true");
        int numChunks = extractJsonInt(json, "numChunks", 0);
        long totalSize = extractJsonLong(json, "totalSize", 0L);
        int chunkSize = extractJsonInt(json, "chunkSize", 0);
        java.util.Map<String, Integer> byNode = new java.util.HashMap<>();
        int idx = json.indexOf("\"chunksByNode\":");
        if (idx >= 0) {
            int start = json.indexOf("{", idx);
            int end = json.indexOf("}", start);
            if (start >= 0 && end > start) {
                String block = json.substring(start + 1, end);
                for (String part : block.split(",")) {
                    int colon = part.indexOf(":");
                    if (colon > 0) {
                        String key = part.substring(0, colon).trim().replace("\"", "").replace("\\\"", "\"");
                        String val = part.substring(colon + 1).trim();
                        try {
                            byNode.put(key, Integer.parseInt(val));
                        } catch (NumberFormatException ignored) {}
                    }
                }
            }
        }
        return new ChunkInfo(path, chunked, numChunks, totalSize, chunkSize, byNode);
    }

    private static String extractJsonString(String json, String key) {
        String search = "\"" + key + "\":\"";
        int i = json.indexOf(search);
        if (i < 0) return "";
        i += search.length();
        int end = i;
        while (end < json.length() && json.charAt(end) != '"') {
            if (json.charAt(end) == '\\') end++;
            end++;
        }
        return json.substring(i, end).replace("\\\"", "\"");
    }

    private static int extractJsonInt(String json, String key, int def) {
        String search = "\"" + key + "\":";
        int i = json.indexOf(search);
        if (i < 0) return def;
        i += search.length();
        int end = i;
        while (end < json.length() && (Character.isDigit(json.charAt(end)) || json.charAt(end) == '-')) end++;
        try {
            return Integer.parseInt(json.substring(i, end));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static long extractJsonLong(String json, String key, long def) {
        String search = "\"" + key + "\":";
        int i = json.indexOf(search);
        if (i < 0) return def;
        i += search.length();
        int end = i;
        while (end < json.length() && (Character.isDigit(json.charAt(end)) || json.charAt(end) == '-')) end++;
        try {
            return Long.parseLong(json.substring(i, end));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /**
     * Set ACL for a path and user (read/write permissions).
     */
    public void setAcl(String path, String user, boolean read, boolean write) throws IOException, InterruptedException {
        String q = "?path=" + encodePath(path) + "&user=" + encodePath(user) + "&read=" + read + "&write=" + write;
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/acls" + q))
            .timeout(Duration.ofSeconds(10))
            .POST(HttpRequest.BodyPublishers.noBody());
        addUserContextHeaders(builder);
        HttpRequest req = builder.build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) throw new IOException("Set ACL failed: " + resp.statusCode());
    }

    public static final class AclEntry {
        public final String user;
        public final boolean read;
        public final boolean write;
        public AclEntry(String user, boolean read, boolean write) {
            this.user = user;
            this.read = read;
            this.write = write;
        }
    }

    private static List<AclEntry> parseAclJson(String json) {
        List<AclEntry> list = new ArrayList<>();
        if (json == null || !json.trim().startsWith("[")) return list;
        int i = 0;
        while ((i = json.indexOf("\"user\":\"", i)) >= 0) {
            i += 8;
            int end = json.indexOf("\"", i);
            if (end < 0) break;
            String user = json.substring(i, end).replace("\\\"", "\"");
            int blockEnd = json.indexOf("}", end);
            String block = blockEnd > end ? json.substring(end, blockEnd) : "";
            boolean read = block.contains("\"read\":true");
            boolean write = block.contains("\"write\":true");
            list.add(new AclEntry(user, read, write));
            i = blockEnd + 1;
        }
        return list;
    }

    /**
     * Attach the current session user/role (if any) so the load balancer can enforce ACLs.
     */
    private void addUserContextHeaders(HttpRequest.Builder builder) {
        String user = SessionManager.getCurrentUser();
        String role = SessionManager.getCurrentRole();
        if (user != null && !user.isBlank()) {
            builder.header("X-User", user);
        }
        if (role != null && !role.isBlank()) {
            builder.header("X-Role", role);
        }
    }

    /** Simple DTO for list response. */
    public static final class FileEntry {
        public final String name;
        public final String type; // "file" or "dir"
        public final long size;
        public final long modified;

        public FileEntry(String name, String type, long size, long modified) {
            this.name = name;
            this.type = type;
            this.size = size;
            this.modified = modified;
        }
    }

    private static List<FileEntry> parseListJson(String json) {
        List<FileEntry> list = new ArrayList<>();
        if (json == null || !json.trim().startsWith("[")) return list;
        // Minimal parser: [{"name":"x","type":"file","size":0,"modified":0},...]
        int i = 1;
        while (i < json.length()) {
            int nameKey = json.indexOf("\"name\":\"", i);
            if (nameKey < 0) break;
            int nameValueStart = nameKey + 8; // skip "name":"
            int nameEnd = json.indexOf("\"", nameValueStart);
            if (nameEnd < 0) break;
            String name = unescapeJson(json.substring(nameValueStart, nameEnd));

            int typeKey = json.indexOf("\"type\":\"", nameEnd);
            if (typeKey < 0) break;
            int typeValueStart = typeKey + 8; // skip "type":"
            int typeEnd = json.indexOf("\"", typeValueStart);
            if (typeEnd < 0) break;
            String type = json.substring(typeValueStart, typeEnd);

            long size = 0;
            int sizeStart = json.indexOf("\"size\":", typeEnd);
            if (sizeStart >= 0) {
                sizeStart += 7;
                int sizeEnd = sizeStart;
                while (sizeEnd < json.length() && (Character.isDigit(json.charAt(sizeEnd)) || json.charAt(sizeEnd) == '-')) sizeEnd++;
                try {
                    size = Long.parseLong(json.substring(sizeStart, sizeEnd));
                } catch (NumberFormatException ignored) {}
            }

            long modified = 0;
            int modStart = json.indexOf("\"modified\":", typeEnd);
            if (modStart >= 0) {
                modStart += 11;
                int modEnd = modStart;
                while (modEnd < json.length() && (Character.isDigit(json.charAt(modEnd)) || json.charAt(modEnd) == '-')) modEnd++;
                try {
                    modified = Long.parseLong(json.substring(modStart, modEnd));
                } catch (NumberFormatException ignored) {}
            }

            if (name != null && !name.isBlank())
                list.add(new FileEntry(name, type != null ? type : "file", size, modified));
            i = json.indexOf("}", i) + 1;
            if (i <= 0) break;
        }
        System.out.println("list" + list);
        return list;
    }

    private static String unescapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\n", "\n").replace("\\r", "\r").replace("\\\"", "\"").replace("\\\\", "\\");
    }
}
