package com.mycompany.javafxapplication1;

import javafx.application.Platform;
import javafx.concurrent.Task;
import javafx.fxml.FXML;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;

/**
 * Metrics tab: shows JSON metrics from the load balancer (/metrics endpoint).
 * Visible to all users; read-only.
 */
public class MetricsTabController {

    @FXML
    private Label summaryLabel;
    @FXML
    private TextArea metricsArea;

    private final BackendClient backend = new BackendClient(
        System.getenv("BACKEND_BASE_URL") != null && !System.getenv("BACKEND_BASE_URL").isBlank()
            ? System.getenv("BACKEND_BASE_URL")
            : "http://loadbalancer:8080"
    );

    @FXML
    public void initialize() {
        refreshMetrics();
    }

    @FXML
    public void refreshMetrics() {
        if (metricsArea != null) {
            metricsArea.setText("Loading metrics…");
        }
        Task<String> task = new Task<String>() {
            @Override
            protected String call() throws Exception {
                return backend.getMetrics();
            }
        };
        task.setOnSucceeded(e -> {
            String json = task.getValue();
            if (metricsArea != null) {
                metricsArea.setText(formatMetrics(json));
            }
            if (summaryLabel != null) {
                summaryLabel.setText(buildSummary(json));
            }
        });
        task.setOnFailed(e -> {
            Throwable ex = task.getException();
            String msg = ex != null ? ex.getMessage() : "unknown error";
            if (metricsArea != null) {
                metricsArea.setText("Failed to load metrics: " + msg);
            }
            if (summaryLabel != null) {
                summaryLabel.setText("Summary: failed to load metrics");
            }
        });
        new Thread(task).start();
    }

    // Render metrics JSON as a human-friendly text report (not raw JSON).
    private String formatMetrics(String json) {
        if (json == null || json.isBlank()) return "No metrics available.";
        StringBuilder sb = new StringBuilder();
        long totalReq = extractLong(json, "\"totalRequests\":");
        long failures = extractLong(json, "\"failures\":");
        long bytes = extractLong(json, "\"bytes\":");
        long avgLat = extractLong(json, "\"avgLatencyMillis\":");
        long queue = extractLong(json, "\"queueSize\":");
        long totalChunks = extractLong(json, "\"totalChunks\":");
        long totalFiles = extractLong(json, "\"totalChunkedFiles\":");

        sb.append("Load balancer metrics\n");
        sb.append("  Total requests : ").append(totalReq).append("\n");
        sb.append("  Failures       : ").append(failures).append("\n");
        sb.append("  Bytes handled  : ").append(bytes).append("\n");
        sb.append("  Avg latency    : ").append(avgLat).append(" ms\n");
        sb.append("  Queue size     : ").append(queue).append("\n\n");

        sb.append("Per-node request counts\n");
        java.util.Map<String, Long> perNode = extractLongMap(json, "\"perNodeRequests\":{");
        if (perNode.isEmpty()) {
            sb.append("  (no per-node data yet)\n\n");
        } else {
            for (java.util.Map.Entry<String, Long> e : perNode.entrySet()) {
                sb.append("  ").append(e.getKey()).append(" : ").append(e.getValue()).append("\n");
            }
            sb.append("\n");
        }

        sb.append("Chunked storage summary\n");
        sb.append("  Chunked files  : ").append(totalFiles).append("\n");
        sb.append("  Total chunks   : ").append(totalChunks).append("\n");
        java.util.Map<String, Long> perNodeChunks = extractLongMap(json, "\"chunksPerNode\":{");
        if (!perNodeChunks.isEmpty()) {
            sb.append("  Chunks per node:\n");
            for (java.util.Map.Entry<String, Long> e : perNodeChunks.entrySet()) {
                sb.append("    ").append(e.getKey()).append(" : ").append(e.getValue()).append("\n");
            }
        }
        sb.append("\n");

        sb.append("Storage node health\n");
        java.util.List<String> nodes = extractStorageNodes(json);
        if (nodes.isEmpty()) {
            sb.append("  (no storage nodes listed)\n");
        } else {
            for (String line : nodes) {
                sb.append("  ").append(line).append("\n");
            }
        }
        return sb.toString();
    }

    // Extract a short summary line from the JSON (totalRequests, failures, avgLatencyMillis).
    private String buildSummary(String json) {
        if (json == null) return "Summary: (no data)";
        long totalReq = extractLong(json, "\"totalRequests\":");
        long failures = extractLong(json, "\"failures\":");
        long avgLat = extractLong(json, "\"avgLatencyMillis\":");
        long totalChunks = extractLong(json, "\"totalChunks\":");
        long totalFiles = extractLong(json, "\"totalChunkedFiles\":");
        return String.format(
            "Summary: requests=%d, failures=%d, avgLatency=%d ms, chunkedFiles=%d, chunks=%d",
            totalReq, failures, avgLat, totalFiles, totalChunks
        );
    }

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

    private java.util.List<String> extractStorageNodes(String json) {
        java.util.List<String> list = new java.util.ArrayList<>();
        String key = "\"storageNodes\":[";
        int start = json.indexOf(key);
        if (start < 0) return list;
        start += key.length();
        int end = json.indexOf("]", start);
        if (end < 0) return list;
        String body = json.substring(start, end);
        String[] items = body.split("\\{");
        for (String it : items) {
            it = it.trim();
            if (it.isEmpty() || it.equals(",")) continue;
            int nameIdx = it.indexOf("\"name\":\"");
            int healthyIdx = it.indexOf("\"healthy\":");
            if (nameIdx < 0 || healthyIdx < 0) continue;
            int nameStart = nameIdx + 8;
            int nameEnd = it.indexOf("\"", nameStart);
            if (nameEnd < 0) continue;
            String name = it.substring(nameStart, nameEnd);
            // Parse boolean after `"healthy":` — do not substring up to "," only:
            // fragments often look like `"healthy":true}` so naive parsing yields "true}".
            String afterHealth = it.substring(healthyIdx + 10).trim();
            boolean healthy = parseJsonBooleanLiteral(afterHealth);
            list.add(name + " : " + (healthy ? "healthy" : "unhealthy"));
        }
        return list;
    }

    /** True/false JSON literal at start of s (possibly followed by , } or whitespace). */
    private static boolean parseJsonBooleanLiteral(String s) {
        if (s == null) return false;
        if (s.regionMatches(true, 0, "true", 0, 4) && !isAsciiLetterOrDigit(s, 4)) {
            return true;
        }
        if (s.regionMatches(true, 0, "false", 0, 5) && !isAsciiLetterOrDigit(s, 5)) {
            return false;
        }
        return false;
    }

    private static boolean isAsciiLetterOrDigit(String s, int i) {
        if (i >= s.length()) return false;
        char c = s.charAt(i);
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }
}

