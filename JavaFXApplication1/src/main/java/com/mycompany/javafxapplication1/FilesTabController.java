package com.mycompany.javafxapplication1;

import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.concurrent.Task;
import javafx.fxml.FXML;
import javafx.scene.control.*;
import javafx.stage.FileChooser;
import javafx.stage.DirectoryChooser;
import javafx.stage.Stage;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.ArrayList;

/**
 * Files tab: tree, current folder list, toolbar (new folder/file, upload, delete, edit), per-file progress.
 */
public class FilesTabController {

    private static FilesTabController INSTANCE;
    @FXML
    private Label breadcrumbLabel;
    @FXML
    private TreeView<String> folderTree;
    @FXML
    private TableView<BackendClient.FileEntry> contentsTable;
    @FXML
    private TableColumn<BackendClient.FileEntry, String> nameCol;
    @FXML
    private TableColumn<BackendClient.FileEntry, String> typeCol;
    @FXML
    private TableColumn<BackendClient.FileEntry, Number> sizeCol;
    @FXML
    private Button shareBtn;
    @FXML
    private Button chunkInfoBtn;
    @FXML
    private Button downloadBtn;
    @FXML
    private ListView<String> progressList;
    @FXML
    private Label statusLabel;

    private String currentPath = "/";
    private final BackendClient backend = new BackendClient(
        System.getenv("BACKEND_BASE_URL") != null && !System.getenv("BACKEND_BASE_URL").isBlank()
            ? System.getenv("BACKEND_BASE_URL")
            : "http://loadbalancer:8080"
    );
    private final ObservableList<String> progressItems = FXCollections.observableArrayList();
    // Prevent duplicate concurrent loads per tree path (e.g. root expanded + user click).
    private final java.util.Set<String> treeLoadingPaths = java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    @FXML
    public void initialize() {
        INSTANCE = this;
        progressList.setItems(progressItems);
        nameCol.setCellValueFactory(c -> new javafx.beans.property.SimpleStringProperty(c.getValue().name));
        typeCol.setCellValueFactory(c -> new javafx.beans.property.SimpleStringProperty(c.getValue().type));
        sizeCol.setCellValueFactory(c -> new javafx.beans.property.SimpleLongProperty(c.getValue().size));

        TreeItem<String> root = new TreeItem<>("/");
        root.setExpanded(true);
        folderTree.setRoot(root);
        folderTree.setShowRoot(true);
        root.expandedProperty().addListener((o, was, is) -> { if (is) loadTreeChildren(root); });
        loadTreeChildren(root);
        folderTree.getSelectionModel().selectedItemProperty().addListener((o, old, item) -> {
            if (item != null && item.getValue() != null) {
                currentPath = item.getValue();
                breadcrumbLabel.setText(currentPath);
                // When a folder is selected, also ensure its children are loaded
                // so nested folders appear in the tree UI.
                loadTreeChildren(item);
                item.setExpanded(true);
                refreshContents();
            }
        });

        // Allow multi-select in contents table for multi-file downloads.
        contentsTable.getSelectionModel().setSelectionMode(javafx.scene.control.SelectionMode.MULTIPLE);

        contentsTable.setRowFactory(tv -> {
            TableRow<BackendClient.FileEntry> row = new TableRow<>();
            row.setOnMouseClicked(e -> {
                if (e.getClickCount() == 2 && !row.isEmpty()) {
                    BackendClient.FileEntry entry = row.getItem();
                    String path = currentPath.endsWith("/") ? currentPath + entry.name : currentPath + "/" + entry.name;
                    if ("dir".equals(entry.type)) {
                        currentPath = path;
                        breadcrumbLabel.setText(currentPath);
                        refreshContents();
                    } else {
                        editFile(path);
                    }
                }
            });
            return row;
        });

        refreshContents();
    }
    
    


    private void loadTreeChildren(TreeItem<String> node) {
        if (node == null || node.getValue() == null) return;
        final String listPath = node.getValue();
        if (!treeLoadingPaths.add(listPath)) return; // already loading

        System.out.println("[FILES] tree load start path=" + listPath);
        runAsync("Tree list " + listPath, () -> {
            try {
                List<BackendClient.FileEntry> list = backend.listFiles(listPath);
                Platform.runLater(() -> {
                    try {
                        node.getChildren().clear();
                        int added = 0;
                        for (BackendClient.FileEntry e : list) {
                            if ("dir".equals(e.type)) {
                                String childPath = listPath.endsWith("/") ? listPath + e.name : listPath + "/" + e.name;
                                TreeItem<String> child = new TreeItem<>(childPath);
                                child.expandedProperty().addListener((obs, was, is) -> {
                                    if (is) loadTreeChildren(child);
                                });
                                node.getChildren().add(child);
                                added++;
                            }
                        }
                        System.out.println("[FILES] tree load done path=" + listPath + " dirsAdded=" + added);
                    } finally {
                        treeLoadingPaths.remove(listPath);
                    }
                });
            } catch (IOException | InterruptedException ex) {
                Platform.runLater(() -> {
                    treeLoadingPaths.remove(listPath);
                    setStatus("Error listing " + listPath + ": " + ex.getMessage());
                });
            }
        });
    }

    private void refreshContents() {
        setStatus("Loading...");
        final String listPath = currentPath;
        runAsync("List " + listPath, () -> {
            try {
                List<BackendClient.FileEntry> list = backend.listFiles(listPath);
                String node = backend.getLastStorageNode();
                Platform.runLater(() -> {
                    contentsTable.getItems().clear();
                    contentsTable.getItems().addAll(list);
                    String nodeInfo = node != null ? " | Node: " + node : "";
                    setStatus(listPath + " — " + list.size() + " items" + nodeInfo);
                    // Log all successful directory listings for auditing.
                    LogsTabController.addEntry(
                        SessionManager.getCurrentUser(),
                        "List",
                        listPath + " (" + list.size() + " items" + (node != null ? ", node=" + node : "") + ")"
                    );
                });
            } catch (IOException | InterruptedException ex) {
                Platform.runLater(() -> setStatus("Error listing " + listPath + ": " + ex.getMessage()));
            }
        });
    }

    private void setStatus(String msg) {
        if (statusLabel != null) statusLabel.setText(msg);
    }

    private void addProgress(String msg) {
        Platform.runLater(() -> progressItems.add(msg));
    }

    private void removeProgress(String msg) {
        Platform.runLater(() -> progressItems.remove(msg));
    }

    /** Run a task in background and show progress line until done. */
    private void runAsync(String progressLabel, Runnable runnable) {
        addProgress(progressLabel + "...");
        Task<Void> task = new Task<Void>() {
            @Override
            protected Void call() throws Exception {
                try {
                    runnable.run();
                    return null;
                } finally {
                    removeProgress(progressLabel + "...");
                }
            }
        };
        task.setOnFailed(e -> {
            removeProgress(progressLabel + "...");
            setStatus("Error: " + (task.getException() != null ? task.getException().getMessage() : "unknown"));
        });
        new Thread(task).start();
    }

    @FXML
    private void createFolder() {
        TextInputDialog d = new TextInputDialog();
        d.setTitle("New folder");
        d.setHeaderText("Enter folder name");
        d.setContentText("Name:");
        Optional<String> name = d.showAndWait();
        if (name.isEmpty() || name.get().isBlank()) return;
        String path = currentPath.endsWith("/") ? currentPath + name.get().trim() : currentPath + "/" + name.get().trim();
        addProgress("Create folder " + path);
        Task<Void> t = new Task<Void>() {
            @Override
            protected Void call() throws Exception {
                backend.createFolder(path);
                return null;
            }
        };
        t.setOnSucceeded(e -> {
            removeProgress("Create folder " + path);
            LogsTabController.addEntry(SessionManager.getCurrentUser(), "Create folder", path + (backend.getLastStorageNode() != null ? " (node: " + backend.getLastStorageNode() + ")" : ""));
            refreshContents();
            refreshTree();
        });
        t.setOnFailed(e -> {
            removeProgress("Create folder " + path);
            setStatus("Error: " + t.getException().getMessage());
        });
        new Thread(t).start();
    }

    @FXML
    private void createFile() {
        TextInputDialog d = new TextInputDialog();
        d.setTitle("New file");
        d.setHeaderText("Enter file name");
        d.setContentText("Name:");
        Optional<String> name = d.showAndWait();
        if (name.isEmpty() || name.get().isBlank()) return;
        String path = currentPath.endsWith("/") ? currentPath + name.get().trim() : currentPath + "/" + name.get().trim();
        TextArea area = new TextArea();
        area.setPromptText("Content");
        area.setPrefRowCount(10);
        Dialog<String> dialog = new Dialog<>();
        dialog.setTitle("New file content");
        dialog.getDialogPane().setContent(area);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        dialog.setResultConverter(btn -> btn == ButtonType.OK ? area.getText() : null);
        Optional<String> content = dialog.showAndWait();
        if (content.isEmpty()) return;
        byte[] bytes = content.get().getBytes(StandardCharsets.UTF_8);
        String progressPrefix = "Creating file " + path;
        addProgress(progressPrefix + " — 0%");
        BackendClient.ProgressCallback progress = (sent, total) -> {
            if (total <= 0) return;
            int pct = (int) (100 * sent / total);
            Platform.runLater(() -> {
                // Find the matching progress line by prefix and update it.
                String line = progressPrefix + " — " + pct + "% (" + formatBytes(sent) + " / " + formatBytes(total) + ")";
                for (int i = 0; i < progressItems.size(); i++) {
                    String s = progressItems.get(i);
                    if (s != null && s.startsWith(progressPrefix)) {
                        progressItems.set(i, line);
                        break;
                    }
                }
            });
        };
        Task<Void> task = new Task<Void>() {
            @Override
            protected Void call() throws Exception {
                backend.createFile(path, bytes, progress);
                return null;
            }
        };
        task.setOnSucceeded(e -> {
            Platform.runLater(() -> progressItems.removeIf(s -> s != null && s.startsWith(progressPrefix)));
            LogsTabController.addEntry(SessionManager.getCurrentUser(), "Create file", path + (backend.getLastStorageNode() != null ? " (node: " + backend.getLastStorageNode() + ")" : ""));
            refreshContents();
        });
        task.setOnFailed(e -> {
            Platform.runLater(() -> progressItems.removeIf(s -> s != null && s.startsWith(progressPrefix)));
            setStatus("Error: " + task.getException().getMessage());
        });
        new Thread(task).start();
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024 * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.1f GB", bytes / (1024.0 * 1024 * 1024));
    }

    @FXML
    private void uploadFiles() {
        FileChooser fc = new FileChooser();
        List<File> files = fc.showOpenMultipleDialog(progressList.getScene().getWindow());
        if (files == null || files.isEmpty()) return;
        final int total = files.size();
        final int[] done = { 0 };
        for (int i = 0; i < files.size(); i++) {
            File f = files.get(i);
            int idx = i + 1;
            String basePath = currentPath.endsWith("/") ? currentPath : currentPath + "/";
            String path = basePath + f.getName();
            long fileLen = f.length();
            String progressPrefix = "Uploading " + idx + "/" + total + ": " + f.getName();
            addProgress(progressPrefix + " — 0% (0 / " + formatBytes(fileLen) + ")");
            BackendClient.ProgressCallback progress = (bytesSent, totalBytes) -> {
                if (totalBytes <= 0) return;
                int pct = (int) (100 * bytesSent / totalBytes);
                String line = progressPrefix + " — " + pct + "% (" + formatBytes(bytesSent) + " / " + formatBytes(totalBytes) + ")";
                Platform.runLater(() -> {
                    for (int j = 0; j < progressItems.size(); j++) {
                        String s = progressItems.get(j);
                        if (s != null && s.startsWith(progressPrefix)) {
                            progressItems.set(j, line);
                            break;
                        }
                    }
                });
            };
            Task<Void> task = new Task<Void>() {
                @Override
                protected Void call() throws Exception {
                    byte[] bytes = java.nio.file.Files.readAllBytes(f.toPath());
                    backend.saveFileContent(path, bytes, progress);
                    return null;
                }
            };
            task.setOnSucceeded(e -> {
                Platform.runLater(() -> progressItems.removeIf(s -> s != null && s.startsWith(progressPrefix)));
                done[0]++;
                setStatus("Uploaded " + done[0] + " of " + total + " files. " + (total - done[0]) + " remaining.");
                LogsTabController.addEntry(SessionManager.getCurrentUser(), "Upload", path + (backend.getLastStorageNode() != null ? " -> " + backend.getLastStorageNode() : ""));
                refreshContents();
            });
            task.setOnFailed(ev -> {
                Platform.runLater(() -> progressItems.removeIf(s -> s != null && s.startsWith(progressPrefix)));
                setStatus("Upload failed: " + f.getName());
            });
            new Thread(task).start();
        }
        setStatus("Uploading " + total + " file(s) — see byte-level progress below");
    }

    @FXML
    private void downloadSelected() {
        List<BackendClient.FileEntry> selected = contentsTable.getSelectionModel().getSelectedItems();
        if (selected == null || selected.isEmpty()) {
            setStatus("Select at least one file to download.");
            return;
        }
        // Filter to files only
        List<BackendClient.FileEntry> files = new ArrayList<>();
        for (BackendClient.FileEntry e : selected) {
            if ("file".equals(e.type)) files.add(e);
        }
        if (files.isEmpty()) {
            setStatus("Select one or more files (not folders) to download.");
            return;
        }
        DirectoryChooser dc = new DirectoryChooser();
        dc.setTitle("Choose download folder");
        File dir = dc.showDialog(progressList.getScene().getWindow());
        if (dir == null) return;
        final File targetDir = dir;
        final int total = files.size();
        final int[] done = { 0 };
        for (BackendClient.FileEntry e : files) {
            String remotePath = currentPath.endsWith("/") ? currentPath + e.name : currentPath + "/" + e.name;
            String progressPrefix = "Downloading " + e.name;
            addProgress(progressPrefix + " — 0%");
            Task<Void> t = new Task<Void>() {
                @Override
                protected Void call() throws Exception {
                    byte[] data = backend.getFileContent(remotePath);
                    // We do not stream download, so show 100% when finished.
                    Platform.runLater(() -> {
                        String line = progressPrefix + " — 100% (" + formatBytes(data.length) + " / " + formatBytes(data.length) + ")";
                        for (int i = 0; i < progressItems.size(); i++) {
                            String s = progressItems.get(i);
                            if (s != null && s.startsWith(progressPrefix)) {
                                progressItems.set(i, line);
                                break;
                            }
                        }
                    });
                    Path dest = targetDir.toPath().resolve(e.name);
                    Files.write(dest, data);
                    return null;
                }
            };
            t.setOnSucceeded(ev -> {
                Platform.runLater(() -> progressItems.removeIf(s -> s != null && s.startsWith(progressPrefix)));
                done[0]++;
                setStatus("Downloaded " + done[0] + " of " + total + " files.");
                LogsTabController.addEntry(SessionManager.getCurrentUser(), "Download", remotePath + " -> " + targetDir.getAbsolutePath());
            });
            t.setOnFailed(ev -> {
                Platform.runLater(() -> progressItems.removeIf(s -> s != null && s.startsWith(progressPrefix)));
                setStatus("Download failed for " + e.name + ": " + (t.getException() != null ? t.getException().getMessage() : "unknown"));
            });
            new Thread(t).start();
        }
    }

    @FXML
    private void deleteSelected() {
        BackendClient.FileEntry sel = contentsTable.getSelectionModel().getSelectedItem();
        if (sel == null) {
            setStatus("Select a file or folder to delete.");
            return;
        }
        String path = currentPath.endsWith("/") ? currentPath + sel.name : currentPath + "/" + sel.name;
        String progressMsg = "Deleting " + sel.name;
        addProgress(progressMsg + "...");
        Task<Void> task = new Task<Void>() {
            @Override
            protected Void call() throws Exception {
                if ("dir".equals(sel.type)) backend.deleteFolder(path);
                else backend.deleteFile(path);
                return null;
            }
        };
        task.setOnSucceeded(e -> {
            removeProgress(progressMsg + "...");
            LogsTabController.addEntry(SessionManager.getCurrentUser(), "Delete", path + (backend.getLastStorageNode() != null ? " (node: " + backend.getLastStorageNode() + ")" : ""));
            refreshContents();
            refreshTree();
        });
        task.setOnFailed(e -> {
            removeProgress(progressMsg + "...");
            setStatus("Error: " + task.getException().getMessage());
        });
        new Thread(task).start();
    }

    @FXML
    private void editSelected() {
        BackendClient.FileEntry sel = contentsTable.getSelectionModel().getSelectedItem();
        if (sel == null) {
            setStatus("Select a file to edit.");
            return;
        }
        String path = currentPath.endsWith("/") ? currentPath + sel.name : currentPath + "/" + sel.name;
        if ("dir".equals(sel.type)) {
            setStatus("Select a file to edit, not a folder.");
            return;
        }
        editFile(path);
    }

    private void editFile(String path) {
        addProgress("Loading " + path);
        Task<byte[]> load = new Task<byte[]>() {
            @Override
            protected byte[] call() throws Exception {
                return backend.getFileContent(path);
            }
        };
        load.setOnSucceeded(e -> {
            removeProgress("Loading " + path);
            byte[] data = load.getValue();
            String text = new String(data != null ? data : new byte[0], StandardCharsets.UTF_8);
            boolean canWrite = DB.hasWriteAccess(path, SessionManager.getCurrentUser());
            // Log file read/view operation.
            LogsTabController.addEntry(
                SessionManager.getCurrentUser(),
                canWrite ? "Open file (edit)" : "Open file (read-only)",
                path + (backend.getLastStorageNode() != null ? " (node: " + backend.getLastStorageNode() + ")" : "")
            );
            TextArea area = new TextArea(text);
            area.setPrefRowCount(15);
            Dialog<String> dialog = new Dialog<>();
            dialog.setTitle((canWrite ? "Edit: " : "View: ") + path);
            area.setEditable(canWrite);
            dialog.getDialogPane().setContent(area);
            if (canWrite) {
                dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
                dialog.setResultConverter(btn -> btn == ButtonType.OK ? area.getText() : null);
            } else {
                dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
            }
            if (!canWrite) {
                dialog.showAndWait();
                return;
            }
            dialog.showAndWait().ifPresent(newText -> {
                byte[] toSave = newText.getBytes(StandardCharsets.UTF_8);
                String savePrefix = "Saving " + path;
                addProgress(savePrefix + " — 0%");
                BackendClient.ProgressCallback saveProgress = (sent, total) -> {
                    if (total <= 0) return;
                    int pct = (int) (100 * sent / total);
                    Platform.runLater(() -> {
                        String line = savePrefix + " — " + pct + "% (" + formatBytes(sent) + " / " + formatBytes(total) + ")";
                        for (int i = 0; i < progressItems.size(); i++) {
                            String s = progressItems.get(i);
                            if (s != null && s.startsWith(savePrefix)) {
                                progressItems.set(i, line);
                                break;
                            }
                        }
                    });
                };
                Task<Void> save = new Task<Void>() {
                    @Override
                    protected Void call() throws Exception {
                        backend.saveFileContent(path, toSave, saveProgress);
                        return null;
                    }
                };
                save.setOnSucceeded(ev -> {
                    Platform.runLater(() -> progressItems.removeIf(s -> s != null && s.startsWith(savePrefix)));
                    LogsTabController.addEntry(SessionManager.getCurrentUser(), "Edit/Save", path + (backend.getLastStorageNode() != null ? " (node: " + backend.getLastStorageNode() + ")" : ""));
                    refreshContents();
                });
                save.setOnFailed(ev -> {
                    Platform.runLater(() -> progressItems.removeIf(s -> s != null && s.startsWith(savePrefix)));
                    setStatus("Save failed: " + save.getException().getMessage());
                });
                new Thread(save).start();
            });
        });
        load.setOnFailed(e -> {
            removeProgress("Loading " + path);
            setStatus("Load failed: " + load.getException().getMessage());
        });
        new Thread(load).start();
    }

    private void refreshTree() {
        TreeItem<String> root = folderTree.getRoot();
        if (root == null) return;
        root.getChildren().clear();
        loadTreeChildren(root);
    }

    /**
     * Allow other tabs (e.g. Terminal) to tell the Files tab to refresh
     * its tree and current-folder contents after filesystem operations
     * like mkdir, mv, cp. Safe to call from any thread.
     */
    public static void refreshFromExternal(String pathHint) {
        if (INSTANCE == null) return;
        Platform.runLater(() -> {
            try {
                INSTANCE.refreshTree();
                INSTANCE.refreshContents();
            } catch (Exception ignored) {
            }
        });
    }

    @FXML
    private void shareSelected() {
        BackendClient.FileEntry sel = contentsTable.getSelectionModel().getSelectedItem();
        String path = currentPath.endsWith("/") ? currentPath + (sel != null ? sel.name : "") : currentPath + "/" + (sel != null ? sel.name : "");
        if (sel == null) {
            path = currentPath;
            if (!path.endsWith("/")) path += "/";
        }
        javafx.scene.control.ComboBox<String> userCombo = new javafx.scene.control.ComboBox<>();
        userCombo.setPromptText("Select user…");
        try {
            DB db = new DB();
            java.util.Set<String> names = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            for (User u : db.getDataFromTable()) {
                if (u != null && u.getUser() != null && !u.getUser().isBlank()) {
                    names.add(u.getUser());
                }
            }
            userCombo.getItems().addAll(names);
        } catch (Exception e) {
            userCombo.getItems().add("(load users failed)");
        }
        // Keep editable so the admin can still type a username, but with
        // a sorted, de-duplicated dropdown list for easier selection.
        userCombo.setEditable(true);
        userCombo.setVisibleRowCount(8);
        javafx.scene.control.CheckBox readCb = new javafx.scene.control.CheckBox("Read");
        readCb.setSelected(true);
        javafx.scene.control.CheckBox writeCb = new javafx.scene.control.CheckBox("Write");
        javafx.scene.layout.GridPane grid = new javafx.scene.layout.GridPane();
        grid.add(new Label("Path:"), 0, 0);
        grid.add(new Label(path), 1, 0);
        grid.add(new Label("User:"), 0, 1);
        grid.add(userCombo, 1, 1);
        grid.add(readCb, 1, 2);
        grid.add(writeCb, 1, 3);
        javafx.scene.control.Dialog<ButtonType> d = new javafx.scene.control.Dialog<>();
        d.setTitle("Share / Permissions");
        d.getDialogPane().setContent(grid);
        d.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        Optional<ButtonType> result = d.showAndWait();
        if (result.isPresent() && result.get() == ButtonType.OK) {
            String chosenUser = userCombo.getValue();
            if (chosenUser == null || chosenUser.isBlank()) {
                chosenUser = userCombo.getEditor().getText();
            }
            if (chosenUser == null || chosenUser.isBlank()) {
                setStatus("Enter a username.");
                return;
            }
            final String aclPath = path;
            final String aclUser = chosenUser.trim();
            final boolean allowRead = readCb.isSelected();
            final boolean allowWrite = writeCb.isSelected();
            runAsync("Set ACL " + aclPath, () -> {
                try {
                    backend.setAcl(aclPath, aclUser, allowRead, allowWrite);
                    LogsTabController.addEntry(
                        SessionManager.getCurrentUser(),
                        "Share/ACL",
                        aclPath + " -> " + aclUser + " (r=" + allowRead + ",w=" + allowWrite + ")"
                    );
                } catch (IOException | InterruptedException ex) {
                    Platform.runLater(() -> setStatus("Failed to set ACL for " + aclPath + ": " + ex.getMessage()));
                }
            });
        }
    }

    @FXML
    private void showChunkInfo() {
        BackendClient.FileEntry sel = contentsTable.getSelectionModel().getSelectedItem();
        String path;
        if (sel != null) {
            path = currentPath.endsWith("/") ? currentPath + sel.name : currentPath + "/" + sel.name;
            if ("dir".equals(sel.type)) {
                setStatus("Select a file to see chunk info (folders are not chunked per file).");
                return;
            }
        } else {
            path = currentPath;
            if (!path.endsWith("/")) path += "/";
            setStatus("Select a file to see chunk placement per container.");
            return;
        }
        final String infoPath = path;
        runAsync("Chunk info " + infoPath, () -> {
            BackendClient.ChunkInfo info;
            try {
                info = backend.getChunkInfo(infoPath);
            } catch (IOException | InterruptedException ex) {
                Platform.runLater(() -> setStatus("Error fetching chunk info for " + infoPath + ": " + ex.getMessage()));
                return;
            }
            final BackendClient.ChunkInfo finalInfo = info;
            Platform.runLater(() -> {
                removeProgress("Chunk info " + infoPath + "...");
                if (finalInfo == null) {
                    setStatus("Chunk info unavailable for " + infoPath);
                    return;
                }
                if (!finalInfo.chunked) {
                    setStatus(infoPath + " is not stored as chunks (single node).");
                    LogsTabController.addEntry(
                        SessionManager.getCurrentUser(),
                        "Chunk info",
                        infoPath + " is not chunked (single node file)"
                    );
                    return;
                }
                StringBuilder msg = new StringBuilder();
                msg.append(infoPath).append(": ").append(finalInfo.numChunks).append(" chunks, ").append(formatBytes(finalInfo.totalSize));
                msg.append(" | ");
                List<String> parts = new ArrayList<>();
                for (java.util.Map.Entry<String, Integer> e : finalInfo.chunksByNode.entrySet())
                    parts.add(e.getKey() + ": " + e.getValue() + " chunks");
                msg.append(String.join(", ", parts));
                setStatus(msg.toString());
                String dialogMsg = "Path: " + infoPath + "\nChunked: yes\nChunks: " + finalInfo.numChunks + "\nTotal size: " + formatBytes(finalInfo.totalSize) + "\nChunk size: " + finalInfo.chunkSize + " B\n\nPer container:\n";
                for (java.util.Map.Entry<String, Integer> e : finalInfo.chunksByNode.entrySet())
                    dialogMsg += "  " + e.getKey() + ": " + e.getValue() + " chunks\n";
                LogsTabController.addEntry(
                    SessionManager.getCurrentUser(),
                    "Chunk info",
                    infoPath + " -> chunks=" + finalInfo.numChunks + ", total=" + formatBytes(finalInfo.totalSize) + ", perNode=" + finalInfo.chunksByNode
                );
                Alert alert = new Alert(Alert.AlertType.INFORMATION);
                alert.setTitle("Chunk placement");
                alert.setHeaderText("Chunks per storage container");
                alert.setContentText(dialogMsg);
                alert.showAndWait();
            });
        });
    }
}
