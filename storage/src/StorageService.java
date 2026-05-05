import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * Minimal HTTP storage service for file/folder operations.
 * Serves from a data root (e.g. /data). API:
 * GET /health
 * GET /files?path=/ -> list directory (JSON). path to file -> file content.
 * POST /folders -> body or query path= -> create directory
 * POST /files -> query path=, body = content -> create file
 * PUT /files?path= -> body = content -> overwrite file
 * DELETE /files?path= -> delete file
 * DELETE /folders?path= -> delete directory (recursive)
 */
public final class StorageService {
    private final Path dataRoot;

    // Simple per-process metrics for storage operations.
    private final AtomicLong readCount = new AtomicLong();
    private final AtomicLong writeCount = new AtomicLong();
    private final AtomicLong deleteCount = new AtomicLong();
    private final AtomicLong bytesRead = new AtomicLong();
    private final AtomicLong bytesWritten = new AtomicLong();

    public StorageService(Path dataRoot) {
        this.dataRoot = dataRoot.normalize().toAbsolutePath();
    }

    public static void main(String[] args) throws Exception {
        String dataDir = System.getenv("DATA_DIR");
        if (dataDir == null || dataDir.isBlank()) dataDir = "/data";
        Path root = Paths.get(dataDir).toAbsolutePath();
        if (!Files.exists(root)) Files.createDirectories(root);

        int port = 8080;
        if (args != null && args.length > 0) {
            try { port = Integer.parseInt(args[0]); } catch (NumberFormatException ignored) {}
        }

        StorageService service = new StorageService(root);
        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
        server.createContext("/health", service.new HealthHandler());
        server.createContext("/metrics", service.new MetricsHandler());
        server.createContext("/files", service.new FilesHandler());
        server.createContext("/folders", service.new FoldersHandler());
        server.createContext("/chunks", service.new ChunksHandler());
        server.createContext("/", (exchange -> send(exchange, 404, "Not Found\n")));
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();
        System.out.println("StorageService listening on :" + port + " dataRoot=" + root);
    }

    private Path resolve(String pathParam) {
        if (pathParam == null || pathParam.isBlank()) pathParam = "/";
        pathParam = pathParam.replace('\\', '/').replaceAll("/+", "/").trim();
        if (!pathParam.startsWith("/")) pathParam = "/" + pathParam;
        Path p = dataRoot.resolve(pathParam.substring(1)).normalize();
        if (!p.startsWith(dataRoot)) throw new SecurityException("path escapes root");
        return p;
    }

    private static String getQueryParam(URI uri, String name) {
        String q = uri.getQuery();
        if (q == null) return null;
        for (String part : q.split("&")) {
            int eq = part.indexOf('=');
            if (eq >= 0 && part.substring(0, eq).trim().equals(name)) {
                return java.net.URLDecoder.decode(part.substring(eq + 1).trim(), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private final class HealthHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "Method Not Allowed");
                return;
            }
            String json = "{\"status\":\"ok\",\"service\":\"storage\",\"time\":\"" + Instant.now() + "\"}\n";
            Headers h = exchange.getResponseHeaders();
            h.set("Content-Type", "application/json; charset=utf-8");
            send(exchange, 200, json);
        }
    }

    /** GET /metrics: basic counts for this storage node. */
    private final class MetricsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "Method Not Allowed");
                return;
            }
            String json = "{"
                + "\"reads\":" + readCount.get()
                + ",\"writes\":" + writeCount.get()
                + ",\"deletes\":" + deleteCount.get()
                + ",\"bytesRead\":" + bytesRead.get()
                + ",\"bytesWritten\":" + bytesWritten.get()
                + "}\n";
            Headers h = exchange.getResponseHeaders();
            h.set("Content-Type", "application/json; charset=utf-8");
            send(exchange, 200, json);
        }
    }

    private final class FilesHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String reqPath = exchange.getRequestURI().getPath();
            if (reqPath != null && reqPath.endsWith("/move")) {
                handleMove(exchange);
                return;
            }
            if (reqPath != null && reqPath.endsWith("/copy")) {
                handleCopy(exchange);
                return;
            }
            String pathParam = getQueryParam(exchange.getRequestURI(), "path");
            String method = exchange.getRequestMethod();
            try {
                Path resolved = resolve(pathParam);
                if ("GET".equalsIgnoreCase(method)) {
                    if (!Files.exists(resolved)) {
                        send(exchange, 404, "Not Found");
                        return;
                    }
                    if (Files.isDirectory(resolved)) {
                        List<String> names = new ArrayList<>();
                        try (var s = Files.list(resolved)) {
                            for (Path child : s.sorted().collect(Collectors.toList())) {
                                names.add(child.getFileName().toString());
                            }
                        }
                        StringBuilder json = new StringBuilder("[");
                        for (int i = 0; i < names.size(); i++) {
                            Path c = resolved.resolve(names.get(i));
                            String type = Files.isDirectory(c) ? "dir" : "file";
                            long size = Files.isDirectory(c) ? 0 : size(c);
                            long mod = Files.getLastModifiedTime(c).toMillis();
                            if (i > 0) json.append(",");
                            json.append("{\"name\":\"").append(escapeJson(names.get(i)))
                                .append("\",\"type\":\"").append(type)
                                .append("\",\"size\":").append(size)
                                .append(",\"modified\":").append(mod).append("}");
                        }
                        json.append("]");
                        Headers h = exchange.getResponseHeaders();
                        h.set("Content-Type", "application/json; charset=utf-8");
                        send(exchange, 200, json.toString());
                    } else {
                        byte[] content = Files.readAllBytes(resolved);
                        readCount.incrementAndGet();
                        bytesRead.addAndGet(content.length);
                        exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                        exchange.sendResponseHeaders(200, content.length);
                        try (OutputStream os = exchange.getResponseBody()) { os.write(content); }
                    }
                    return;
                }
                if ("POST".equalsIgnoreCase(method)) {
                    byte[] body = readBody(exchange);
                    if (Files.exists(resolved)) {
                        send(exchange, 409, "Already exists");
                        return;
                    }
                    Files.createDirectories(resolved.getParent());
                    Files.write(resolved, body);
                    writeCount.incrementAndGet();
                    if (body != null) bytesWritten.addAndGet(body.length);
                    send(exchange, 201, "Created");
                    return;
                }
                if ("PUT".equalsIgnoreCase(method)) {
                    byte[] body = readBody(exchange);
                    Files.createDirectories(resolved.getParent());
                    Files.write(resolved, body);
                    writeCount.incrementAndGet();
                    if (body != null) bytesWritten.addAndGet(body.length);
                    send(exchange, 200, "OK");
                    return;
                }
                if ("DELETE".equalsIgnoreCase(method)) {
                    if (!Files.exists(resolved)) {
                        send(exchange, 404, "Not Found");
                        return;
                    }
                    if (Files.isDirectory(resolved)) {
                        send(exchange, 400, "Use DELETE /folders for directories");
                        return;
                    }
                    long sz = size(resolved);
                    Files.delete(resolved);
                    deleteCount.incrementAndGet();
                    if (sz > 0) bytesWritten.addAndGet(-sz);
                    send(exchange, 200, "OK");
                    return;
                }
                send(exchange, 405, "Method Not Allowed");
            } catch (SecurityException e) {
                send(exchange, 403, "Forbidden");
            } catch (Exception e) {
                e.printStackTrace();
                send(exchange, 500, "Error: " + e.getMessage());
            }
        }

        private long size(Path p) {
            try { return Files.size(p); } catch (IOException e) { return 0; }
        }

        private String escapeJson(String s) {
            if (s == null) return "";
            return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
        }

        private void handleMove(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "Method Not Allowed");
                return;
            }
            String fromParam = getQueryParam(exchange.getRequestURI(), "from");
            String toParam = getQueryParam(exchange.getRequestURI(), "to");
            if (fromParam == null || toParam == null || fromParam.isBlank() || toParam.isBlank()) {
                send(exchange, 400, "from and to query params required");
                return;
            }
            try {
                Path from = resolve(fromParam);
                Path to = resolve(toParam);
                if (!Files.exists(from)) {
                    send(exchange, 404, "Source not found");
                    return;
                }
                if (Files.exists(to)) {
                    send(exchange, 409, "Destination already exists");
                    return;
                }
                Files.createDirectories(to.getParent());
                if (Files.isDirectory(from)) {
                    copyRecursive(from, to);
                    deleteRecursive(from);
                } else {
                    Files.move(from, to);
                }
                send(exchange, 200, "OK");
            } catch (SecurityException e) {
                send(exchange, 403, "Forbidden");
            } catch (Exception e) {
                e.printStackTrace();
                send(exchange, 500, "Error: " + e.getMessage());
            }
        }

        private void handleCopy(HttpExchange exchange) throws IOException {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "Method Not Allowed");
                return;
            }
            String fromParam = getQueryParam(exchange.getRequestURI(), "from");
            String toParam = getQueryParam(exchange.getRequestURI(), "to");
            if (fromParam == null || toParam == null || fromParam.isBlank() || toParam.isBlank()) {
                send(exchange, 400, "from and to query params required");
                return;
            }
            try {
                Path from = resolve(fromParam);
                Path to = resolve(toParam);
                if (!Files.exists(from)) {
                    send(exchange, 404, "Source not found");
                    return;
                }
                if (Files.exists(to)) {
                    send(exchange, 409, "Destination already exists");
                    return;
                }
                Files.createDirectories(to.getParent());
                if (Files.isDirectory(from)) {
                    copyRecursive(from, to);
                } else {
                    Files.copy(from, to);
                }
                send(exchange, 200, "OK");
            } catch (SecurityException e) {
                send(exchange, 403, "Forbidden");
            } catch (Exception e) {
                e.printStackTrace();
                send(exchange, 500, "Error: " + e.getMessage());
            }
        }

        private void copyRecursive(Path src, Path dest) throws IOException {
            Files.createDirectories(dest);
            try (var s = Files.list(src)) {
                for (Path p : s.collect(Collectors.toList())) {
                    Path target = dest.resolve(p.getFileName());
                    if (Files.isDirectory(p)) copyRecursive(p, target);
                    else Files.copy(p, target);
                }
            }
        }

        private void deleteRecursive(Path dir) throws IOException {
            try (var stream = Files.list(dir)) {
                for (Path p : stream.collect(Collectors.toList())) {
                    if (Files.isDirectory(p)) deleteRecursive(p);
                    else Files.delete(p);
                }
            }
            Files.delete(dir);
        }
    }

    private final class FoldersHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            String pathParam = getQueryParam(exchange.getRequestURI(), "path");
            if (pathParam == null || pathParam.isBlank() && "POST".equalsIgnoreCase(method)) {
                byte[] body = readBody(exchange);
                if (body.length > 0) pathParam = new String(body, StandardCharsets.UTF_8).trim();
            }
            if (pathParam == null || pathParam.isBlank()) {
                send(exchange, 400, "path required");
                return;
            }
            try {
                Path resolved = resolve(pathParam);
                if ("POST".equalsIgnoreCase(method)) {
                    if (Files.exists(resolved)) {
                        send(exchange, 409, "Already exists");
                        return;
                    }
                    Files.createDirectories(resolved);
                    send(exchange, 201, "Created");
                    return;
                }
                if ("DELETE".equalsIgnoreCase(method)) {
                    if (!Files.exists(resolved)) {
                        send(exchange, 404, "Not Found");
                        return;
                    }
                    if (!Files.isDirectory(resolved)) {
                        send(exchange, 400, "Not a directory");
                        return;
                    }
                    deleteRecursive(resolved);
                    send(exchange, 200, "OK");
                    return;
                }
                send(exchange, 405, "Method Not Allowed");
            } catch (SecurityException e) {
                send(exchange, 403, "Forbidden");
            } catch (Exception e) {
                e.printStackTrace();
                send(exchange, 500, "Error: " + e.getMessage());
            }
        }

        private void deleteRecursive(Path dir) throws IOException {
            try (var stream = Files.list(dir)) {
                for (Path p : stream.collect(Collectors.toList())) {
                    if (Files.isDirectory(p)) deleteRecursive(p);
                    else Files.delete(p);
                }
            }
            Files.delete(dir);
        }
    }

    private static byte[] readBody(HttpExchange exchange) throws IOException {
        // Older JDKs used by com.sun.net.httpserver.Headers do not support firstValue(),
        // so fall back to getFirst and parse manually.
        String lenHeader = exchange.getRequestHeaders().getFirst("Content-Length");
        long len = 0L;
        if (lenHeader != null && !lenHeader.isBlank()) {
            try {
                len = Long.parseLong(lenHeader.trim());
            } catch (NumberFormatException ignored) {
                len = 0L;
            }
        }
        if (len <= 0) {
            InputStream in = exchange.getRequestBody();
            return in.readAllBytes();
        }
        byte[] buf = new byte[(int) len];
        try (InputStream in = exchange.getRequestBody()) {
            int off = 0;
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r <= 0) break;
                off += r;
            }
        }
        return buf;
    }

    /** Store/retrieve encrypted chunks by fileId and chunk index. PUT /chunks/{fileId}/{index} body=bytes, GET returns bytes. */
    private final class ChunksHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            if (path == null || !path.startsWith("/chunks/")) {
                send(exchange, 400, "Bad path");
                return;
            }
            String rest = path.substring("/chunks/".length()).trim();
            String[] parts = rest.split("/", 2);
            if (parts.length < 2) {
                send(exchange, 400, "Need /chunks/{fileId}/{index}");
                return;
            }
            String fileId = parts[0];
            int chunkIndex;
            try {
                chunkIndex = Integer.parseInt(parts[1]);
            } catch (NumberFormatException e) {
                send(exchange, 400, "Invalid chunk index");
                return;
            }
            if (fileId.contains("..") || fileId.isEmpty()) {
                send(exchange, 403, "Forbidden");
                return;
            }
            Path chunkPath = dataRoot.resolve(".chunks").resolve(fileId).resolve(String.valueOf(chunkIndex)).normalize();
            if (!chunkPath.startsWith(dataRoot)) {
                send(exchange, 403, "Forbidden");
                return;
            }
            try {
                if ("PUT".equalsIgnoreCase(exchange.getRequestMethod()) || "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    byte[] body = readBody(exchange);
                    Files.createDirectories(chunkPath.getParent());
                    Files.write(chunkPath, body);
                    send(exchange, 200, "OK");
                    return;
                }
                if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                    if (!Files.exists(chunkPath)) {
                        send(exchange, 404, "Not Found");
                        return;
                    }
                    byte[] content = Files.readAllBytes(chunkPath);
                    exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                    exchange.sendResponseHeaders(200, content.length);
                    try (OutputStream os = exchange.getResponseBody()) { os.write(content); }
                    return;
                }
                if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                    if (Files.exists(chunkPath)) Files.delete(chunkPath);
                    send(exchange, 200, "OK");
                    return;
                }
                send(exchange, 405, "Method Not Allowed");
            } catch (SecurityException e) {
                send(exchange, 403, "Forbidden");
            }
        }
    }

    private static void send(HttpExchange exchange, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
        exchange.close();
    }
}
