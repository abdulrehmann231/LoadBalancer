import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Splits file into encrypted chunks, stores across healthy nodes; on retrieval fetches and reassembles.
 */
public final class ChunkedService {
    private static final int CHUNK_SIZE = 64 * 1024; // 64KB
    private static final String ALGO = "AES/CBC/PKCS5Padding";

    private final ChunkStore chunkStore;
    private final byte[] key;

    public ChunkedService(ChunkStore chunkStore) {
        this.chunkStore = chunkStore;
        String keyB64 = System.getenv("ENCRYPTION_KEY");
        byte[] raw = (keyB64 != null && !keyB64.isBlank())
            ? Base64.getDecoder().decode(keyB64)
            : "defaultKey16bytes!!".getBytes(StandardCharsets.UTF_8);
        this.key = new byte[16];
        System.arraycopy(raw, 0, this.key, 0, Math.min(raw.length, 16));
    }

    public ChunkStore getChunkStore() {
        return chunkStore;
    }

    private static String pathToFileId(String path) {
        if (path == null || path.isBlank()) return "_";
        String s = path.replace("/", "_");
        return s.startsWith("_") ? s : "_" + s;
    }

    /** Save file as encrypted chunks across nodes; record placement in DB. */
    public void saveChunked(String path, byte[] body, List<String> healthyNodes) throws IOException {
        if (healthyNodes == null || healthyNodes.isEmpty()) throw new IOException("No nodes");
        SecureRandom rnd = new SecureRandom();
        byte[] iv = new byte[16];
        rnd.nextBytes(iv);
        String ivBase64 = Base64.getEncoder().encodeToString(iv);

        int numChunks = (body.length + CHUNK_SIZE - 1) / CHUNK_SIZE;
        String fileId = pathToFileId(path);
        int nodeIdx = 0;
        // First update metadata and clear any stale placement rows.
        chunkStore.saveChunkedMeta(path, numChunks, CHUNK_SIZE, body.length, ivBase64);

        // Then write chunks and record fresh placements.
        for (int i = 0; i < numChunks; i++) {
            int from = i * CHUNK_SIZE;
            int to = Math.min(from + CHUNK_SIZE, body.length);
            byte[] chunk = new byte[to - from];
            System.arraycopy(body, from, chunk, 0, chunk.length);
            byte[] encrypted = encrypt(chunk, iv);
            String nodeBase = healthyNodes.get(nodeIdx % healthyNodes.size());
            String nodeName = URI.create(nodeBase).getHost();
            if (nodeName == null) nodeName = nodeBase;
            putChunk(nodeBase, fileId, i, encrypted);
            chunkStore.addChunkPlacement(path, i, nodeName);
            nodeIdx++;
        }
    }

    /** Load chunked file from nodes, decrypt, return full content. */
    public byte[] loadChunked(String path, List<String> healthyNodes) throws IOException {
        ChunkStore.ChunkMeta meta = chunkStore.getChunkedMeta(path);
        if (meta == null) return null;
        List<ChunkStore.ChunkPlace> places = chunkStore.getChunkPlacements(path);
        if (places.size() != meta.numChunks) {
            System.err.println("ChunkedService loadChunked: chunk count mismatch for " + path
                + " meta.numChunks=" + meta.numChunks + " placements=" + places.size()
                + " – attempting repair from healthy nodes");
            places = tryRepairPlacements(path, meta, healthyNodes);
            if (places.size() != meta.numChunks) {
                throw new IOException("Chunk count mismatch after repair for path " + path
                    + " meta.numChunks=" + meta.numChunks + " placements=" + places.size());
            }
        }
        byte[] iv = Base64.getDecoder().decode(meta.ivBase64 != null ? meta.ivBase64 : "");

        List<byte[]> chunks = new ArrayList<>();
        for (ChunkStore.ChunkPlace p : places) {
            byte[] enc = getChunk(p.storageNode, pathToFileId(path), p.chunkIndex);
            if (enc == null) throw new IOException("Failed to fetch chunk " + p.chunkIndex + " from " + p.storageNode);
            chunks.add(decrypt(enc, iv));
        }
        int total = 0;
        for (byte[] c : chunks) total += c.length;
        byte[] out = new byte[total];
        int off = 0;
        for (byte[] c : chunks) {
            System.arraycopy(c, 0, out, off, c.length);
            off += c.length;
        }
        return out;
    }

    /**
     * Best-effort repair when placement rows are missing or out of sync with metadata.
     * For each expected chunk index, probe all healthy nodes for the encrypted chunk;
     * when found, record placement in DB and in-memory list.
     */
    private List<ChunkStore.ChunkPlace> tryRepairPlacements(String path, ChunkStore.ChunkMeta meta, List<String> healthyNodes) {
        List<ChunkStore.ChunkPlace> repaired = new ArrayList<>();
        if (healthyNodes == null || healthyNodes.isEmpty()) {
            System.err.println("ChunkedService repair: no healthy nodes available for " + path);
            return repaired;
        }
        String fileId = pathToFileId(path);
        for (int i = 0; i < meta.numChunks; i++) {
            boolean found = false;
            for (String base : healthyNodes) {
                String nodeName = null;
                try {
                    nodeName = URI.create(base).getHost();
                    if (nodeName == null || nodeName.isBlank()) nodeName = base;
                    byte[] enc = getChunk(nodeName, fileId, i);
                    if (enc != null && enc.length > 0) {
                        // Record repaired placement
                        chunkStore.addChunkPlacement(path, i, nodeName);
                        repaired.add(new ChunkStore.ChunkPlace(i, nodeName));
                        System.out.println("ChunkedService repair: found chunk " + i + " for " + path + " on " + nodeName);
                        found = true;
                        break;
                    }
                } catch (IOException ex) {
                    System.err.println("ChunkedService repair: error probing node " + nodeName + " for chunk " + i + " of " + path + ": " + ex.getMessage());
                }
            }
            if (!found) {
                System.err.println("ChunkedService repair: missing chunk " + i + " for " + path);
            }
        }
        return repaired;
    }

    /** Delete chunked file: remove chunks from all nodes and clear DB metadata. */
    public void deleteChunked(String path) throws IOException {
        ChunkStore.ChunkMeta meta = chunkStore.getChunkedMeta(path);
        if (meta == null) return;
        List<ChunkStore.ChunkPlace> places = chunkStore.getChunkPlacements(path);
        String fileId = pathToFileId(path);
        for (ChunkStore.ChunkPlace p : places) {
            deleteChunk(p.storageNode, fileId, p.chunkIndex);
        }
        chunkStore.deleteChunked(path);
    }

    private void deleteChunk(String nodeName, String fileId, int index) {
        try {
            String nodeBase = "http://" + nodeName + ":8080";
            URL url = new URL(nodeBase + "/chunks/" + fileId + "/" + index);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("DELETE");
            conn.setConnectTimeout(5000);
            conn.getResponseCode();
            conn.disconnect();
        } catch (Exception e) {
            System.err.println("ChunkedService deleteChunk " + nodeName + " " + index + ": " + e.getMessage());
        }
    }

    private void putChunk(String nodeBase, String fileId, int index, byte[] encrypted) throws IOException {
        URL url = new URL(nodeBase + "/chunks/" + fileId + "/" + index);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("PUT");
        conn.setDoOutput(true);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(30000);
        conn.setRequestProperty("Content-Type", "application/octet-stream");
        conn.setFixedLengthStreamingMode(encrypted.length);
        try {
            conn.getOutputStream().write(encrypted);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new IOException("PUT chunk failed: " + code);
        } finally {
            conn.disconnect();
        }
    }

    private byte[] getChunk(String nodeName, String fileId, int index) throws IOException {
        String nodeBase = "http://" + nodeName + ":8080";
        URL url = new URL(nodeBase + "/chunks/" + fileId + "/" + index);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(30000);
        try {
            int code = conn.getResponseCode();
            if (code != 200) return null;
            return conn.getInputStream().readAllBytes();
        } finally {
            conn.disconnect();
        }
    }

    private byte[] encrypt(byte[] plain, byte[] iv) {
        try {
            Cipher c = Cipher.getInstance(ALGO);
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            return c.doFinal(plain);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private byte[] decrypt(byte[] cipher, byte[] iv) {
        try {
            Cipher c = Cipher.getInstance(ALGO);
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            return c.doFinal(cipher);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
