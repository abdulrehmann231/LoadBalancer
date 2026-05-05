package com.mycompany.javafxapplication1;

import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Terminal tab: command input and output; whoami, ls, mkdir, tree, ps, nano.
 * Uses same backend as Files tab.
 */
public class TerminalTabController {

    @FXML
    private TextArea outputArea;
    @FXML
    private TextField commandInput;

    private String currentPath = "/";
    private final BackendClient backend = new BackendClient(
        System.getenv("BACKEND_BASE_URL") != null && !System.getenv("BACKEND_BASE_URL").isBlank()
            ? System.getenv("BACKEND_BASE_URL")
            : "http://loadbalancer:8080"
    );

    @FXML
    public void initialize() {
        System.out.println("[TERM] TerminalTabController.initialize called, currentPath=" + currentPath);
        append("Terminal ready. Commands: whoami, cd, ls, mkdir <name>, tree, ps, nano <path> , mv <source> <dest>, cp <source> <dest>\n");
    }

    private String resolvePath(String p) {
        if (p.startsWith("/")) return p;
        return currentPath.endsWith("/") ? currentPath + p : currentPath + "/" + p;
    }

    @FXML
    private void runCommand() {
        String line = commandInput.getText();
        System.out.println("[TERM] runCommand invoked, raw line='" + line + "'");
        if (line == null) line = "";
        line = line.trim();
        commandInput.clear();
        if (line.isEmpty()) return;
        append("$ " + line + "\n");
        runCommandAsync(line);
    }

    @FXML
    private void clearOutput() {
        outputArea.clear();
    }

    private void append(String text) {
        outputArea.appendText(text);
    }

    private void runCommandAsync(String line) {
        System.out.println("[TERM] runCommandAsync starting for line='" + line + "'");
        Thread t = new Thread(() -> {
            try {
                String out = execute(line);
                Platform.runLater(() -> append(out + "\n"));
                String user = SessionManager.getCurrentUser();
                LogsTabController.addEntry(user != null ? user : "system", "Terminal: " + line.split("\\s+", 2)[0], line);
            } catch (Exception e) {
                System.out.println("[TERM] ERROR executing command '" + line + "': " + e.getClass().getSimpleName() + " " + e.getMessage());
                Platform.runLater(() -> append("Error: " + e.getMessage() + "\n"));
                LogsTabController.addEntry(SessionManager.getCurrentUser(), "Terminal error", line + " -> " + e.getMessage());
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private String execute(String line) throws Exception {
        String[] parts = line.split("\\s+", 2);
        String cmd = parts.length > 0 ? parts[0].toLowerCase() : "";
        String args = parts.length > 1 ? parts[1].trim() : "";

        switch (cmd) {
            case "whoami":
                String user = SessionManager.getCurrentUser();
                return user != null ? user : "(not logged in)";
            case "ls":
                List<BackendClient.FileEntry> list = backend.listFiles(currentPath);
                StringBuilder sb = new StringBuilder();
                for (BackendClient.FileEntry e : list) {
                    sb.append(e.name).append(e.type.equals("dir") ? "/" : "").append("\n");
                }
                return sb.length() > 0 ? sb.toString().trim() : "(empty)";
            case "mkdir":
                if (args.isEmpty()) return "Usage: mkdir <name>";
                String path = currentPath.endsWith("/") ? currentPath + args : currentPath + "/" + args;
                backend.createFolder(path);
                FilesTabController.refreshFromExternal(path);
                return "Created " + path;
            case "tree":
                return tree(currentPath, "");
            case "ps":
                return "PID 1: java (GUI)\nPID 2: loadbalancer\nPID 3: storage";
            case "nano":
            case "edit":
                if (args.isEmpty()) return "Usage: nano <path>";
                String filePath = args.startsWith("/") ? args : (currentPath.endsWith("/") ? currentPath + args : currentPath + "/" + args);
                byte[] content = backend.getFileContent(filePath);
                String text = new String(content != null ? content : new byte[0], StandardCharsets.UTF_8);
                Platform.runLater(() -> {
                    javafx.scene.control.TextArea area = new javafx.scene.control.TextArea(text);
                    area.setPrefRowCount(15);
                    javafx.scene.control.Dialog<String> d = new javafx.scene.control.Dialog<>();
                    d.setTitle("nano: " + filePath);
                    d.getDialogPane().setContent(area);
                    d.getDialogPane().getButtonTypes().addAll(javafx.scene.control.ButtonType.OK, javafx.scene.control.ButtonType.CANCEL);
                    d.setResultConverter(btn -> btn == javafx.scene.control.ButtonType.OK ? area.getText() : null);
                    d.showAndWait().ifPresent(newText -> {
                        new Thread(() -> {
                            try {
                                backend.saveFileContent(filePath, newText.getBytes(StandardCharsets.UTF_8));
                                Platform.runLater(() -> append("Saved " + filePath + "\n"));
                            } catch (Exception ex) {
                                Platform.runLater(() -> append("Save error: " + ex.getMessage() + "\n"));
                            }
                        }).start();
                    });
                });
                return "Opening " + filePath + " (edit in dialog)";
            case "cd":
                if (args.isEmpty()) return currentPath;
                String newPath;
                if (args.equals("..")) {
                    int i = currentPath.lastIndexOf('/', currentPath.length() - 2);
                    newPath = i >= 0 ? currentPath.substring(0, i + 1) : "/";
                } else {
                    newPath = args.startsWith("/") ? args
                        : (currentPath.endsWith("/") ? currentPath + args : currentPath + "/" + args);
                    if (!newPath.endsWith("/")) newPath += "/";
                }
                // Verify that the target directory exists and is listable.
                try {
                    backend.listFiles(newPath);
                } catch (Exception ex) {
                    return "cd: no such directory: " + args;
                }
                currentPath = newPath;
                return "cd " + currentPath;
            case "mv":
                if (args.isEmpty()) return "Usage: mv <source> <dest>";
                String[] mvParts = args.split("\\s+", 2);
                if (mvParts.length < 2) return "Usage: mv <source> <dest>";
                String mvFrom = resolvePath(mvParts[0].trim());
                String mvDestRaw = mvParts[1].trim();
                String mvTo = resolvePath(mvDestRaw);
                // If destination is an existing directory, move into it with same filename.
                try {
                    String dirPath = mvTo.endsWith("/") ? mvTo : mvTo + "/";
                    backend.listFiles(dirPath); // succeeds only if directory exists
                    String base = mvFrom.substring(mvFrom.lastIndexOf('/') + 1);
                    mvTo = dirPath + base;
                } catch (Exception ignored) {
                    // Not a directory or not accessible; treat mvTo as final path.
                }
                try {
                    backend.moveFile(mvFrom, mvTo);
                    FilesTabController.refreshFromExternal(currentPath);
                    return "Moved " + mvFrom + " to " + mvTo;
                } catch (Exception ex) {
                    return "Move failed: " + ex.getMessage();
                }
            case "cp":
                if (args.isEmpty()) return "Usage: cp <source> <dest>";
                String[] cpParts = args.split("\\s+", 2);
                if (cpParts.length < 2) return "Usage: cp <source> <dest>";
                String cpFrom = resolvePath(cpParts[0].trim());
                String cpDestRaw = cpParts[1].trim();
                String cpTo = resolvePath(cpDestRaw);
                // If destination is an existing directory, copy into it with same filename.
                try {
                    String dirPath = cpTo.endsWith("/") ? cpTo : cpTo + "/";
                    backend.listFiles(dirPath); // succeeds only if directory exists
                    String base = cpFrom.substring(cpFrom.lastIndexOf('/') + 1);
                    cpTo = dirPath + base;
                } catch (Exception ignored) {
                    // Not a directory; leave cpTo as-is.
                }
                try {
                    backend.copyFile(cpFrom, cpTo);
                    FilesTabController.refreshFromExternal(currentPath);
                    return "Copied " + cpFrom + " to " + cpTo;
                } catch (Exception ex) {
                    return "Copy failed: " + ex.getMessage();
                }
            default:
                return "Unknown command: " + cmd + ". Use whoami, ls, mkdir, tree, ps, nano, cd, mv, cp.";
        }
    }

    private String tree(String path, String prefix) throws Exception {
        List<BackendClient.FileEntry> list = backend.listFiles(path);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            BackendClient.FileEntry e = list.get(i);
            boolean last = i == list.size() - 1;
            String branch = last ? "└── " : "├── ";
            sb.append(prefix).append(branch).append(e.name);
            if (e.type.equals("dir")) {
                sb.append("/\n");
                String subPath = path.endsWith("/") ? path + e.name : path + "/" + e.name;
                sb.append(tree(subPath, prefix + (last ? "    " : "│   ")));
            } else {
                sb.append("\n");
            }
        }
        return sb.toString();
    }
}
