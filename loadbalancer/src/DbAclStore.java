import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/**
 * Persists path ACLs in MySQL (path_acls table). Retains access permissions for users.
 */
public final class DbAclStore {
    private final String jdbcUrl;
    private final String user;
    private final String password;

    public DbAclStore() {
        String host = System.getenv("MYSQL_HOST");
        if (host == null || host.isBlank()) host = "mysql";
        String port = System.getenv("MYSQL_PORT");
        if (port == null || port.isBlank()) port = "3306";
        String db = System.getenv("MYSQL_DATABASE");
        if (db == null || db.isBlank()) db = "comp20081";
        this.jdbcUrl = "jdbc:mysql://" + host + ":" + port + "/" + db + "?useSSL=false&allowPublicKeyRetrieval=true";

        String userEnv = System.getenv("MYSQL_USER");
        if (userEnv == null || userEnv.isBlank()) {
            this.user = "app";
        } else {
            this.user = userEnv;
        }

        String passwordEnv = System.getenv("MYSQL_PASSWORD");
        if (passwordEnv == null || passwordEnv.isBlank()) {
            this.password = "app";
        } else {
            this.password = passwordEnv;
        }
    }

    public static final class AclRow {
        public final String username;
        public final boolean canRead;
        public final boolean canWrite;
        public AclRow(String username, boolean canRead, boolean canWrite) {
            this.username = username;
            this.canRead = canRead;
            this.canWrite = canWrite;
        }
    }

    public List<AclRow> getAcls(String path) {
        List<AclRow> list = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(jdbcUrl, user, password)) {
            try (PreparedStatement ps = c.prepareStatement("SELECT username, can_read, can_write FROM path_acls WHERE path = ?")) {
                ps.setString(1, path);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(new AclRow(
                            rs.getString(1),
                            rs.getInt(2) != 0,
                            rs.getInt(3) != 0
                        ));
                    }
                }
            }
        } catch (SQLException e) {
            System.err.println("DbAclStore getAcls: " + e.getMessage());
        }
        return list;
    }

    public void setAcl(String path, String username, boolean canRead, boolean canWrite) {
        try (Connection c = DriverManager.getConnection(jdbcUrl, user, password)) {
            try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO path_acls (path, username, can_read, can_write) VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE can_read = VALUES(can_read), can_write = VALUES(can_write)")) {
                ps.setString(1, path);
                ps.setString(2, username);
                ps.setInt(3, canRead ? 1 : 0);
                ps.setInt(4, canWrite ? 1 : 0);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            System.err.println("DbAclStore setAcl: " + e.getMessage());
        }
    }

    /**
     * Persist a metrics snapshot JSON into the shared logs table (log_type = 'METRICS').
     * This allows offline analysis of load balancer performance over time.
     */
    public void appendMetricsLog(String json) {
        if (json == null || json.isBlank()) return;
        try (Connection c = DriverManager.getConnection(jdbcUrl, user, password)) {
            try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO logs (log_type, user_id, message, details) VALUES ('METRICS', NULL, ?, ?)")) {
                ps.setString(1, "LB_METRICS");
                ps.setString(2, json);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            System.err.println("DbAclStore appendMetricsLog: " + e.getMessage());
        }
    }

    /**
     * Return the most recent METRICS snapshot JSON from the logs table, or null if none.
     */
    public String getLastMetricsSnapshot() {
        try (Connection c = DriverManager.getConnection(jdbcUrl, user, password)) {
            try (PreparedStatement ps = c.prepareStatement(
                "SELECT details FROM logs WHERE log_type = 'METRICS' ORDER BY created_at DESC LIMIT 1")) {
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return rs.getString(1);
                    }
                }
            }
        } catch (SQLException e) {
            System.err.println("DbAclStore getLastMetricsSnapshot: " + e.getMessage());
        }
        return null;
    }
}
