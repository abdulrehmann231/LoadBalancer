import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/** Persists chunked file metadata and placement in MySQL. */
public final class ChunkStore {
    private final String jdbcUrl;
    private final String user;
    private final String password;

    public ChunkStore() {
        String host = System.getenv("MYSQL_HOST");
        if (host == null || host.isBlank()) host = "mysql";
        String port = System.getenv("MYSQL_PORT");
        if (port == null || port.isBlank()) port = "3306";
        String db = System.getenv("MYSQL_DATABASE");
        if (db == null || db.isBlank()) db = "comp20081";
        this.jdbcUrl = "jdbc:mysql://" + host + ":" + port + "/" + db + "?useSSL=false&allowPublicKeyRetrieval=true";
        this.user = System.getenv("MYSQL_USER") != null && !System.getenv("MYSQL_USER").isBlank() ? System.getenv("MYSQL_USER") : "app";
        this.password = System.getenv("MYSQL_PASSWORD") != null && !System.getenv("MYSQL_PASSWORD").isBlank() ? System.getenv("MYSQL_PASSWORD") : "app";
    }

    public static final class ChunkMeta {
        public final String path;
        public final int numChunks;
        public final int chunkSize;
        public final long totalSize;
        public final String ivBase64;
        public ChunkMeta(String path, int numChunks, int chunkSize, long totalSize, String ivBase64) {
            this.path = path;
            this.numChunks = numChunks;
            this.chunkSize = chunkSize;
            this.totalSize = totalSize;
            this.ivBase64 = ivBase64;
        }
    }

    public static final class ChunkPlace {
        public final int chunkIndex;
        public final String storageNode;
        public ChunkPlace(int chunkIndex, String storageNode) {
            this.chunkIndex = chunkIndex;
            this.storageNode = storageNode;
        }
    }

    public void saveChunkedMeta(String path, int numChunks, int chunkSize, long totalSize, String ivBase64) {
        try (Connection c = DriverManager.getConnection(jdbcUrl, user, password)) {
            try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO chunked_files (path, num_chunks, chunk_size, total_size, iv_base64) VALUES (?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE num_chunks=VALUES(num_chunks), chunk_size=VALUES(chunk_size), total_size=VALUES(total_size), iv_base64=VALUES(iv_base64)")) {
                ps.setString(1, path);
                ps.setInt(2, numChunks);
                ps.setInt(3, chunkSize);
                ps.setLong(4, totalSize);
                ps.setString(5, ivBase64);
                ps.executeUpdate();
            }
            try (PreparedStatement del = c.prepareStatement("DELETE FROM chunk_placement_path WHERE path = ?")) {
                del.setString(1, path);
                del.executeUpdate();
            }
        } catch (SQLException e) {
            System.err.println("ChunkStore saveChunkedMeta: " + e.getMessage());
        }
    }

    public void addChunkPlacement(String path, int chunkIndex, String storageNode) {
        try (Connection c = DriverManager.getConnection(jdbcUrl, user, password)) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO chunk_placement_path (path, chunk_index, storage_node) VALUES (?, ?, ?)")) {
                ps.setString(1, path);
                ps.setInt(2, chunkIndex);
                ps.setString(3, storageNode);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            System.err.println("ChunkStore addChunkPlacement: " + e.getMessage());
        }
    }

    public ChunkMeta getChunkedMeta(String path) {
        try (Connection c = DriverManager.getConnection(jdbcUrl, user, password)) {
            try (PreparedStatement ps = c.prepareStatement("SELECT path, num_chunks, chunk_size, total_size, iv_base64 FROM chunked_files WHERE path = ?")) {
                ps.setString(1, path);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return new ChunkMeta(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getLong(4), rs.getString(5));
                    }
                }
            }
        } catch (SQLException e) {
            System.err.println("ChunkStore getChunkedMeta: " + e.getMessage());
        }
        return null;
    }

    public List<ChunkPlace> getChunkPlacements(String path) {
        List<ChunkPlace> list = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(jdbcUrl, user, password)) {
            try (PreparedStatement ps = c.prepareStatement("SELECT chunk_index, storage_node FROM chunk_placement_path WHERE path = ? ORDER BY chunk_index")) {
                ps.setString(1, path);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(new ChunkPlace(rs.getInt(1), rs.getString(2)));
                    }
                }
            }
        } catch (SQLException e) {
            System.err.println("ChunkStore getChunkPlacements: " + e.getMessage());
        }
        return list;
    }

    public void deleteChunked(String path) {
        try (Connection c = DriverManager.getConnection(jdbcUrl, user, password)) {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM chunk_placement_path WHERE path = ?")) {
                ps.setString(1, path);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM chunked_files WHERE path = ?")) {
                ps.setString(1, path);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            System.err.println("ChunkStore deleteChunked: " + e.getMessage());
        }
    }

    /** Entry for directory listing: chunked file that is a direct child of the given directory. */
    public static final class ChunkedDirEntry {
        public final String path;
        public final long totalSize;
        public final long modified;

        public ChunkedDirEntry(String path, long totalSize, long modified) {
            this.path = path;
            this.totalSize = totalSize;
            this.modified = modified;
        }
    }

    /** Aggregate statistics for chunked files and chunk placement. */
    public static final class ChunkStats {
        public final long totalChunkedFiles;
        public final long totalChunks;
        public final java.util.Map<String, Long> chunksPerNode;

        public ChunkStats(long totalChunkedFiles, long totalChunks, java.util.Map<String, Long> chunksPerNode) {
            this.totalChunkedFiles = totalChunkedFiles;
            this.totalChunks = totalChunks;
            this.chunksPerNode = chunksPerNode != null ? chunksPerNode : new java.util.HashMap<>();
        }
    }

    /**
     * Returns chunked files that are direct children of parentDir (e.g. /docs -> /docs/file.txt, not /docs/sub/file.txt).
     * parentDir is normalized (leading /, no trailing / except for root).
     */
    public List<ChunkedDirEntry> getDirectChildChunkedPaths(String parentDir) {
        List<ChunkedDirEntry> list = new ArrayList<>();
        if (parentDir == null) return list;
        String normalized = parentDir.trim();
        if (normalized.isEmpty()) normalized = "/";
        else if (!normalized.startsWith("/")) normalized = "/" + normalized;
        if (normalized.length() > 1 && normalized.endsWith("/")) normalized = normalized.substring(0, normalized.length() - 1);
        String prefix = "/".equals(normalized) ? "/" : normalized + "/";
        String likePrefix = prefix + "%";
        String likePrefixSlash = prefix + "%/%";
        try (Connection c = DriverManager.getConnection(jdbcUrl, user, password)) {
            try (PreparedStatement ps = c.prepareStatement(
                "SELECT path, total_size, created_at FROM chunked_files WHERE path LIKE ? AND path NOT LIKE ?")) {
                ps.setString(1, likePrefix);
                ps.setString(2, likePrefixSlash);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long mod = 0;
                        try {
                            java.sql.Timestamp ts = rs.getTimestamp(3);
                            if (ts != null) mod = ts.getTime();
                        } catch (Exception ignored) {}
                        list.add(new ChunkedDirEntry(rs.getString(1), rs.getLong(2), mod));
                    }
                }
            }
        } catch (SQLException e) {
            System.err.println("ChunkStore getDirectChildChunkedPaths: " + e.getMessage());
        }
        return list;
    }

    /**
     * Returns aggregate statistics: number of chunked files, total chunks,
     * and per-storage-node chunk counts.
     */
    public ChunkStats getStats() {
        long totalFiles = 0;
        long totalChunks = 0;
        java.util.Map<String, Long> perNode = new java.util.HashMap<>();
        try (Connection c = DriverManager.getConnection(jdbcUrl, user, password)) {
            // Total chunked files and total chunks
            try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*), COALESCE(SUM(num_chunks),0) FROM chunked_files")) {
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        totalFiles = rs.getLong(1);
                        totalChunks = rs.getLong(2);
                    }
                }
            }
            // Per-node chunk counts
            try (PreparedStatement ps = c.prepareStatement("SELECT storage_node, COUNT(*) FROM chunk_placement_path GROUP BY storage_node")) {
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String node = rs.getString(1);
                        long count = rs.getLong(2);
                        perNode.put(node, count);
                    }
                }
            }
        } catch (SQLException e) {
            System.err.println("ChunkStore getStats: " + e.getMessage());
        }
        return new ChunkStats(totalFiles, totalChunks, perNode);
    }
}
