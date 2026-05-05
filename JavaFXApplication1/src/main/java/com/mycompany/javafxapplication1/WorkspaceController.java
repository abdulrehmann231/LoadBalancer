package com.mycompany.javafxapplication1;

import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

import java.io.IOException;

/**
 * Main workspace after login: header (user, role, backend, Logout) and TabPane (Files, Terminal, Logs, Users).
 */
public class WorkspaceController {

    @FXML
    private Label headerUserLabel;
    @FXML
    private Label headerRoleLabel;
    @FXML
    private Label headerBackendStatusLabel;
    @FXML
    private Button headerCheckBackendBtn;
    @FXML
    private Button headerLogoutBtn;
    @FXML
    private TabPane mainTabPane;

    private String currentUsername;
    private String currentRole;
    private String[] credentials;
    private final BackendClient backendClient = new BackendClient(
        System.getenv("BACKEND_BASE_URL") != null && !System.getenv("BACKEND_BASE_URL").isBlank()
            ? System.getenv("BACKEND_BASE_URL")
            : "http://loadbalancer:8080"
    );

    /**
     * Called after loading workspace.fxml to set user/role and load tab contents (e.g. Users tab).
     */
    public void initialise(String[] credentials) {
        if (credentials == null || credentials.length < 1) return;
        this.credentials = credentials;
        this.currentUsername = credentials[0];
        this.currentRole = SessionManager.getCurrentRole();
        if (this.currentRole == null || this.currentRole.isBlank()) this.currentRole = "STANDARD";

        if (headerUserLabel != null) headerUserLabel.setText("User: " + currentUsername);
        if (headerRoleLabel != null) headerRoleLabel.setText("Role: " + this.currentRole);

        LogsTabController.addEntry(currentUsername, "Login", "Session started");
        System.out.println("[WS] Loading Files tab");
        loadFilesTabContent();
        System.out.println("[WS] Loading Terminal tab");
        loadTerminalTabContent();
        System.out.println("[WS] Loading Logs tab");
        loadLogsTabContent();
        System.out.println("[WS] Loading Metrics tab");
        loadMetricsTabContent();
        System.out.println("[WS] Loading Users tab");
        loadUsersTabContent();
        checkBackendInBackground();
    }

    private void loadFilesTabContent() {
        try {
            System.out.println("[WS] Loading files-tab.fxml for Files tab");
            FXMLLoader loader = new FXMLLoader();
            loader.setLocation(getClass().getResource("files-tab.fxml"));
            Parent root = loader.load();
            mainTabPane.getTabs().get(0).setContent(root);
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    private void loadTerminalTabContent() {
        try {
            System.out.println("[WS] Loading terminal-tab.fxml for Terminal tab");
            FXMLLoader loader = new FXMLLoader();
            loader.setLocation(getClass().getResource("terminal-tab.fxml"));
            Parent root = loader.load();
            System.out.println("[WS] terminal-tab.fxml loaded OK, setting content on Terminal tab");
            mainTabPane.getTabs().get(1).setContent(root);
        } catch (IOException e) {
            System.out.println("[WS] ERROR loading terminal-tab.fxml: " + e.getClass().getSimpleName() + " " + e.getMessage());
            e.printStackTrace();
        }
    }

    private void loadLogsTabContent() {
        try {
            FXMLLoader loader = new FXMLLoader();
            loader.setLocation(getClass().getResource("logs-tab.fxml"));
            Parent root = loader.load();
            mainTabPane.getTabs().get(2).setContent(root);
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    private void loadMetricsTabContent() {
        try {
            FXMLLoader loader = new FXMLLoader();
            loader.setLocation(getClass().getResource("metrics-tab.fxml"));
            Parent root = loader.load();
            mainTabPane.getTabs().get(3).setContent(root);
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    private void loadUsersTabContent() {
        try {
            FXMLLoader loader = new FXMLLoader();
            loader.setLocation(getClass().getResource("secondary.fxml"));
            Parent root = loader.load();
            SecondaryController secondaryController = loader.getController();
            secondaryController.initialise(credentials);

            // Hide Logout in the embedded Users tab (we have Logout in the workspace header)
            Button logoutInTab = (Button) root.lookup("#secondaryButton");
            if (logoutInTab != null) logoutInTab.setVisible(false);

            Tab usersTab = mainTabPane.getTabs().get(4);
            usersTab.setContent(root);
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    private void checkBackendInBackground() {
        if (headerBackendStatusLabel == null) return;
        headerBackendStatusLabel.setText("Backend: checking...");
        Thread t = new Thread(() -> {
            try {
                String health = backendClient.getHealth();
                String metricsSummary = null;
                try {
                    // Fetch simple JSON metrics from the load balancer.
                    java.net.http.HttpClient http = java.net.http.HttpClient.newHttpClient();
                    String metricsBase = System.getenv("BACKEND_BASE_URL") != null && !System.getenv("BACKEND_BASE_URL").isBlank()
                        ? System.getenv("BACKEND_BASE_URL") + "/metrics"
                        : "http://loadbalancer:8080/metrics";
                    java.net.http.HttpRequest.Builder builder = java.net.http.HttpRequest.newBuilder()
                        .uri(java.net.URI.create(metricsBase))
                        .GET()
                        .timeout(java.time.Duration.ofSeconds(5));
                    // Attach user context headers so metrics can be filtered/audited server-side if desired.
                    String user = SessionManager.getCurrentUser();
                    String role = SessionManager.getCurrentRole();
                    if (user != null && !user.isBlank()) builder.header("X-User", user);
                    if (role != null && !role.isBlank()) builder.header("X-Role", role);
                    java.net.http.HttpRequest req = builder.build();
                    java.net.http.HttpResponse<String> resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
                    if (resp.statusCode() == 200) {
                        metricsSummary = resp.body().trim();
                    }
                } catch (Exception ignored) {
                }
                final String finalHealth = health;
                final String finalMetrics = metricsSummary;
                Platform.runLater(() -> {
                    if (headerBackendStatusLabel != null) {
                        if (finalMetrics != null && !finalMetrics.isBlank()) {
                            headerBackendStatusLabel.setText("Backend: " + finalHealth.trim() + " | Metrics: " + finalMetrics);
                        } else {
                            headerBackendStatusLabel.setText("Backend: " + finalHealth.trim());
                        }
                    }
                });
            } catch (Exception ex) {
                Platform.runLater(() -> {
                    if (headerBackendStatusLabel != null) {
                        headerBackendStatusLabel.setText("Backend: ERROR (" + ex.getClass().getSimpleName() + ")");
                    }
                });
            }
        });
        t.setDaemon(true);
        t.start();
    }

    @FXML
    private void checkBackendHandler() {
        checkBackendInBackground();
    }

    @FXML
    private void switchToPrimary() {
        LogsTabController.addEntry(currentUsername, "Logout", "Session ended");
        SessionManager.logout();
        Stage stage = (Stage) (headerLogoutBtn != null ? headerLogoutBtn.getScene().getWindow() : mainTabPane.getScene().getWindow());
        try {
            FXMLLoader loader = new FXMLLoader();
            loader.setLocation(getClass().getResource("primary.fxml"));
            Parent root = loader.load();
            javafx.scene.Scene scene = new javafx.scene.Scene(root, 640, 480);
            Stage loginStage = new Stage();
            loginStage.setScene(scene);
            loginStage.setTitle("Login");
            loginStage.show();
            stage.close();
        } catch (IOException e) {
            e.printStackTrace();
        }
    }
}
