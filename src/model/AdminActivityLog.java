package model;

import java.time.LocalDateTime;

/**
 * Administrative activity log entry for dashboard display.
 */
public class AdminActivityLog {
    public final LocalDateTime timestamp;
    public final String action;
    public final String target;
    public final String details;
    public final String status;

    public AdminActivityLog(LocalDateTime timestamp, String action, String target, String details, String status) {
        this.timestamp = timestamp;
        this.action = action;
        this.target = target;
        this.details = details;
        this.status = status;
    }
}