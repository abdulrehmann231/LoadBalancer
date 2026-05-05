package com.mycompany.javafxapplication1;

/**
 * Session manager for the JavaFX client.
 * Tracks the currently logged-in username and role both in memory (for fast access)
 * and in SQLite (for persistence across app restarts, as per requirement #12).
 */
public class SessionManager {

    private static String currentUser;
    private static String currentRole;

    /**
     * Log in a user and persist the session to SQLite.
     */
    public static void login(String username, String role) {
        currentUser = username;
        currentRole = role;
        
        // Persist session to SQLite (requirement #12: store session data in local SQLite)
        try {
            DB db = new DB();
            db.saveSession(username, role);
        } catch (Exception ex) {
            // Log but don't fail login if persistence has issues
            java.util.logging.Logger.getLogger(SessionManager.class.getName())
                .log(java.util.logging.Level.WARNING, "Failed to persist session to SQLite", ex);
        }
    }

    /**
     * Log out the current user and clear the persisted session from SQLite.
     */
    public static void logout() {
        // Clear persisted session from SQLite
        try {
            DB db = new DB();
            db.deleteSession();
        } catch (Exception ex) {
            // Log but continue with logout even if SQLite deletion fails
            java.util.logging.Logger.getLogger(SessionManager.class.getName())
                .log(java.util.logging.Level.WARNING, "Failed to delete session from SQLite", ex);
        }
        
        currentUser = null;
        currentRole = null;
    }

    /**
     * Restore session from SQLite on app startup.
     * Returns true if a session was restored, false otherwise.
     */
    public static boolean restoreSession() {
        try {
            DB db = new DB();
            String[] session = db.loadSession();
            System.out.println("SessionManager.restoreSession() - Loaded session from DB: " + (session != null ? "found" : "null"));
            if (session != null && session.length == 2) {
                currentUser = session[0];
                currentRole = session[1];
                System.out.println("SessionManager.restoreSession() - Restored user: " + currentUser + ", role: " + currentRole);
                return true;
            } else {
                System.out.println("SessionManager.restoreSession() - No valid session found (session is null or invalid)");
            }
        } catch (Exception ex) {
            System.out.println("SessionManager.restoreSession() - Exception: " + ex.getMessage());
            java.util.logging.Logger.getLogger(SessionManager.class.getName())
                .log(java.util.logging.Level.WARNING, "Failed to restore session from SQLite", ex);
        }
        return false;
    }

    public static String getCurrentUser() {
        return currentUser;
    }

    public static String getCurrentRole() {
        return currentRole;
    }

    public static boolean isLoggedIn() {
        return currentUser != null;
    }

    public static boolean isAdmin() {
        return "ADMIN".equalsIgnoreCase(currentRole);
    }
}

