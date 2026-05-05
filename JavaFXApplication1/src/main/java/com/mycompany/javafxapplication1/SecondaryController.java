package com.mycompany.javafxapplication1;

import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import javafx.application.Platform;
import javafx.collections.ObservableList;
import javafx.event.ActionEvent;
import javafx.fxml.FXML;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Alert.AlertType;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.control.cell.PropertyValueFactory;
import javafx.scene.layout.GridPane;
import javafx.stage.Stage;



public class SecondaryController {
    
    @FXML
    private TextField userTextField;
    
    @FXML
    private TableView dataTableView;

    @FXML
    private Button secondaryButton;
    
    @FXML
    private Button refreshBtn;
    
    @FXML
    private TextField customTextField;

    @FXML
    private Label roleLabel;

    @FXML
    private Label backendStatusLabel;

    @FXML
    private Button promoteBtn;

    @FXML
    private Button deleteUserBtn;

    @FXML
    private Button createUserBtn;

    @FXML
    private Button updateUserBtn;

    private final BackendClient backendClient = new BackendClient(
        System.getenv("BACKEND_BASE_URL") != null && !System.getenv("BACKEND_BASE_URL").isBlank()
            ? System.getenv("BACKEND_BASE_URL")
            : "http://loadbalancer:8080"
    );
    
    @FXML
    private void RefreshBtnHandler(ActionEvent event){
        Stage primaryStage = (Stage) customTextField.getScene().getWindow();
        customTextField.setText((String)primaryStage.getUserData());
    }

    @FXML
    private void checkBackendHandler(ActionEvent event) {
        if (backendStatusLabel != null) {
            backendStatusLabel.setText("Backend: checking...");
        }

        Thread t = new Thread(() -> {
            try {
                String resp = backendClient.getHealth();
                Platform.runLater(() -> {
                    if (backendStatusLabel != null) {
                        backendStatusLabel.setText("Backend: " + resp.trim());
                    }
                });
            } catch (Exception ex) {
                Platform.runLater(() -> {
                    if (backendStatusLabel != null) {
                        backendStatusLabel.setText("Backend: ERROR (" + ex.getClass().getSimpleName() + ")");
                    }
                });
            }
        });
        t.setDaemon(true);
        t.start();
    }
        
    @FXML
    private void switchToPrimary(){
        // Clear the session when logging out
        SessionManager.logout();
        
        Stage secondaryStage = new Stage();
        Stage primaryStage = (Stage) secondaryButton.getScene().getWindow();
        try {
            FXMLLoader loader = new FXMLLoader();
            loader.setLocation(getClass().getResource("primary.fxml"));
            Parent root = loader.load();
            Scene scene = new Scene(root, 640, 480);
            secondaryStage.setScene(scene);
            secondaryStage.setTitle("Login");
            secondaryStage.show();
            primaryStage.close();

        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public void initialise(String[] credentials) {
        userTextField.setText(credentials[0]);
        DB myObj = new DB();
        ObservableList<User> data;
        try {
            // Populate table with all users.
            data = myObj.getDataFromTable();
            TableColumn user = new TableColumn("User");
            user.setCellValueFactory(
                new PropertyValueFactory<>("user"));

            TableColumn pass = new TableColumn("Pass");
            pass.setCellValueFactory(
                new PropertyValueFactory<>("pass"));

            TableColumn roleCol = new TableColumn("Role");
            roleCol.setCellValueFactory(
                new PropertyValueFactory<>("role"));

            dataTableView.setItems(data);
            dataTableView.getColumns().addAll(user, pass, roleCol);

            // Use the session to determine the current user's role and update the UI.
            String currentRole = SessionManager.getCurrentRole();
            if (roleLabel != null) {
                roleLabel.setText("Role: " + (currentRole == null || currentRole.isBlank() ? "(unknown)" : currentRole));
            }

            boolean isAdmin = SessionManager.isAdmin();
            if (createUserBtn != null) {
                createUserBtn.setDisable(!isAdmin);
            }
            if (promoteBtn != null) {
                promoteBtn.setDisable(!isAdmin);
            }
            if (deleteUserBtn != null) {
                deleteUserBtn.setDisable(!isAdmin);
            }
        } catch (ClassNotFoundException ex) {
            Logger.getLogger(SecondaryController.class.getName()).log(Level.SEVERE, null, ex);
        }
    }

    @FXML
    private void promoteSelectedUser(ActionEvent event) {
        if (!SessionManager.isAdmin()) {
            return;
        }
        User selected = (User) dataTableView.getSelectionModel().getSelectedItem();
        if (selected == null) {
            showAlert(AlertType.WARNING, "No Selection", "Please select a user to promote.");
            return;
        }
        String targetUser = selected.getUser();
        try {
            DB myObj = new DB();
            myObj.promoteToAdmin(targetUser);
            refreshUsersTable();
            // Refresh role display if current user was just promoted.
            if (SessionManager.getCurrentUser() != null &&
                SessionManager.getCurrentUser().equals(targetUser)) {
                SessionManager.login(targetUser, "ADMIN");
                if (roleLabel != null) {
                    roleLabel.setText("Role: ADMIN");
                }
            }
            showAlert(AlertType.INFORMATION, "Success", "User '" + targetUser + "' has been promoted to ADMIN.");
            LogsTabController.addEntry(SessionManager.getCurrentUser(), "Promote to Admin", targetUser);
        } catch (Exception ex) {
            Logger.getLogger(SecondaryController.class.getName()).log(Level.SEVERE, null, ex);
            showAlert(AlertType.ERROR, "Error", "Failed to promote user: " + ex.getMessage());
        }
    }

    @FXML
    private void deleteSelectedUser(ActionEvent event) {
        if (!SessionManager.isAdmin()) {
            return;
        }
        User selected = (User) dataTableView.getSelectionModel().getSelectedItem();
        if (selected == null) {
            showAlert(AlertType.WARNING, "No Selection", "Please select a user to delete.");
            return;
        }
        String targetUser = selected.getUser();
        String currentUser = SessionManager.getCurrentUser();
        
        try {
            DB myObj = new DB();
            myObj.deleteUser(targetUser, currentUser);
            refreshUsersTable();
            showAlert(AlertType.INFORMATION, "Success", "User '" + targetUser + "' has been deleted.");
            LogsTabController.addEntry(SessionManager.getCurrentUser(), "Delete user", targetUser);
        } catch (IllegalArgumentException ex) {
            showAlert(AlertType.ERROR, "Cannot Delete", ex.getMessage());
        } catch (Exception ex) {
            Logger.getLogger(SecondaryController.class.getName()).log(Level.SEVERE, null, ex);
            showAlert(AlertType.ERROR, "Error", "Failed to delete user: " + ex.getMessage());
        }
    }

    /**
     * Update the password for the selected user. Standard users can update only their own
     * account; admins can update any selected user.
     */
    @FXML
    private void updateSelectedUser(ActionEvent event) {
        User selected = (User) dataTableView.getSelectionModel().getSelectedItem();
        if (selected == null) {
            showAlert(AlertType.WARNING, "No Selection", "Please select a user to update.");
            return;
        }
        String targetUser = selected.getUser();
        String currentUser = SessionManager.getCurrentUser();
        boolean isAdmin = SessionManager.isAdmin();

        if (!isAdmin && (currentUser == null || !currentUser.equals(targetUser))) {
            showAlert(AlertType.ERROR, "Not Allowed", "You can only update your own account.");
            return;
        }

        // Dialog to capture new password (with confirmation)
        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.setTitle("Update User Password");
        dialog.setHeaderText("Update password for '" + targetUser + "'");

        PasswordField newPasswordField = new PasswordField();
        newPasswordField.setPromptText("New password");
        PasswordField confirmPasswordField = new PasswordField();
        confirmPasswordField.setPromptText("Confirm new password");

        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(10);
        grid.add(new Label("New password:"), 0, 0);
        grid.add(newPasswordField, 1, 0);
        grid.add(new Label("Confirm password:"), 0, 1);
        grid.add(confirmPasswordField, 1, 1);

        dialog.getDialogPane().setContent(grid);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);

        Optional<ButtonType> result = dialog.showAndWait();
        if (result.isEmpty() || result.get() != ButtonType.OK) {
            return;
        }

        String newPassword = newPasswordField.getText();
        String confirmPassword = confirmPasswordField.getText();
        if (newPassword == null || newPassword.isBlank() || confirmPassword == null || confirmPassword.isBlank()) {
            showAlert(AlertType.ERROR, "Invalid Input", "Password fields cannot be empty.");
            return;
        }
        if (!newPassword.equals(confirmPassword)) {
            showAlert(AlertType.ERROR, "Password Mismatch", "New password and confirmation do not match.");
            return;
        }

        try {
            DB myObj = new DB();
            myObj.updateUserPassword(targetUser, newPassword);
            refreshUsersTable();
            showAlert(AlertType.INFORMATION, "Success", "Password updated for user '" + targetUser + "'.");
            LogsTabController.addEntry(SessionManager.getCurrentUser(), "Update user password", targetUser);
        } catch (Exception ex) {
            Logger.getLogger(SecondaryController.class.getName()).log(Level.SEVERE, null, ex);
            showAlert(AlertType.ERROR, "Error", "Failed to update user password: " + ex.getMessage());
        }
    }

    @FXML
    private void createUser(ActionEvent event) {
        if (!SessionManager.isAdmin()) {
            return;
        }

        // Create a custom dialog for user creation
        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.setTitle("Create New User");
        dialog.setHeaderText("Enter user details");

        // Create form fields
        TextField usernameField = new TextField();
        usernameField.setPromptText("Username");
        PasswordField passwordField = new PasswordField();
        passwordField.setPromptText("Password");

        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(10);
        grid.add(new Label("Username:"), 0, 0);
        grid.add(usernameField, 1, 0);
        grid.add(new Label("Password:"), 0, 1);
        grid.add(passwordField, 1, 1);

        dialog.getDialogPane().setContent(grid);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);

        Optional<ButtonType> result = dialog.showAndWait();
        if (result.isPresent() && result.get() == ButtonType.OK) {
            String username = usernameField.getText().trim();
            String password = passwordField.getText();

            if (username.isEmpty() || password.isEmpty()) {
                showAlert(AlertType.ERROR, "Invalid Input", "Username and password cannot be empty.");
                return;
            }

            try {
                DB myObj = new DB();
                if (myObj.userExists(username)) {
                    showAlert(AlertType.ERROR, "User Exists", "A user with that username already exists.");
                    return;
                }
                myObj.addDataToDB(username, password);
                refreshUsersTable();
                showAlert(AlertType.INFORMATION, "Success", "User '" + username + "' has been created.");
                LogsTabController.addEntry(SessionManager.getCurrentUser(), "Create user", username);
            } catch (Exception ex) {
                Logger.getLogger(SecondaryController.class.getName()).log(Level.SEVERE, null, ex);
                showAlert(AlertType.ERROR, "Error", "Failed to create user: " + ex.getMessage());
            }
        }
    }

    private void refreshUsersTable() {
        try {
            DB myObj = new DB();
            ObservableList<User> data = myObj.getDataFromTable();
            dataTableView.setItems(data);
        } catch (ClassNotFoundException ex) {
            Logger.getLogger(SecondaryController.class.getName()).log(Level.SEVERE, null, ex);
        }
    }

    private void showAlert(AlertType type, String title, String message) {
        Alert alert = new Alert(type);
        alert.setTitle(title);
        alert.setHeaderText(null);
        alert.setContentText(message);
        alert.showAndWait();
    }
}
