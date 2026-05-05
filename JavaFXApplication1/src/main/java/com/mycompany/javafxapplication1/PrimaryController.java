package com.mycompany.javafxapplication1;

import java.io.IOException;
import java.util.Optional;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.event.ActionEvent;
import javafx.fxml.FXMLLoader;
import javafx.scene.Group;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Alert.AlertType;
import javafx.scene.control.ButtonType;
import javafx.stage.Stage;
import javafx.scene.control.PasswordField;
import javafx.scene.control.TextField;
import javafx.scene.paint.Color;
import javafx.application.Platform;

public class PrimaryController {

    @FXML
    private Button registerBtn;

    @FXML
    private TextField userTextField;

    @FXML
    private PasswordField passPasswordField;

    /**
     * Initialize method called by JavaFX after FXML is loaded.
     * Checks for an existing session in SQLite and automatically logs the user in if found.
     */
    @FXML
    public void initialize() {
        // Try to restore session from SQLite (requirement #12: session data stored in SQLite)
        boolean sessionRestored = SessionManager.restoreSession();
        System.out.println("PrimaryController.initialize() - Session restored: " + sessionRestored);
        if (sessionRestored) {
            String username = SessionManager.getCurrentUser();
            String role = SessionManager.getCurrentRole();
            System.out.println("PrimaryController.initialize() - Restored session for user: " + username + ", role: " + role);
            
            // Use Platform.runLater to ensure the scene is fully initialized before navigating
            Platform.runLater(() -> {
                navigateToSecondaryScreen();
            });
        } else {
            System.out.println("PrimaryController.initialize() - No session found in SQLite");
        }
        // If no session found, user stays on login screen (normal behavior)
    }

    /**
     * Navigate to secondary screen (used for session restoration).
     * Tries multiple times if scene is not ready yet.
     */
    private void navigateToSecondaryScreen() {
        try {
            // Get the primary stage from the registerBtn's scene
            if (registerBtn != null && registerBtn.getScene() != null) {
                Stage primaryStage = (Stage) registerBtn.getScene().getWindow();
                if (primaryStage != null) {
                    System.out.println("PrimaryController.navigateToSecondaryScreen() - Navigating to secondary screen");
                    Stage secondaryStage = new Stage();
                    
                    String username = SessionManager.getCurrentUser();
                    String[] credentials = {username, ""}; // Password not needed for restored session
                    
                    FXMLLoader loader = new FXMLLoader();
                    loader.setLocation(getClass().getResource("workspace.fxml"));
                    Parent root = loader.load();
                    Scene scene = new Scene(root, 900, 600);
                    secondaryStage.setScene(scene);
                    WorkspaceController controller = loader.getController();
                    controller.initialise(credentials);
                    secondaryStage.setTitle("Workspace");
                    String msg = "Session restored from SQLite";
                    secondaryStage.setUserData(msg);
                    secondaryStage.show();
                    primaryStage.close();
                    return;
                } else {
                    System.out.println("PrimaryController.navigateToSecondaryScreen() - primaryStage is null");
                }
            } else {
                System.out.println("PrimaryController.navigateToSecondaryScreen() - registerBtn or scene is null, retrying...");
            }
            
            // If scene not ready yet, try again after a short delay
            Platform.runLater(() -> {
                try {
                    java.util.concurrent.TimeUnit.MILLISECONDS.sleep(300);
                    navigateToSecondaryScreen();
                } catch (Exception e) {
                    System.out.println("PrimaryController.navigateToSecondaryScreen() - Error in retry: " + e.getMessage());
                    e.printStackTrace();
                }
            });
        } catch (Exception e) {
            // If auto-login fails, just show login screen normally
            System.out.println("PrimaryController.navigateToSecondaryScreen() - Exception: " + e.getMessage());
            e.printStackTrace();
        }
    }

    @FXML
    private void registerBtnHandler(ActionEvent event) {
        Stage secondaryStage = new Stage();
        Stage primaryStage = (Stage) registerBtn.getScene().getWindow();
        DB myObj = new DB();
        try {
            FXMLLoader loader = new FXMLLoader();
            loader.setLocation(getClass().getResource("register.fxml"));
            Parent root = loader.load();
            Scene scene = new Scene(root, 640, 480);
            secondaryStage.setScene(scene);
            secondaryStage.setTitle("Register a new User");
            secondaryStage.show();
            primaryStage.close();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
    
    private void dialogue(String headerMsg, String contentMsg) {
        Stage secondaryStage = new Stage();
        Group root = new Group();
        Scene scene = new Scene(root, 300, 300, Color.DARKGRAY);

        Alert alert = new Alert(Alert.AlertType.ERROR);
        alert.setTitle("Confirmation Dialog");
        alert.setHeaderText(headerMsg);
        alert.setContentText(contentMsg);

        Optional<ButtonType> result = alert.showAndWait();
    }

    @FXML
    private void switchToSecondary() {
        Stage secondaryStage = new Stage();
        Stage primaryStage = (Stage) registerBtn.getScene().getWindow();
        try {
            DB myObj = new DB();
            String username = userTextField.getText();
            String password = passPasswordField.getText();
            String[] credentials = {username, password};
            if(myObj.validateUser(username, password)){
                // Resolve the user's role and store it in the in-memory session.
                String role = myObj.getUserRole(username);
                if (role == null || role.isBlank()) {
                    role = "STANDARD";
                }
                SessionManager.login(username, role);

                FXMLLoader loader = new FXMLLoader();
                loader.setLocation(getClass().getResource("workspace.fxml"));
                Parent root = loader.load();
                Scene scene = new Scene(root, 900, 600);
                secondaryStage.setScene(scene);
                WorkspaceController controller = loader.getController();
                controller.initialise(credentials);
                secondaryStage.setTitle("Workspace");
                String msg = "some data sent from Primary Controller";
                secondaryStage.setUserData(msg);
                secondaryStage.show();
                primaryStage.close();
            }
            else{
                dialogue("Invalid User Name / Password","Please try again!");
            }

        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
