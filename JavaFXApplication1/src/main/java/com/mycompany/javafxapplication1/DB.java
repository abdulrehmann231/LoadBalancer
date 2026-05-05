package com.mycompany.javafxapplication1;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import java.util.Base64;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.spec.InvalidKeySpecException;
import java.util.Arrays;
import java.util.Random;
import java.util.Scanner;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.nio.file.Path;
import java.nio.file.Paths;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public class DB {

    private static final String JDBC_PREFIX = "jdbc:sqlite:";
    private static final String ENV_DB_PATH = "SQLITE_DB_PATH";
    private static final String DB_FILE_NAME = "comp20081.db";
    private static final String DATA_DIR_NAME = "data";
    private static final String ROLE_STANDARD = "STANDARD";
    private static final String ROLE_ADMIN = "ADMIN";

    // MySQL environment configuration for remote user sync
    private static final String MYSQL_ENV_HOST = "MYSQL_HOST";
    private static final String MYSQL_ENV_PORT = "MYSQL_PORT";
    private static final String MYSQL_ENV_DB = "MYSQL_DATABASE";
    private static final String MYSQL_ENV_USER = "MYSQL_USER";
    private static final String MYSQL_ENV_PASSWORD = "MYSQL_PASSWORD";
    private static final String MYSQL_DEFAULT_HOST = "mysql";
    private static final String MYSQL_DEFAULT_PORT = "3306";
    private static final String MYSQL_DEFAULT_DB = "comp20081";
    private static final String MYSQL_DEFAULT_USER = "app";
    private static final String MYSQL_DEFAULT_PASSWORD = "app";

    /**
     * Absolute filesystem path (without the JDBC prefix) to the SQLite DB file
     * that we resolved at startup. Used to place the .salt file alongside the DB.
     */
    private static String dbPathOnDisk;

    /**
     * JDBC URL and credentials for the remote MySQL database (users + sync).
     */
    private static String mysqlJdbcUrl;
    private static String mysqlUser;
    private static String mysqlPassword;

    // Resolve the DB path once: prefer explicit env, otherwise use a "data" folder
    // next to the JAR; finally fall back under user.home if needed.
    private String fileName = resolveDbPath();
    private int timeout = 30;
    private String dataBaseTableName = "Users";

    private Connection connection = null;
    private Random random = new SecureRandom();
    private String characters = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    private int iterations = 10000;
    private int keylength = 256;
    private String saltValue;

    static {
        // Resolve MySQL connection details once for the GUI container.
        String host = System.getenv(MYSQL_ENV_HOST);
        if (host == null || host.isBlank()) host = MYSQL_DEFAULT_HOST;
        String port = System.getenv(MYSQL_ENV_PORT);
        if (port == null || port.isBlank()) port = MYSQL_DEFAULT_PORT;
        String db = System.getenv(MYSQL_ENV_DB);
        if (db == null || db.isBlank()) db = MYSQL_DEFAULT_DB;
        mysqlJdbcUrl = "jdbc:mysql://" + host + ":" + port + "/" + db + "?useSSL=false&allowPublicKeyRetrieval=true";

        String u = System.getenv(MYSQL_ENV_USER);
        mysqlUser = (u != null && !u.isBlank()) ? u : MYSQL_DEFAULT_USER;
        String p = System.getenv(MYSQL_ENV_PASSWORD);
        mysqlPassword = (p != null && !p.isBlank()) ? p : MYSQL_DEFAULT_PASSWORD;
    }

    /** Resolve DB path: use env if set, otherwise use ./data next to the JAR, then fall back to user.home if not writable. */
    private static String resolveDbPath() {
        // 1) Explicit DB path via environment variable always wins.
        String envPath = System.getenv(ENV_DB_PATH);
        if (envPath != null && !envPath.isEmpty()) {
            dbPathOnDisk = envPath;
            return JDBC_PREFIX + envPath;
        }

        // 2) Try to locate a "data" directory next to the running JAR.
        try {
            Path jarPath = Paths.get(DB.class.getProtectionDomain()
                    .getCodeSource()
                    .getLocation()
                    .toURI());
            Path jarDir = jarPath.getParent();
            if (jarDir != null) {
                Path dataDir = jarDir.resolve(DATA_DIR_NAME);
                File dataDirFile = dataDir.toFile();
                if (!dataDirFile.exists()) {
                    // Best-effort: create the directory if it doesn't exist.
                    dataDirFile.mkdirs();
                }
                if (dataDirFile.exists() && dataDirFile.canWrite()) {
                    Path dbPath = dataDir.resolve(DB_FILE_NAME);
                    dbPathOnDisk = dbPath.toString();
                    return JDBC_PREFIX + dbPathOnDisk;
                }
            }
        } catch (Exception ignored) {
            // Fall through to user.home-based fallback.
        }

        // 3) Fallback: put the DB under user.home/app/data if possible.
        String userHome = System.getProperty("user.home");
        File appDir = new File(userHome, "app");
        File dataDir = new File(appDir, DATA_DIR_NAME);
        if (!dataDir.exists()) {
            dataDir.mkdirs();
        }
        if (dataDir.exists() && dataDir.canWrite()) {
            File dbFile = new File(dataDir, DB_FILE_NAME);
            dbPathOnDisk = dbFile.getAbsolutePath();
            return JDBC_PREFIX + dbPathOnDisk;
        }

        // 4) Last resort: original behaviour under user.home.
        dbPathOnDisk = userHome + File.separator + ".comp20081.db";
        return JDBC_PREFIX + dbPathOnDisk;
    }

    DB() {
        // Place the primary .salt file alongside the resolved DB file whenever possible.
        String saltPath;
        if (dbPathOnDisk != null && !dbPathOnDisk.isEmpty()) {
            int last = Math.max(dbPathOnDisk.lastIndexOf('/'), dbPathOnDisk.lastIndexOf('\\'));
            String dir = (last <= 0 ? "." : dbPathOnDisk.substring(0, last));
            saltPath = dir + File.separator + ".salt";
        } else {
            saltPath = ".salt";
        }

        String fallbackPath = System.getProperty("user.home") + File.separator + ".comp20081_salt";
        File primary = new File(saltPath);
        File fallback = new File(fallbackPath);
        try {
            if (primary.exists()) {
                try (Scanner r = new Scanner(primary)) {
                    if (r.hasNextLine()) saltValue = r.nextLine();
                }
            }
            if (saltValue == null && fallback.exists()) {
                try (Scanner r = new Scanner(fallback)) {
                    if (r.hasNextLine()) saltValue = r.nextLine();
                }
            }
            if (saltValue == null) {
                saltValue = getSaltvalue(30);
                try {
                    try (FileWriter w = new FileWriter(primary)) {
                        w.write(saltValue);
                    }
                } catch (IOException e) {
                    try (FileWriter w = new FileWriter(fallback)) {
                        w.write(saltValue);
                    }
                }
            }

            // Ensure there is at least one admin user in the local SQLite DB
            ensureDefaultAdminUser();
            
            // Create Sessions table for storing session data
            createSessionsTable();

            // Best-effort: ensure local SQLite users are mirrored to remote MySQL users table.
            try {
                synchroniseUsersWithMySql();
            } catch (Exception syncEx) {
                Logger.getLogger(DB.class.getName()).log(Level.WARNING, "Failed to synchronise users with MySQL on startup", syncEx);
            }
        } catch (IOException e) {
            e.printStackTrace();
            if (saltValue == null) saltValue = getSaltvalue(30);
        }
    }

    public void createTable(String tableName) throws ClassNotFoundException {
        try {
            Class.forName("org.sqlite.JDBC");
            connection = DriverManager.getConnection(fileName);
            Statement statement = connection.createStatement();
            statement.setQueryTimeout(timeout);
            statement.executeUpdate(
                "create table if not exists " + tableName +
                "(id integer primary key autoincrement, name string, password string, role string)"
            );
        } catch (SQLException ex) {
            Logger.getLogger(DB.class.getName()).log(Level.SEVERE, null, ex);
        } finally {
            closeConnection();
        }
    }

    /**
     * Create the Sessions table to store user session data (username, role, login_time).
     * This table is used to persist sessions across app restarts.
     */
    private void createSessionsTable() {
        try {
            Class.forName("org.sqlite.JDBC");
            connection = DriverManager.getConnection(fileName);
            Statement statement = connection.createStatement();
            statement.setQueryTimeout(timeout);
            statement.executeUpdate(
                "create table if not exists Sessions " +
                "(id integer primary key autoincrement, username string unique, role string, login_time integer)"
            );
        } catch (Exception ex) {
            Logger.getLogger(DB.class.getName()).log(Level.WARNING, "Failed to create Sessions table", ex);
        } finally {
            closeConnection();
        }
    }

    public void delTable(String tableName) throws ClassNotFoundException {
        try {
            Class.forName("org.sqlite.JDBC");
            connection = DriverManager.getConnection(fileName);
            Statement statement = connection.createStatement();
            statement.setQueryTimeout(timeout);
            statement.executeUpdate("drop table if exists " + tableName);
        } catch (SQLException ex) {
            Logger.getLogger(DB.class.getName()).log(Level.SEVERE, null, ex);
        } finally {
            closeConnection();
        }
    }

    public void addDataToDB(String user, String password)
            throws InvalidKeySpecException, ClassNotFoundException {

        try {
            Class.forName("org.sqlite.JDBC");
            connection = DriverManager.getConnection(fileName);
            Statement statement = connection.createStatement();
            statement.setQueryTimeout(timeout);

            String hash = generateSecurePassword(password);
            statement.executeUpdate(
                "insert into " + dataBaseTableName +
                " (name, password, role) values('" +
                user + "','" + hash + "','" + ROLE_STANDARD + "')"
            );

            // Mirror creation to remote MySQL users table (best-effort).
            syncUserToMySql(user, hash, ROLE_STANDARD);
        } catch (SQLException ex) {
            Logger.getLogger(DB.class.getName()).log(Level.SEVERE, null, ex);
        } finally {
            closeConnection();
        }
    }

    public ObservableList<User> getDataFromTable() throws ClassNotFoundException {
        ObservableList<User> result = FXCollections.observableArrayList();
        try {
            Class.forName("org.sqlite.JDBC");
            connection = DriverManager.getConnection(fileName);
            Statement statement = connection.createStatement();
            statement.setQueryTimeout(timeout);

            ResultSet rs = statement.executeQuery("select * from " + dataBaseTableName);
            while (rs.next()) {
                String role = rs.getString("role");
                if (role == null || role.isBlank()) {
                    role = "STANDARD";
                }
                result.add(new User(
                    rs.getString("name"),
                    rs.getString("password"),
                    role
                ));
            }

        } catch (SQLException ex) {
            Logger.getLogger(DB.class.getName()).log(Level.SEVERE, null, ex);
        } finally {
            closeConnection();
        }
        return result;
    }

    /**
     * Look up the role for a given username in the local SQLite Users table.
     * Returns the role string (e.g. "ADMIN" or "STANDARD"), or null if not found.
     */
    public String getUserRole(String username) throws ClassNotFoundException {
        String role = null;
        try {
            Class.forName("org.sqlite.JDBC");
            connection = DriverManager.getConnection(fileName);
            Statement statement = connection.createStatement();
            statement.setQueryTimeout(timeout);

            ResultSet rs = statement.executeQuery(
                "select role from " + dataBaseTableName +
                " where name = '" + username + "'"
            );
            if (rs.next()) {
                role = rs.getString("role");
            }
            rs.close();
        } catch (SQLException ex) {
            Logger.getLogger(DB.class.getName()).log(Level.SEVERE, null, ex);
        } finally {
            closeConnection();
        }
        return role;
    }

    public boolean validateUser(String user, String pass)
            throws InvalidKeySpecException, ClassNotFoundException {

        boolean flag = false;
        try {
            Class.forName("org.sqlite.JDBC");
            connection = DriverManager.getConnection(fileName);
            Statement statement = connection.createStatement();
            statement.setQueryTimeout(timeout);

            ResultSet rs = statement.executeQuery(
                "select name, password from " + dataBaseTableName
            );

            String inPass = generateSecurePassword(pass);

            while (rs.next()) {
                if (user.equals(rs.getString("name")) &&
                    rs.getString("password").equals(inPass)) {
                    flag = true;
                    break;
                }
            }

        } catch (SQLException ex) {
            Logger.getLogger(DB.class.getName()).log(Level.SEVERE, null, ex);
        } finally {
            closeConnection();
        }
        return flag;
    }

    /**
     * Promote the given user to ADMIN role in the local SQLite Users table.
     */
    public void promoteToAdmin(String username) throws ClassNotFoundException {
        try {
            Class.forName("org.sqlite.JDBC");
            connection = DriverManager.getConnection(fileName);
            Statement statement = connection.createStatement();
            statement.setQueryTimeout(timeout);
            statement.executeUpdate(
                "update " + dataBaseTableName +
                " set role = '" + ROLE_ADMIN + "'" +
                " where name = '" + username + "'"
            );
            // Mirror promotion to remote MySQL users table.
            promoteUserToAdminInMySql(username);
        } catch (SQLException ex) {
            Logger.getLogger(DB.class.getName()).log(Level.SEVERE, null, ex);
        } finally {
            closeConnection();
        }
    }

    /**
     * Check if a user with the given username already exists in the local SQLite Users table.
     */
    public boolean userExists(String username) throws ClassNotFoundException {
        boolean exists = false;
        try {
            Class.forName("org.sqlite.JDBC");
            connection = DriverManager.getConnection(fileName);
            Statement statement = connection.createStatement();
            statement.setQueryTimeout(timeout);

            ResultSet rs = statement.executeQuery(
                "select count(*) as cnt from " + dataBaseTableName +
                " where name = '" + username + "'"
            );
            if (rs.next()) {
                exists = rs.getInt("cnt") > 0;
            }
            rs.close();
        } catch (SQLException ex) {
            Logger.getLogger(DB.class.getName()).log(Level.SEVERE, null, ex);
        } finally {
            closeConnection();
        }
        return exists;
    }

    /**
     * Delete the given user from the local SQLite Users table.
     * Throws IllegalArgumentException if trying to delete the current admin user (self-deletion prevention).
     */
    public void deleteUser(String username, String currentUser) throws ClassNotFoundException {
        if (username != null && username.equals(currentUser)) {
            throw new IllegalArgumentException("Cannot delete your own account");
        }
        try {
            Class.forName("org.sqlite.JDBC");
            connection = DriverManager.getConnection(fileName);
            Statement statement = connection.createStatement();
            statement.setQueryTimeout(timeout);
            statement.executeUpdate(
                "delete from " + dataBaseTableName +
                " where name = '" + username + "'"
            );
            // Mirror deletion to remote MySQL.
            deleteUserFromMySql(username);
        } catch (SQLException ex) {
            Logger.getLogger(DB.class.getName()).log(Level.SEVERE, null, ex);
        } finally {
            closeConnection();
        }
    }

    /**
     * Ensure there is at least one ADMIN user in the local SQLite DB.
     * If the Users table is empty, create a default admin account:
     * username 'admin', password 'admin' (hashed), role 'ADMIN'.
     *
     * This gives markers an obvious way to log in as an admin while still
     * using proper password hashing.
     */
    private void ensureDefaultAdminUser() {
        try {
            Class.forName("org.sqlite.JDBC");
            connection = DriverManager.getConnection(fileName);
            Statement statement = connection.createStatement();
            statement.setQueryTimeout(timeout);

            // Check if any user with ADMIN role already exists.
            ResultSet rs = statement.executeQuery(
                "select count(*) as cnt from " + dataBaseTableName +
                " where role = '" + ROLE_ADMIN + "'"
            );
            int adminCount = 0;
            if (rs.next()) {
                adminCount = rs.getInt("cnt");
            }
            rs.close();

            if (adminCount == 0) {
                // Create a default admin account.
                String defaultUser = "admin";
                String defaultPassHash = generateSecurePassword("admin");
                statement.executeUpdate(
                    "insert into " + dataBaseTableName +
                    " (name, password, role) values('" +
                    defaultUser + "','" + defaultPassHash + "','" + ROLE_ADMIN + "')"
                );
                // Also create / update the admin user in remote MySQL.
                syncUserToMySql(defaultUser, defaultPassHash, ROLE_ADMIN);
            }
        } catch (Exception ex) {
            // Log but do not fail app startup if this seeding step has issues.
            Logger.getLogger(DB.class.getName()).log(Level.WARNING, "Failed to ensure default admin user", ex);
        } finally {
            closeConnection();
        }
    }

    private void closeConnection() {
        try {
            if (connection != null) {
                connection.close();
            }
        } catch (SQLException e) {
            System.err.println(e.getMessage());
        }
    }

    private String getSaltvalue(int length) {
        StringBuilder finalval = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            finalval.append(characters.charAt(
                random.nextInt(characters.length())
            ));
        }
        return finalval.toString();
    }

    private byte[] hash(char[] password, byte[] salt)
            throws InvalidKeySpecException {

        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, keylength);
        Arrays.fill(password, Character.MIN_VALUE);
        try {
            SecretKeyFactory skf =
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1");
            return skf.generateSecret(spec).getEncoded();
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError("Error hashing password", e);
        } finally {
            spec.clearPassword();
        }
    }

    public String generateSecurePassword(String password)
            throws InvalidKeySpecException {

        byte[] securePassword =
            hash(password.toCharArray(), saltValue.getBytes());

        return Base64.getEncoder().encodeToString(securePassword);
    }

    /**
     * Update the password for a given user in the local SQLite DB and mirror it to MySQL.
     * Used by both standard and admin users when changing account details.
     */
    public void updateUserPassword(String username, String newPassword)
            throws ClassNotFoundException, InvalidKeySpecException {
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("Username is required");
        }
        if (newPassword == null || newPassword.isBlank()) {
            throw new IllegalArgumentException("New password cannot be empty");
        }
        String hash = generateSecurePassword(newPassword);
        try {
            Class.forName("org.sqlite.JDBC");
            connection = DriverManager.getConnection(fileName);
            Statement statement = connection.createStatement();
            statement.setQueryTimeout(timeout);
            statement.executeUpdate(
                "update " + dataBaseTableName +
                " set password = '" + hash + "'" +
                " where name = '" + username + "'"
            );
        } catch (SQLException ex) {
            Logger.getLogger(DB.class.getName()).log(Level.SEVERE, null, ex);
        } finally {
            closeConnection();
        }

        // Mirror to MySQL (best-effort).
        try {
            String role = getUserRole(username);
            if (role == null || role.isBlank()) {
                role = ROLE_STANDARD;
            }
            syncUserToMySql(username, hash, role);
        } catch (Exception ex) {
            Logger.getLogger(DB.class.getName()).log(Level.WARNING, "Failed to mirror password update to MySQL for " + username, ex);
        }
    }

    public String getTableName() {
        return dataBaseTableName;
    }

    public void log(String message) {
        System.out.println(message);
    }

    /**
     * Append an application log entry to both MySQL (logs table) and a local logs.txt file
     * living alongside the SQLite DB file. Best-effort only: failures are logged but ignored.
     */
    public static void appendLog(String time, String user, String action, String details) {
        String safeTime = time != null ? time : "";
        String safeUser = user != null ? user : "";
        String safeAction = action != null ? action : "";
        String safeDetails = details != null ? details : "";

        // 1) Write to local logs.txt next to the DB file (if we know the path).
        try {
            if (dbPathOnDisk != null && !dbPathOnDisk.isBlank()) {
                int last = Math.max(dbPathOnDisk.lastIndexOf('/'), dbPathOnDisk.lastIndexOf('\\'));
                String dir = (last <= 0 ? "." : dbPathOnDisk.substring(0, last));
                File logsFile = new File(dir, "logs.txt");
                String line = String.format("%s | %s | %s | %s%n", safeTime, safeUser, safeAction, safeDetails);
                synchronized (DB.class) {
                    try (FileWriter w = new FileWriter(logsFile, true)) {
                        w.write(line);
                    }
                }
            }
        } catch (IOException e) {
            Logger.getLogger(DB.class.getName()).log(Level.WARNING, "Failed to append log to local logs.txt", e);
        }

        // 2) Write to MySQL logs table (if reachable).
        try (Connection c = DriverManager.getConnection(mysqlJdbcUrl, mysqlUser, mysqlPassword)) {
            // Look up user_id if possible.
            Integer userId = null;
            if (!safeUser.isBlank()) {
                try (PreparedStatement ps = c.prepareStatement("SELECT id FROM users WHERE username = ? LIMIT 1")) {
                    ps.setString(1, safeUser);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) userId = rs.getInt(1);
                    }
                }
            }
            String sql = "INSERT INTO logs (log_type, user_id, message, details) VALUES (?, ?, ?, ?)";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, "APP");
                if (userId != null) ps.setInt(2, userId); else ps.setNull(2, java.sql.Types.INTEGER);
                ps.setString(3, safeAction);
                ps.setString(4, safeDetails);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            Logger.getLogger(DB.class.getName()).log(Level.WARNING, "Failed to append log to MySQL logs table", e);
        }
    }


    /**
     * Fetch persisted logs from MySQL logs table (most recent first).
     * Returns a list of [time, user, action, details].
     */
    public static List<String[]> fetchLogs() {
        List<String[]> rows = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(mysqlJdbcUrl, mysqlUser, mysqlPassword)) {
            String sql =
                "SELECT l.created_at, u.username, l.message, l.details " +
                "FROM logs l LEFT JOIN users u ON l.user_id = u.id " +
                "ORDER BY l.created_at DESC LIMIT 1000";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String time = rs.getString(1);
                        String user = rs.getString(2);
                        String msg = rs.getString(3);
                        String det = rs.getString(4);
                        rows.add(new String[]{
                            time != null ? time : "",
                            user != null ? user : "",
                            msg != null ? msg : "",
                            det != null ? det : ""
                        });
                    }
                }
            }
        } catch (SQLException e) {
            Logger.getLogger(DB.class.getName()).log(Level.WARNING, "Failed to fetch logs from MySQL", e);
        }
        return rows;
    }

    /**
     * Check if a user has WRITE access for a given path, mirroring the
     * load balancer's ACL semantics:
     * - If there are NO ACL rows for this path, everyone is allowed.
     * - If ACL rows exist, only users with can_write = 1 are allowed.
     * On any DB error, this falls back to "allowed" (fail-open) to avoid
     * breaking the UI; the load balancer still enforces ACLs authoritatively.
     */
    public static boolean hasWriteAccess(String path, String username) {
        if (path == null || path.isBlank()) return true;
        try (Connection c = DriverManager.getConnection(mysqlJdbcUrl, mysqlUser, mysqlPassword)) {
            try (PreparedStatement ps = c.prepareStatement("SELECT username, can_write FROM path_acls WHERE path = ?")) {
                ps.setString(1, path);
                try (ResultSet rs = ps.executeQuery()) {
                    boolean any = false;
                    boolean allowed = false;
                    while (rs.next()) {
                        any = true;
                        String u = rs.getString(1);
                        boolean canWrite = rs.getInt(2) != 0;
                        if (username != null && !username.isBlank() && username.equals(u) && canWrite) {
                            allowed = true;
                        }
                    }
                    if (!any) {
                        // No ACLs defined: allow everyone (same as LB).
                        return true;
                    }
                    return allowed;
                }
            }
        } catch (SQLException e) {
            Logger.getLogger(DB.class.getName()).log(Level.WARNING, "Failed to check write ACL for " + path, e);
            // Fail open; the load balancer will still enforce ACLs on write.
            return true;
        }
    }

    /**
     * Save a user session to the SQLite Sessions table.
     * This persists the session so it can survive app restarts.
     */
    public void saveSession(String username, String role) {
        try {
            Class.forName("org.sqlite.JDBC");
            connection = DriverManager.getConnection(fileName);
            Statement statement = connection.createStatement();
            statement.setQueryTimeout(timeout);
            
            // Use INSERT OR REPLACE to handle case where session already exists
            long loginTime = System.currentTimeMillis();
            statement.executeUpdate(
                "insert or replace into Sessions (username, role, login_time) " +
                "values('" + username + "','" + role + "'," + loginTime + ")"
            );
        } catch (Exception ex) {
            Logger.getLogger(DB.class.getName()).log(Level.WARNING, "Failed to save session", ex);
        } finally {
            closeConnection();
        }
    }

    /**
     * Load the current session from SQLite Sessions table.
     * Returns a String array [username, role] if session exists, null otherwise.
     */
    public String[] loadSession() {
        try {
            Class.forName("org.sqlite.JDBC");
            connection = DriverManager.getConnection(fileName);
            Statement statement = connection.createStatement();
            statement.setQueryTimeout(timeout);

            // Get the most recent session (there should only be one, but order by login_time desc)
            ResultSet rs = statement.executeQuery(
                "select username, role from Sessions order by login_time desc limit 1"
            );
            
            if (rs.next()) {
                String username = rs.getString("username");
                String role = rs.getString("role");
                rs.close();
                if (username != null && role != null) {
                    return new String[]{username, role};
                }
            }
            rs.close();
        } catch (Exception ex) {
            Logger.getLogger(DB.class.getName()).log(Level.WARNING, "Failed to load session", ex);
        } finally {
            closeConnection();
        }
        return null;
    }

    /**
     * Delete the current session from SQLite Sessions table.
     * Called on logout to clear persisted session data.
     */
    public void deleteSession() {
        try {
            Class.forName("org.sqlite.JDBC");
            connection = DriverManager.getConnection(fileName);
            Statement statement = connection.createStatement();
            statement.setQueryTimeout(timeout);
            statement.executeUpdate("delete from Sessions");
        } catch (Exception ex) {
            Logger.getLogger(DB.class.getName()).log(Level.WARNING, "Failed to delete session", ex);
        } finally {
            closeConnection();
        }
    }

    // ----- MySQL helpers for user synchronisation -----

    private Connection openMySqlConnection() throws SQLException {
        return DriverManager.getConnection(mysqlJdbcUrl, mysqlUser, mysqlPassword);
    }

    /**
     * Upsert a user into the remote MySQL `users` table (username, password_hash, role).
     */
    public void syncUserToMySql(String username, String passwordHash, String role) {
        if (username == null || username.isBlank() || passwordHash == null || passwordHash.isBlank()) return;
        if (role == null || role.isBlank()) role = ROLE_STANDARD;
        try (Connection c = openMySqlConnection()) {
            try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO users (username, password_hash, role) VALUES (?, ?, ?) " +
                "ON DUPLICATE KEY UPDATE password_hash = VALUES(password_hash), role = VALUES(role)")) {
                ps.setString(1, username);
                ps.setString(2, passwordHash);
                ps.setString(3, role.toLowerCase());
                ps.executeUpdate();
            }
        } catch (SQLException ex) {
            Logger.getLogger(DB.class.getName()).log(Level.WARNING, "syncUserToMySql failed for " + username, ex);
        }
    }

    /**
     * Promote user to ADMIN role in remote MySQL `users` table.
     */
    private void promoteUserToAdminInMySql(String username) {
        if (username == null || username.isBlank()) return;
        try (Connection c = openMySqlConnection()) {
            try (PreparedStatement ps = c.prepareStatement(
                "UPDATE users SET role = 'admin' WHERE username = ?")) {
                ps.setString(1, username);
                ps.executeUpdate();
            }
        } catch (SQLException ex) {
            Logger.getLogger(DB.class.getName()).log(Level.WARNING, "promoteUserToAdminInMySql failed for " + username, ex);
        }
    }

    /**
     * Delete user from remote MySQL `users` table.
     */
    private void deleteUserFromMySql(String username) {
        if (username == null || username.isBlank()) return;
        try (Connection c = openMySqlConnection()) {
            try (PreparedStatement ps = c.prepareStatement(
                "DELETE FROM users WHERE username = ?")) {
                ps.setString(1, username);
                ps.executeUpdate();
            }
        } catch (SQLException ex) {
            Logger.getLogger(DB.class.getName()).log(Level.WARNING, "deleteUserFromMySql failed for " + username, ex);
        }
    }

    /**
     * One-off synchronisation step on startup: mirror any local SQLite users to MySQL
     * so both databases contain the same set of user accounts.
     */
    private void synchroniseUsersWithMySql() throws ClassNotFoundException {
        ObservableList<User> users = getDataFromTable();
        for (User u : users) {
            try {
                String role = u.getRole();
                if (role == null || role.isBlank()) role = ROLE_STANDARD;
                syncUserToMySql(u.getUser(), u.getPass(), role);
            } catch (Exception ex) {
                Logger.getLogger(DB.class.getName()).log(Level.WARNING, "Failed to sync user to MySQL: " + u.getUser(), ex);
            }
        }
    }
}
