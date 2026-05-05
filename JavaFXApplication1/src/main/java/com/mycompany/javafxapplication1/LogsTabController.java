package com.mycompany.javafxapplication1;

import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.fxml.FXML;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Logs tab: table of log entries (timestamp, user, action, details).
 * App events can be appended via LogsTabController.addEntry or a shared log buffer.
 */
public class LogsTabController {

    @FXML
    private TableView<LogEntry> logsTable;
    @FXML
    private TableColumn<LogEntry, String> timeCol;
    @FXML
    private TableColumn<LogEntry, String> userCol;
    @FXML
    private TableColumn<LogEntry, String> actionCol;
    @FXML
    private TableColumn<LogEntry, String> detailsCol;

    private static final ObservableList<LogEntry> entries = FXCollections.observableArrayList();
    private static final DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    @FXML
    public void initialize() {
        timeCol.setCellValueFactory(c -> new javafx.beans.property.SimpleStringProperty(c.getValue().time));
        userCol.setCellValueFactory(c -> new javafx.beans.property.SimpleStringProperty(c.getValue().user));
        actionCol.setCellValueFactory(c -> new javafx.beans.property.SimpleStringProperty(c.getValue().action));
        detailsCol.setCellValueFactory(c -> new javafx.beans.property.SimpleStringProperty(c.getValue().details));
        logsTable.setItems(entries);
        // On startup, load persisted logs from MySQL so the view shows history across restarts.
        try {
            java.util.List<String[]> persisted = DB.fetchLogs();
            for (String[] row : persisted) {
                if (row != null && row.length >= 4) {
                    entries.add(new LogEntry(row[0], row[1], row[2], row[3]));
                }
            }
        } catch (Exception ignored) {
            // If fetching fails, we just start with an empty view for this session.
        }
    }

    /** Add a log entry (call from anywhere). */
    public static void addEntry(String user, String action, String details) {
        String ts = formatter.format(Instant.now());
        String safeUser = user != null ? user : "";
        String safeAction = action != null ? action : "";
        String safeDetails = details != null ? details : "";
        entries.add(0, new LogEntry(ts, safeUser, safeAction, safeDetails));
        // Best-effort: persist to MySQL logs table and local logs.txt
        try {
            DB.appendLog(ts, safeUser, safeAction, safeDetails);
        } catch (Exception ignored) {
            // Persistence failures shouldn't break the UI log view.
        }
    }

    public static final class LogEntry {
        public final String time;
        public final String user;
        public final String action;
        public final String details;

        public LogEntry(String time, String user, String action, String details) {
            this.time = time;
            this.user = user;
            this.action = action;
            this.details = details;
        }
    }
}
