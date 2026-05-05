import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

/**
 * Load balancer: discovers storage nodes from STORAGE_HOSTS, health-checks them,
 * and proxies /files and /folders to healthy nodes.
 * Scheduling algorithms decide WHICH REQUEST (file operation) to process next, not which node:
 * - FCFS: process the request that arrived first (oldest job in queue).
 * - SJN: process the request with smallest size (Content-Length) next.
 * - RR: process requests in queue order (round-robin among jobs).
 * The chosen job is then sent to a storage node (round-robin over nodes).
 * Set SCHEDULING_ALGORITHM=round_robin|fcfs|sjn (default: round_robin).
 */
public final class LoadBalancer {
    private LoadBalancer() {}

    public static void main(String[] args) throws Exception {
        int port = 8080;
        if (args != null && args.length > 0) {
            try { port = Integer.parseInt(args[0]); } catch (NumberFormatException ignored) {}
        }

        String hostsEnv = System.getenv("STORAGE_HOSTS");
        List<String> storageHosts = new ArrayList<>();
        if (hostsEnv != null && !hostsEnv.isBlank()) {
            for (String h : hostsEnv.split(",")) {
                String s = h.trim();
                if (!s.isEmpty()) {
                    if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://" + s;
                    storageHosts.add(s);
                }
            }
        }
        System.out.println("STORAGE_HOSTS=" + storageHosts);
        String scheduling = System.getenv("SCHEDULING_ALGORITHM");
        if (scheduling == null || scheduling.isBlank()) scheduling = "round_robin";
        scheduling = scheduling.toLowerCase().replace("-", "_");
        System.out.println("LoadBalancer STORAGE_HOSTS=" + storageHosts.size() + " nodes, SCHEDULING_ALGORITHM=" + scheduling + " (schedules which REQUEST to process next)");

        CopyOnWriteArrayList<String> healthyNodes = new CopyOnWriteArrayList<>(storageHosts);
        AtomicInteger nodeRoundRobin = new AtomicInteger(0); // which node gets the next chosen job

        // Job queue: scheduling algo picks WHICH job (request) to process next
        List<PendingJob> jobQueue = java.util.Collections.synchronizedList(new ArrayList<>());

        // Per-path locks for concurrency control (upload/download/delete of same file path).
        ConcurrentHashMap<String, ReentrantLock> pathLocks = new ConcurrentHashMap<>();

        // Global metrics for this load balancer instance.
        Metrics metrics = new Metrics(jobQueue);

        if (!storageHosts.isEmpty()) {
            Executors.newSingleThreadScheduledExecutor()
                .scheduleAtFixedRate(() -> {
                    List<String> ok = new ArrayList<>();
                    for (String base : storageHosts) {
                        if (checkHealth(base)) ok.add(base);
                    }
                    healthyNodes.clear();
                    healthyNodes.addAll(ok);
                }, 2, 5, java.util.concurrent.TimeUnit.SECONDS);
        }

        DbAclStore dbAcls = null;
        ChunkStore chunkStore = null;
        ChunkedService chunkedService = null;
        try {
            Class.forName("com.mysql.cj.jdbc.Driver");
            dbAcls = new DbAclStore();
            // Seed metrics from last saved snapshot (if any), so we don't always start from zero.
            try {
                String snapshot = dbAcls.getLastMetricsSnapshot();
                if (snapshot != null && !snapshot.isBlank()) {
                    System.out.println("Seeding metrics from last snapshot in logs table");
                    metrics.seedFromJson(snapshot);
                }
            } catch (Exception ignored) {
            }
            chunkStore = new ChunkStore();
            chunkedService = new ChunkedService(chunkStore);
            System.out.println("ACLs and chunk metadata will be stored in MySQL");
        } catch (Exception e) {
            System.out.println("MySQL not available: " + e.getMessage());
        }

        final ChunkedService cs = chunkedService;
        final List<PendingJob> jobQueueRef = jobQueue;
        final CopyOnWriteArrayList<String> healthyNodesRef = healthyNodes;
        final List<String> storageHostsRef = storageHosts;
        final AtomicInteger nodeRoundRobinRef = nodeRoundRobin;
        final String schedulingRef = scheduling;
        final ConcurrentHashMap<String, ReentrantLock> pathLocksRef = pathLocks;
        final Metrics metricsRef = metrics;
        final DbAclStore dbAclsRef = dbAcls;

        // Worker: picks next JOB by algorithm; for /files may do chunked upload/download else proxy to a NODE
        for (int w = 0; w < 4; w++) {
            final int workerIndex = w;
            Thread worker = new Thread(() -> runWorker(jobQueueRef, healthyNodesRef, storageHostsRef, nodeRoundRobinRef, schedulingRef, cs, pathLocksRef, metricsRef, dbAclsRef));
            worker.setDaemon(false);
            worker.setName("lb-worker-" + workerIndex);
            worker.start();
        }

        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
        server.createContext("/health", new HealthHandler(metrics));
        server.createContext("/metrics", new MetricsHandler(metrics, chunkStore, storageHosts, healthyNodes, dbAcls));
        server.createContext("/files/chunk-info", new ChunkInfoHandler(chunkStore));
        server.createContext("/files", new ProxyHandler("/files", jobQueue));
        server.createContext("/folders", new ProxyHandler("/folders", jobQueue));
        server.createContext("/acls", new AclHandler(dbAcls));
        server.createContext("/", new NotFoundHandler());
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();

        System.out.println("LoadBalancer  ss listening on :" + port);
    }

    /** Pick which job to process next: FCFS = oldest, SJN = smallest size, RR = first in queue. */
    private static PendingJob selectNextJob(List<PendingJob> queue, String algorithm) {
        if (queue.isEmpty()) return null;
        synchronized (queue) {
            if (queue.isEmpty()) return null;
            int idx = 0;
            if ("fcfs".equals(algorithm)) {
                long oldest = Long.MAX_VALUE;
                for (int i = 0; i < queue.size(); i++) {
                    long t = queue.get(i).arrivalTime;
                    if (t < oldest) { oldest = t; idx = i; }
                }
            } else if ("sjn".equals(algorithm)) {
                long smallest = Long.MAX_VALUE;
                for (int i = 0; i < queue.size(); i++) {
                    long s = queue.get(i).size;
                    if (s < smallest) { smallest = s; idx = i; }
                }
            }
            return queue.remove(idx);
        }
    }

    private static String getQueryParamFromRaw(String rawQuery, String name) {
        if (rawQuery == null || rawQuery.isBlank()) return null;
        for (String part : rawQuery.split("&")) {
            int eq = part.indexOf('=');
            if (eq >= 0 && part.substring(0, eq).trim().equals(name)) {
                return java.net.URLDecoder.decode(part.substring(eq + 1).trim(), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static boolean isWriteMethod(String method) {
        if (method == null) return false;
        String m = method.toUpperCase();
        return "POST".equals(m) || "PUT".equals(m) || "DELETE".equals(m);
    }

    private static String firstHeader(Map<String, List<String>> headers, String name) {
        if (headers == null || name == null) return null;
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) {
                if (e.getValue() != null && !e.getValue().isEmpty()) {
                    return e.getValue().get(0);
                }
            }
        }
        return null;
    }

    private static boolean isUserAllowed(DbAclStore dbAcls, String path, String user, boolean isWrite) {
        if (dbAcls == null || path == null || path.isBlank()) return true;
        try {
            java.util.List<DbAclStore.AclRow> rows = dbAcls.getAcls(path);
            if (rows == null || rows.isEmpty()) {
                // No ACLs defined: allow everyone.
                return true;
            }
            if (user == null || user.isBlank()) {
                // ACLs exist but no user identity: deny.
                return false;
            }
            for (DbAclStore.AclRow r : rows) {
                if (user.equals(r.username)) {
                    if (!isWrite && r.canRead) return true;
                    if (isWrite && r.canWrite) return true;
                }
            }
            return false;
        } catch (Exception e) {
            // On ACL lookup errors, fail open to avoid breaking the whole system.
            return true;
        }
    }

    private static void runWorker(List<PendingJob> jobQueue, CopyOnWriteArrayList<String> healthyNodes,
                                  List<String> storageHosts, AtomicInteger nodeRoundRobin, String scheduling,
                                  ChunkedService chunkedService,
                                  ConcurrentHashMap<String, ReentrantLock> pathLocks,
                                  Metrics metrics,
                                  DbAclStore dbAcls) {
        while (true) {
            PendingJob job = null;
            synchronized (jobQueue) {
                while (jobQueue.isEmpty()) {
                    try { jobQueue.wait(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                }
                job = selectNextJob(jobQueue, scheduling);
            }
            if (job == null) continue;
            long start = System.nanoTime();
            System.out.println("[LB] WORKER picked job: " + job.method + " " + job.pathPrefix + " path=" + getQueryParamFromRaw(job.rawQuery, "path"));

            List<String> nodes = new ArrayList<>(healthyNodes);
            if (nodes.isEmpty()) {
                System.out.println("[LB] FAIL: no healthy nodes");
                try { send(job.exchange, 503, "No healthy storage nodes"); } catch (IOException e) { e.printStackTrace(); }
                metrics.recordFailure();
                job.done.countDown();
                continue;
            }

            // Concurrency control: lock per path for upload/download/delete.
            String opPath = getQueryParamFromRaw(job.rawQuery, "path");
            ReentrantLock pathLock = null;
            // Only lock writes; GET directory listings should not block each other.
            if (opPath != null && !opPath.isBlank() && isWriteMethod(job.method)) {
                pathLock = pathLocks.computeIfAbsent(opPath, p -> new ReentrantLock());
                pathLock.lock();
                System.out.println("[LB] acquired pathLock for " + opPath);
            }

            try {
                // ACL enforcement based on X-User/X-Role headers for file/folder operations.
                if (("/files".equals(job.pathPrefix) || "/folders".equals(job.pathPrefix)) && dbAcls != null) {
                    String user = firstHeader(job.requestHeaders, "X-User");
                    String role = firstHeader(job.requestHeaders, "X-Role");
                    boolean isAdmin = role != null && role.equalsIgnoreCase("ADMIN");
                    String path = getQueryParamFromRaw(job.rawQuery, "path");
                    if (path != null && !path.isBlank() && !isAdmin) {
                        boolean isWrite = isWriteMethod(job.method);
                        if (!isUserAllowed(dbAcls, path, user, isWrite)) {
                            System.out.println("[LB] FAIL: ACL denied path=" + path + " user=" + user + " isWrite=" + isWrite);
                            try {
                                send(job.exchange, 403, "Forbidden by ACLs");
                            } catch (IOException e) {
                                e.printStackTrace();
                            }
                            metrics.recordFailure();
                            continue;
                        }
                    }
                }

                // Artificial delay simulation for a subset of WRITE operations only.
                // We deliberately skip GETs so that directory / tree listings remain responsive.
                if (("/files".equals(job.pathPrefix) || "/folders".equals(job.pathPrefix)) && isWriteMethod(job.method)) {
                    String pathForDelay = getQueryParamFromRaw(job.rawQuery, "path");
                    // 50% probability for write methods (create/upload/save/delete).
                    double p = java.util.concurrent.ThreadLocalRandom.current().nextDouble();
                    if (p < 0.5) {
                        long delayMs = 30_000L + java.util.concurrent.ThreadLocalRandom.current().nextLong(60_001L); // 30–90s
                        System.out.println("[LB] Artificial delay " + delayMs + "ms for " + job.method + " " + job.pathPrefix + " path=" + pathForDelay);
                        try {
                            Thread.sleep(delayMs);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }

                if ("/files".equals(job.pathPrefix) && chunkedService != null) {
                    String path = getQueryParamFromRaw(job.rawQuery, "path");
                    System.out.println("[LB] /files branch: method=" + job.method + " path=" + path);
                    if (("POST".equalsIgnoreCase(job.method) || "PUT".equalsIgnoreCase(job.method)) && job.body != null && job.body.length > 0 && path != null) {
                        chunkedService.saveChunked(path, job.body, nodes);
                        // Attribute this chunked write to the actual storage nodes used.
                        try {
                            ChunkStore csStore = chunkedService.getChunkStore();
                            if (csStore != null) {
                                java.util.List<ChunkStore.ChunkPlace> places = csStore.getChunkPlacements(path);
                                java.util.Set<String> touched = new java.util.HashSet<>();
                                for (ChunkStore.ChunkPlace p : places) touched.add(p.storageNode);
                                for (String nodeTouched : touched) {
                                    metrics.recordPerNodeOnly(nodeTouched);
                                }
                            }
                        } catch (Exception ignored) {
                        }
                        job.exchange.getResponseHeaders().set("Content-Type", "text/plain");
                        job.exchange.getResponseHeaders().set("X-Storage-Node", "chunked");
                        job.exchange.sendResponseHeaders(200, 2);
                        job.exchange.getResponseBody().write("OK".getBytes(StandardCharsets.UTF_8));
                        job.exchange.close();
                        metrics.recordSuccess("chunked");
                        continue;
                    }
                    if ("GET".equalsIgnoreCase(job.method) && path != null && chunkedService.getChunkStore().getChunkedMeta(path) != null) {
                        System.out.println("[LB] GET /files: path is CHUNKED file, loading chunks");
                        byte[] full = chunkedService.loadChunked(path, nodes);
                        if (full != null) {
                            // Attribute this chunked read to the actual storage nodes used.
                            try {
                                ChunkStore csStore = chunkedService.getChunkStore();
                                if (csStore != null) {
                                    java.util.List<ChunkStore.ChunkPlace> places = csStore.getChunkPlacements(path);
                                    java.util.Set<String> touched = new java.util.HashSet<>();
                                    for (ChunkStore.ChunkPlace p : places) touched.add(p.storageNode);
                                    for (String nodeTouched : touched) {
                                        metrics.recordPerNodeOnly(nodeTouched);
                                    }
                                }
                            } catch (Exception ignored) {
                            }
                            job.exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                            job.exchange.getResponseHeaders().set("X-Storage-Node", "chunked");
                            job.exchange.sendResponseHeaders(200, full.length);
                            job.exchange.getResponseBody().write(full);
                            job.exchange.close();
                            metrics.recordSuccess("chunked");
                            continue;
                        }
                    }
                    // Directory listing: query ALL healthy nodes in PARALLEL and merge (avoids client timeout)
                    if ("GET".equalsIgnoreCase(job.method) && path != null && chunkedService.getChunkStore().getChunkedMeta(path) == null) {
                        System.out.println("[LB] GET /files: directory LIST (merge from " + nodes.size() + " nodes) path=" + path);
                        ChunkStore chunkStore = chunkedService.getChunkStore();
                        Map<String, ListEntry> byName = new java.util.LinkedHashMap<>();
                        String firstNodeName = nodes.isEmpty() ? null : nodeNameFromBase(nodes.get(0));
                        try {
                            String targetPath = job.pathPrefix + (job.rawQuery != null && !job.rawQuery.isEmpty() ? "?" + job.rawQuery : "");
                            System.out.println("[LB] LIST targetPath=" + targetPath + " calling " + nodes.size() + " nodes in parallel");
                            List<Callable<NodeListResult>> callables = new ArrayList<>();
                            for (final String targetBase : nodes) {
                                callables.add(() -> fetchNodeList(targetBase, targetPath, path));
                            }
                            ExecutorService exec = Executors.newFixedThreadPool(Math.min(nodes.size() + 2, 8));
                            try {
                                long t0 = System.currentTimeMillis();
                                List<Future<NodeListResult>> futures = exec.invokeAll(callables, 25, TimeUnit.SECONDS);
                                System.out.println("[LB] LIST invokeAll returned in " + (System.currentTimeMillis() - t0) + " ms, futures=" + futures.size());
                                int merged = 0;
                                for (int fi = 0; fi < futures.size(); fi++) {
                                    Future<NodeListResult> f = futures.get(fi);
                                    try {
                                        NodeListResult r = f.get(5, TimeUnit.SECONDS);
                                        int entriesSize = (r == null || r.entries == null) ? 0 : r.entries.size();
                                        String firstName = (r != null && r.entries != null && !r.entries.isEmpty()) ? r.entries.get(0).name : "n/a";
                                        System.out.println("[LB] LIST future[" + fi + "] node=" + (r != null ? r.nodeName : "null") + " entries=" + entriesSize + " firstName=" + firstName);
                                        if (r != null && r.entries != null) {
                                            for (ListEntry e : r.entries) {
                                                if (e.name == null || e.name.isBlank() || ".chunks".equals(e.name)) continue;
                                                if (byName.putIfAbsent(e.name, e) == null) merged++;
                                            }
                                        }
                                    } catch (Exception e) {
                                        System.out.println("[LB] LIST future[" + fi + "] get() exception: " + e.getClass().getSimpleName() + " " + e.getMessage());
                                    }
                                }
                                System.out.println("[LB] LIST merged " + merged + " entries from nodes, byName.size=" + byName.size());
                            } finally {
                                exec.shutdown();
                                try { exec.awaitTermination(5, TimeUnit.SECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                            }
                            for (ChunkStore.ChunkedDirEntry ce : chunkStore.getDirectChildChunkedPaths(path)) {
                                String name = ce.path.substring(ce.path.lastIndexOf('/') + 1);
                                if (name == null || name.isBlank()) continue;
                                if (!byName.containsKey(name))
                                    byName.put(name, new ListEntry(name, "file", ce.totalSize, ce.modified));
                            }
                            List<ListEntry> entries = new ArrayList<>(byName.values());
                            System.out.println("[LB] LIST sending 200 with " + entries.size() + " entries");
                            String mergedJson = buildDirListJson(entries);
                            byte[] mergedBytes = mergedJson.getBytes(StandardCharsets.UTF_8);
                            job.exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                            job.exchange.getResponseHeaders().set("X-Storage-Node", firstNodeName != null ? firstNodeName + " (merged)" : "merged");
                            job.exchange.sendResponseHeaders(200, mergedBytes.length);
                            job.exchange.getResponseBody().write(mergedBytes);
                            job.exchange.close();
                            System.out.println("[LB] LIST response sent OK, " + mergedBytes.length + " bytes");
                            metrics.recordSuccess(firstNodeName != null ? firstNodeName : "merged", System.nanoTime() - start, job.size);
                            continue;
                        } catch (Exception ex) {
                            System.out.println("[LB] LIST FAIL exception: " + ex.getClass().getSimpleName() + " " + ex.getMessage());
                            ex.printStackTrace();
                            try { send(job.exchange, 502, "Directory list merge failed: " + ex.getMessage()); } catch (IOException ioe) { ioe.printStackTrace(); }
                            metrics.recordFailure();
                            continue;
                        }
                    }
                    if ("DELETE".equalsIgnoreCase(job.method) && path != null && chunkedService.getChunkStore().getChunkedMeta(path) != null) {
                        chunkedService.deleteChunked(path);
                        job.exchange.getResponseHeaders().set("X-Storage-Node", "chunked");
                        send(job.exchange, 200, "OK");
                        metrics.recordSuccess("chunked");
                        continue;
                    }
                }

                // Special handling: DELETE /folders must work across ALL storage nodes.
                if ("/folders".equals(job.pathPrefix) && "DELETE".equalsIgnoreCase(job.method)) {
                    String path = getQueryParamFromRaw(job.rawQuery, "path");
                    String targetPath = job.pathPrefix + (job.rawQuery != null && !job.rawQuery.isEmpty() ? "?" + job.rawQuery : "");
                    System.out.println("[LB] FOLDERS DELETE path=" + path + " on " + nodes.size() + " nodes, targetPath=" + targetPath);
                    int success = 0;
                    int lastCode = 404;
                    String lastBody = "Not Found";
                    for (String targetBase : nodes) {
                        String nodeName = nodeNameFromBase(targetBase);
                        try {
                            URL url = new URL(targetBase + targetPath);
                            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                            conn.setRequestMethod("DELETE");
                            conn.setConnectTimeout(8000);
                            conn.setReadTimeout(30000);
                            conn.setRequestProperty("Host", URI.create(targetBase).getHost());
                            int code = conn.getResponseCode();
                            byte[] bodyBytes;
                            if (code >= 200 && code < 300) {
                                InputStream in = conn.getInputStream();
                                bodyBytes = in != null ? in.readAllBytes() : new byte[0];
                            } else {
                                InputStream err = conn.getErrorStream();
                                bodyBytes = err != null ? err.readAllBytes() : new byte[0];
                            }
                            conn.disconnect();
                            String bodyStr = new String(bodyBytes, StandardCharsets.UTF_8);
                            System.out.println("[LB] FOLDERS DELETE node=" + nodeName + " code=" + code + " body=" + bodyStr);
                            lastCode = code;
                            lastBody = bodyStr;
                            if (code >= 200 && code < 300) {
                                success++;
                            }
                        } catch (Exception ex) {
                            System.out.println("[LB] FOLDERS DELETE node=" + nodeName + " failed: " + ex.getMessage());
                        }
                    }
                    if (success > 0) {
                        send(job.exchange, 200, "OK");
                    } else {
                        // If all nodes said 404 (or failed), propagate the last status.
                        send(job.exchange, lastCode, lastBody != null ? lastBody : "Not Found");
                    }
                    metrics.recordSuccess("folders-delete", System.nanoTime() - start, job.size);
                    continue;
                }

                System.out.println("[LB] proxying to single node: " + job.method + " " + job.pathPrefix);
                int nodeIdx = Math.abs(nodeRoundRobin.incrementAndGet() % nodes.size());
                String targetBase = nodes.get(nodeIdx);
                String nodeName = nodeNameFromBase(targetBase);
                proxyJob(job, targetBase, nodeName);
                metrics.recordSuccess(nodeName, System.nanoTime() - start, job.size);
            } catch (Exception e) {
                System.out.println("[LB] worker exception: " + e.getClass().getSimpleName() + " " + e.getMessage());
                e.printStackTrace();
                try { send(job.exchange, 502, "Bad gateway: " + e.getMessage()); } catch (IOException ioe) { ioe.printStackTrace(); }
                metrics.recordFailure();
            } finally {
                // Always signal completion and release locks, even when we "continue" above.
                try {
                    job.done.countDown();
                } catch (Exception ignored) {}
                if (pathLock != null) {
                    try { pathLock.unlock(); } catch (Exception ignored) {}
                }
            }
        }
    }

    private static void proxyJob(PendingJob job, String targetBase, String nodeName) throws IOException {
        String targetPath = job.pathPrefix + (job.rawQuery != null && !job.rawQuery.isEmpty() ? "?" + job.rawQuery : "");
        URL url = new URL(targetBase + targetPath);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        try {
            conn.setRequestMethod(job.method);
            conn.setDoOutput("POST".equalsIgnoreCase(job.method) || "PUT".equalsIgnoreCase(job.method));
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(60000);
            for (Map.Entry<String, List<String>> e : job.requestHeaders.entrySet()) {
                if (!"Host".equalsIgnoreCase(e.getKey()) && !"Connection".equalsIgnoreCase(e.getKey()))
                    for (String v : e.getValue()) conn.addRequestProperty(e.getKey(), v);
            }
            conn.setRequestProperty("Host", URI.create(targetBase).getHost());
            if (job.body != null && job.body.length > 0) {
                conn.setFixedLengthStreamingMode(job.body.length);
                try (OutputStream out = conn.getOutputStream()) { out.write(job.body); }
            }
            int code = conn.getResponseCode();
            Headers respHeaders = job.exchange.getResponseHeaders();
            conn.getHeaderFields().forEach((k, v) -> {
                if (k != null && v != null && !"Transfer-Encoding".equalsIgnoreCase(k))
                    v.forEach(vv -> respHeaders.add(k, vv));
            });
            respHeaders.set("X-Storage-Node", nodeName);
            byte[] body;
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            body = in != null ? in.readAllBytes() : new byte[0];
            job.exchange.sendResponseHeaders(code, body.length);
            try (OutputStream os = job.exchange.getResponseBody()) { os.write(body); }
        } finally {
            conn.disconnect();
            job.exchange.close();
        }
    }

    /** Result of fetching directory list from one node (for parallel merge). */
    private static final class NodeListResult {
        final String nodeName;
        final List<ListEntry> entries;
        NodeListResult(String nodeName, List<ListEntry> entries) {
            this.nodeName = nodeName;
            this.entries = entries != null ? entries : Collections.emptyList();
        }
    }

    private static NodeListResult fetchNodeList(String targetBase, String targetPath, String pathForLog) {
        String nodeName = nodeNameFromBase(targetBase);
        System.out.println("[LB] fetchNodeList START " + nodeName + " path=" + pathForLog);
        try {
            URL listUrl = new URL(targetBase + targetPath);
            HttpURLConnection listConn = (HttpURLConnection) listUrl.openConnection();
            listConn.setRequestMethod("GET");
            listConn.setConnectTimeout(5000);
            listConn.setReadTimeout(12000);
            listConn.setRequestProperty("Host", URI.create(targetBase).getHost());
            int listCode = listConn.getResponseCode();
            System.out.println("[LB] fetchNodeList " + nodeName + " responseCode=" + listCode);
            byte[] listBody;
            if (listCode >= 200 && listCode < 300) {
                InputStream in = listConn.getInputStream();
                listBody = in != null ? in.readAllBytes() : new byte[0];
            } else {
                InputStream err = listConn.getErrorStream();
                listBody = err != null ? err.readAllBytes() : new byte[0];
            }
            listConn.disconnect();
            if (listCode != 200) {
                System.err.println("List " + pathForLog + " from " + nodeName + " returned " + listCode);
                return new NodeListResult(nodeName, Collections.emptyList());
            }
            String listJson = new String(listBody, StandardCharsets.UTF_8);
            List<ListEntry> entries = parseDirListJson(listJson);
            System.out.println("[LB] fetchNodeList " + nodeName + " parsed " + entries.size() + " entries, bodyLen=" + listBody.length + " RETURNING");
            NodeListResult result = new NodeListResult(nodeName, entries);
            System.out.println("[LB] fetchNodeList " + nodeName + " result.entries.size=" + result.entries.size());
            return result;
        } catch (Exception e) {
            System.err.println("List from " + nodeName + " failed: " + e.getMessage());
            return new NodeListResult(nodeName, Collections.emptyList());
        }
    }

    /** One entry in a directory listing (name, type, size, modified). */
    private static final class ListEntry {
        final String name;
        final String type;
        final long size;
        final long modified;

        ListEntry(String name, String type, long size, long modified) {
            this.name = name;
            this.type = type;
            this.size = size;
            this.modified = modified;
        }
    }

    private static List<ListEntry> parseDirListJson(String json) {
        List<ListEntry> list = new ArrayList<>();
        if (json == null || !json.trim().startsWith("[")) return list;
        int i = 0;
        while (i < json.length()) {
            int nameKey = json.indexOf("\"name\":\"", i);
            if (nameKey < 0) break;
            int valueStart = nameKey + 8;  // skip "\"name\":\"" (opening quote of value is at +7, value starts at +8)
            int nameEnd = json.indexOf("\"", valueStart);
            if (nameEnd < 0) break;
            String name = json.substring(valueStart, nameEnd).replace("\\\"", "\"").replace("\\\\", "\\");
            int typeStart = json.indexOf("\"type\":\"", nameEnd);
            if (typeStart < 0) break;
            int typeValueStart = typeStart + 8;  // skip "\"type\":\""
            int typeEnd = json.indexOf("\"", typeValueStart);
            if (typeEnd < 0) break;
            String type = json.substring(typeValueStart, typeEnd);
            long size = 0;
            int sizeStart = json.indexOf("\"size\":", typeEnd);
            if (sizeStart >= 0) {
                sizeStart += 7;
                int sizeEnd = sizeStart;
                while (sizeEnd < json.length() && (Character.isDigit(json.charAt(sizeEnd)) || json.charAt(sizeEnd) == '-')) sizeEnd++;
                try { size = Long.parseLong(json.substring(sizeStart, sizeEnd)); } catch (NumberFormatException ignored) {}
            }
            long modified = 0;
            int modStart = json.indexOf("\"modified\":", typeEnd);
            if (modStart >= 0) {
                modStart += 11;
                int modEnd = modStart;
                while (modEnd < json.length() && (Character.isDigit(json.charAt(modEnd)) || json.charAt(modEnd) == '-')) modEnd++;
                try { modified = Long.parseLong(json.substring(modStart, modEnd)); } catch (NumberFormatException ignored) {}
            }
            list.add(new ListEntry(name, type, size, modified));
            i = json.indexOf("}", i) + 1;
            if (i <= 0) break;
        }
        return list;
    }

    private static String buildDirListJson(List<ListEntry> entries) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < entries.size(); i++) {
            if (i > 0) sb.append(",");
            ListEntry e = entries.get(i);
            String name = (e.name == null ? "" : e.name).replace("\\", "\\\\").replace("\"", "\\\"");
            sb.append("{\"name\":\"").append(name).append("\",\"type\":\"").append(e.type == null ? "file" : e.type)
                .append("\",\"size\":").append(e.size).append(",\"modified\":").append(e.modified).append("}");
        }
        sb.append("]");
        return sb.toString();
    }

    /** One pending file operation (request) – scheduling picks which of these to process next. */
    private static final class PendingJob {
        final HttpExchange exchange;
        final String pathPrefix;
        final String rawQuery;
        final String method;
        final byte[] body;
        final long arrivalTime;
        final long size; // Content-Length, for SJN
        final Map<String, List<String>> requestHeaders;
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        PendingJob(HttpExchange ex, String pathPrefix, String rawQuery, String method, byte[] body, long arrivalTime, long size, Map<String, List<String>> headers) {
            this.exchange = ex;
            this.pathPrefix = pathPrefix;
            this.rawQuery = rawQuery;
            this.method = method;
            this.body = body;
            this.arrivalTime = arrivalTime;
            this.size = size >= 0 ? size : 0;
            this.requestHeaders = headers != null ? new java.util.HashMap<>(headers) : new java.util.HashMap<>();
        }
    }

    private static boolean checkHealth(String baseUrl) {
        try {
            URL url = new URL(baseUrl + "/health");
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(2000);
            int code = conn.getResponseCode();
            conn.disconnect();
            return code == 200;
        } catch (Exception e) {
            return false;
        }
    }

    private static String nodeNameFromBase(String baseUrl) {
        try {
            String host = URI.create(baseUrl).getHost();
            return host != null ? host : baseUrl;
        } catch (Exception e) {
            return baseUrl;
        }
    }

    private static final class HealthHandler implements HttpHandler {
        private final Metrics metrics;

        HealthHandler(Metrics metrics) {
            this.metrics = metrics;
        }
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "Method Not Allowed");
                return;
            }
            String json = "{\"status\":\"ok\",\"service\":\"loadbalancer\",\"time\":\"" + Instant.now() + "\"";
            if (metrics != null) {
                String metricsJson = metrics.toJson().trim();
                // Embed a minimal summary (not full metrics object) to keep /health small.
                json += ",\"metricsSummary\":" + metricsJson;
            }
            json += "}\n";
            Headers headers = exchange.getResponseHeaders();
            headers.set("Content-Type", "application/json; charset=utf-8");
            send(exchange, 200, json);
        }
    }

    /** Enqueues the request as a job; worker picks WHICH job to process next (FCFS/SJN/RR), then assigns to a node (round-robin). */
    private static final class ProxyHandler implements HttpHandler {
        private final String pathPrefix;
        private final List<PendingJob> jobQueue;

        ProxyHandler(String pathPrefix, List<PendingJob> jobQueue) {
            this.pathPrefix = pathPrefix;
            this.jobQueue = jobQueue;
        }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            long contentLength = -1;
            for (String v : exchange.getRequestHeaders().getOrDefault("Content-Length", List.of())) {
                try { contentLength = Long.parseLong(v.trim()); break; } catch (NumberFormatException ignored) {}
            }
            byte[] body = new byte[0];
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod()) || "PUT".equalsIgnoreCase(exchange.getRequestMethod())) {
                body = exchange.getRequestBody().readAllBytes();
                if (contentLength < 0) contentLength = body.length;
            }
            String rawQuery = exchange.getRequestURI().getRawQuery();
            Map<String, List<String>> headers = new java.util.HashMap<>(exchange.getRequestHeaders());
            PendingJob job = new PendingJob(exchange, pathPrefix, rawQuery,
                exchange.getRequestMethod(), body, System.nanoTime(), contentLength >= 0 ? contentLength : 0, headers);
            System.out.println("[LB] ENQUEUE " + exchange.getRequestMethod() + " " + pathPrefix + (rawQuery != null ? "?" + rawQuery : ""));
            synchronized (jobQueue) {
                jobQueue.add(job);
                jobQueue.notifyAll();
            }
            try {
                job.done.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                send(exchange, 503, "Interrupted");
            }
        }
    }

    /** ACL store: MySQL (path_acls) when DB available, else in-memory. GET /acls?path= ; POST /acls with path, user, read, write. */
    private static final class AclHandler implements HttpHandler {
        private static final Map<String, List<AclEntry>> MEMORY_ACLS = new ConcurrentHashMap<>();
        private final DbAclStore dbAcls;

        AclHandler(DbAclStore dbAcls) {
            this.dbAcls = dbAcls;
        }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String path = getQueryParam(exchange.getRequestURI(), "path");
                if (path == null || path.isBlank()) {
                    send(exchange, 400, "path required");
                    return;
                }
                List<AclEntry> list;
                if (dbAcls != null) {
                    list = dbAcls.getAcls(path).stream()
                        .map(r -> new AclEntry(r.username, r.canRead, r.canWrite))
                        .collect(Collectors.toList());
                } else {
                    list = MEMORY_ACLS.getOrDefault(path, List.of());
                }
                String json = list.stream()
                    .map(e -> "{\"user\":\"" + escape(e.user) + "\",\"read\":" + e.read + ",\"write\":" + e.write + "}")
                    .collect(Collectors.joining(",", "[", "]"));
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                send(exchange, 200, json);
                return;
            }
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String path = getQueryParam(exchange.getRequestURI(), "path");
                String user = getQueryParam(exchange.getRequestURI(), "user");
                String read = getQueryParam(exchange.getRequestURI(), "read");
                String write = getQueryParam(exchange.getRequestURI(), "write");
                if (path == null || path.isBlank() || user == null || user.isBlank()) {
                    send(exchange, 400, "path and user required");
                    return;
                }
                boolean r = "true".equalsIgnoreCase(read) || "1".equals(read);
                boolean w = "true".equalsIgnoreCase(write) || "1".equals(write);
                if (dbAcls != null) {
                    dbAcls.setAcl(path, user, r, w);
                } else {
                    MEMORY_ACLS.compute(path, (k, list) -> {
                        List<AclEntry> l = list != null ? new ArrayList<>(list) : new ArrayList<>();
                        l.removeIf(e -> e.user.equals(user));
                        l.add(new AclEntry(user, r, w));
                        return l;
                    });
                }
                send(exchange, 200, "OK");
                return;
            }
            send(exchange, 405, "Method Not Allowed");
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

        private static String escape(String s) {
            if (s == null) return "";
            return s.replace("\\", "\\\\").replace("\"", "\\\"");
        }
    }

    /** Simple in-memory metrics for load balancer performance. */
    private static final class Metrics {
        private final AtomicLong totalRequests = new AtomicLong();
        private final AtomicLong totalFailures = new AtomicLong();
        private final AtomicLong totalBytes = new AtomicLong();
        private final AtomicLong totalLatencyNanos = new AtomicLong();
        private final ConcurrentHashMap<String, AtomicLong> perNodeRequests = new ConcurrentHashMap<>();
        private final List<PendingJob> jobQueue;

        Metrics(List<PendingJob> jobQueue) {
            this.jobQueue = jobQueue;
        }

        /**
         * Seed metrics from a previously saved JSON snapshot (from /metrics).
         * This lets the load balancer continue counting from where the last
         * instance left off, instead of starting from zero.
         */
        void seedFromJson(String json) {
            if (json == null || json.isBlank()) return;
            try {
                long req = extractLong(json, "\"totalRequests\":");
                long fail = extractLong(json, "\"failures\":");
                long bytes = extractLong(json, "\"bytes\":");
                long avgMillis = extractLong(json, "\"avgLatencyMillis\":");
                totalRequests.set(req);
                totalFailures.set(fail);
                totalBytes.set(bytes);
                if (req > 0 && avgMillis > 0) {
                    long nanosPerReq = avgMillis * 1_000_000L;
                    totalLatencyNanos.set(nanosPerReq * req);
                }
                // Seed per-node request counts
                java.util.Map<String, Long> perNodeSeed = extractLongMap(json, "\"perNodeRequests\":{");
                for (java.util.Map.Entry<String, Long> e : perNodeSeed.entrySet()) {
                    perNodeRequests.computeIfAbsent(e.getKey(), n -> new AtomicLong()).set(e.getValue());
                }
            } catch (Exception ignored) {
            }
        }

        void recordSuccess(String nodeName, long latencyNanos, long bytes) {
            totalRequests.incrementAndGet();
            if (bytes > 0) totalBytes.addAndGet(bytes);
            if (latencyNanos > 0) totalLatencyNanos.addAndGet(latencyNanos);
            if (nodeName != null) {
                perNodeRequests.computeIfAbsent(nodeName, n -> new AtomicLong()).incrementAndGet();
            }
        }

        void recordSuccess(String nodeName) {
            recordSuccess(nodeName, 0L, 0L);
        }

        // Used for chunked operations to attribute requests to actual storage nodes
        // without incrementing the global totalRequests counter again.
        void recordPerNodeOnly(String nodeName) {
            if (nodeName != null) {
                perNodeRequests.computeIfAbsent(nodeName, n -> new AtomicLong()).incrementAndGet();
            }
        }

        // Helpers used for seeding from JSON (minimal parser, no dependency).
        private long extractLong(String json, String key) {
            int idx = json.indexOf(key);
            if (idx < 0) return 0L;
            idx += key.length();
            int end = idx;
            while (end < json.length() && (Character.isDigit(json.charAt(end)) || json.charAt(end) == '-')) end++;
            try {
                return Long.parseLong(json.substring(idx, end));
            } catch (NumberFormatException e) {
                return 0L;
            }
        }

        private java.util.Map<String, Long> extractLongMap(String json, String keyPrefix) {
            java.util.Map<String, Long> map = new java.util.HashMap<>();
            int start = json.indexOf(keyPrefix);
            if (start < 0) return map;
            start += keyPrefix.length();
            int end = json.indexOf("}", start);
            if (end < 0) return map;
            String body = json.substring(start, end);
            String[] parts = body.split(",");
            for (String part : parts) {
                part = part.trim();
                if (part.isEmpty()) continue;
                int colon = part.indexOf(":");
                if (colon < 0) continue;
                String key = part.substring(0, colon).trim();
                if (key.startsWith("\"") && key.endsWith("\"")) {
                    key = key.substring(1, key.length() - 1);
                }
                String valStr = part.substring(colon + 1).trim();
                try {
                    long v = Long.parseLong(valStr);
                    map.put(key, v);
                } catch (NumberFormatException ignored) {
                }
            }
            return map;
        }

        void recordFailure() {
            totalRequests.incrementAndGet();
            totalFailures.incrementAndGet();
        }

        String toJson() {
            long req = totalRequests.get();
            long fail = totalFailures.get();
            long bytes = totalBytes.get();
            long nanos = totalLatencyNanos.get();
            long avgMillis = req > 0 && nanos > 0 ? nanos / 1_000_000L / req : 0L;
            int queueSize = jobQueue.size();

            StringBuilder perNode = new StringBuilder();
            for (Map.Entry<String, AtomicLong> e : perNodeRequests.entrySet()) {
                if (perNode.length() > 0) perNode.append(",");
                // Node names are simple hostnames like "storage1", so no special escaping needed here.
                perNode.append("\"").append(e.getKey()).append("\":").append(e.getValue().get());
            }

            return "{"
                + "\"totalRequests\":" + req
                + ",\"failures\":" + fail
                + ",\"bytes\":" + bytes
                + ",\"avgLatencyMillis\":" + avgMillis
                + ",\"queueSize\":" + queueSize
                + ",\"perNodeRequests\":{" + perNode + "}"
                + "}\n";
        }
    }

    /** GET /metrics: JSON summary of load balancer + chunk/storage state. */
    private static final class MetricsHandler implements HttpHandler {
        private final Metrics metrics;
        private final ChunkStore chunkStore;
        private final List<String> storageHosts;
        private final CopyOnWriteArrayList<String> healthyNodes;
        private final DbAclStore dbAcls;

        MetricsHandler(Metrics metrics, ChunkStore chunkStore, List<String> storageHosts, CopyOnWriteArrayList<String> healthyNodes, DbAclStore dbAcls) {
            this.metrics = metrics;
            this.chunkStore = chunkStore;
            this.storageHosts = storageHosts;
            this.healthyNodes = healthyNodes;
            this.dbAcls = dbAcls;
        }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "Method Not Allowed");
                return;
            }
            String lbJson = metrics.toJson().trim();
            if (lbJson.endsWith("\n")) lbJson = lbJson.substring(0, lbJson.length() - 1);

            StringBuilder sb = new StringBuilder();
            sb.append("{\"lb\":").append(lbJson);

            // Chunk / placement stats from MySQL
            if (chunkStore != null) {
                ChunkStore.ChunkStats stats = chunkStore.getStats();
                sb.append(",\"chunkSummary\":{")
                  .append("\"totalChunkedFiles\":").append(stats.totalChunkedFiles)
                  .append(",\"totalChunks\":").append(stats.totalChunks)
                  .append(",\"chunksPerNode\":{");
                boolean first = true;
                for (Map.Entry<String, Long> e : stats.chunksPerNode.entrySet()) {
                    if (!first) sb.append(",");
                    first = false;
                    sb.append("\"").append(e.getKey()).append("\":").append(e.getValue());
                }
                sb.append("}}");
            }

            // Storage node health information
            if (storageHosts != null && !storageHosts.isEmpty()) {
                sb.append(",\"storageNodes\":[");
                for (int i = 0; i < storageHosts.size(); i++) {
                    String base = storageHosts.get(i);
                    String name = nodeNameFromBase(base);
                    boolean healthy = healthyNodes != null && healthyNodes.contains(base);
                    if (i > 0) sb.append(",");
                    sb.append("{\"name\":\"").append(name).append("\",\"healthy\":").append(healthy).append("}");
                }
                sb.append("]");
            }

            sb.append("}\n");
            String json = sb.toString();
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            send(exchange, 200, json);
            // Persist snapshot to MySQL logs for offline analysis.
            if (dbAcls != null) {
                dbAcls.appendMetricsLog(json);
            }
        }
    }

    private static final class AclEntry {
        final String user;
        final boolean read;
        final boolean write;
        AclEntry(String user, boolean read, boolean write) {
            this.user = user;
            this.read = read;
            this.write = write;
        }
    }

    /** GET /files/chunk-info?path= returns JSON: path, numChunks, totalSize, chunkSize, placements[], chunksByNode { nodeName: count }. */
    private static final class ChunkInfoHandler implements HttpHandler {
        private final ChunkStore chunkStore;

        ChunkInfoHandler(ChunkStore chunkStore) {
            this.chunkStore = chunkStore;
        }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, "Method Not Allowed");
                return;
            }
            String path = getQueryParamFromRaw(exchange.getRequestURI().getRawQuery(), "path");
            if (path == null || path.isBlank()) {
                send(exchange, 400, "path required");
                return;
            }
            ChunkStore.ChunkMeta meta = chunkStore != null ? chunkStore.getChunkedMeta(path) : null;
            if (meta == null) {
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                send(exchange, 200, "{\"path\":\"" + escape(path) + "\",\"chunked\":false}\n");
                return;
            }
            List<ChunkStore.ChunkPlace> places = chunkStore.getChunkPlacements(path);
            Map<String, Integer> byNode = new java.util.HashMap<>();
            StringBuilder placements = new StringBuilder();
            for (int i = 0; i < places.size(); i++) {
                ChunkStore.ChunkPlace p = places.get(i);
                if (placements.length() > 0) placements.append(",");
                placements.append("{\"chunkIndex\":").append(p.chunkIndex).append(",\"storageNode\":\"").append(escape(p.storageNode)).append("\"}");
                byNode.merge(p.storageNode, 1, Integer::sum);
            }
            StringBuilder chunksByNode = new StringBuilder();
            for (Map.Entry<String, Integer> e : byNode.entrySet()) {
                if (chunksByNode.length() > 0) chunksByNode.append(",");
                chunksByNode.append("\"").append(escape(e.getKey())).append("\":").append(e.getValue());
            }
            String json = "{\"path\":\"" + escape(path) + "\",\"chunked\":true,\"numChunks\":" + meta.numChunks
                + ",\"chunkSize\":" + meta.chunkSize + ",\"totalSize\":" + meta.totalSize
                + ",\"placements\":[" + placements + "]"
                + ",\"chunksByNode\":{" + chunksByNode + "}}\n";
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            send(exchange, 200, json);
        }

        private static String escape(String s) {
            if (s == null) return "";
            return s.replace("\\", "\\\\").replace("\"", "\\\"");
        }
    }

    private static final class NotFoundHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            send(exchange, 404, "Not Found\n");
        }
    }

    private static void send(HttpExchange exchange, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
        exchange.close();
    }
}
