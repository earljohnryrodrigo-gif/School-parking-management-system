package model;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

public class ParkingRecord {
    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final String recordId;
    private final String vehicleId;
    private final String reservationId;
    private final String slotNumber;
    private final String visitorId;
    private final String holderId;
    private final String plateNumberSnapshot;
    private final UserType userType;
    private LocalDateTime entryTime;
    private LocalDateTime exitTime;
    private boolean surrenderedVisitorId;

    public ParkingRecord(String recordId, String vehicleId, String slotNumber, String visitorId) {
        this(recordId, visitorId, vehicleId, null, slotNumber, vehicleId, null,
                LocalDateTime.now(), null, false, null);
    }

    public ParkingRecord(String recordId, String userId, String holderId, String vehicleId,
                         String reservationId, String slotNumber, String plateNumberSnapshot,
                         LocalDateTime entryTime, LocalDateTime exitTime,
                         boolean surrenderedVisitorId, UserType userType) {
        this.recordId = recordId;
        this.vehicleId = vehicleId;
        this.reservationId = reservationId;
        this.slotNumber = slotNumber;
        this.visitorId = userId;
        this.holderId = holderId == null ? userId : holderId;
        this.plateNumberSnapshot = plateNumberSnapshot;
        this.userType = userType;
        this.entryTime = entryTime;
        this.exitTime = exitTime;
        this.surrenderedVisitorId = surrenderedVisitorId;
    }

    /** Returns a detached view so callers cannot change stored entry and exit times. */
    public ParkingRecord copy() {
        return new ParkingRecord(recordId, visitorId, holderId, vehicleId, reservationId,
                slotNumber, plateNumberSnapshot, entryTime, exitTime, surrenderedVisitorId, userType);
    }

    public String getRecordId() {
        return recordId;
    }

    public String getVehicleId() {
        return vehicleId;
    }

    public String getReservationId() {
        return reservationId;
    }

    public String getSlotNumber() {
        return slotNumber;
    }

    public String getVisitorId() {
        return visitorId;
    }

    public String getHolderId() {
        return holderId;
    }

    public String getPlateNumberSnapshot() {
        return plateNumberSnapshot;
    }

    public UserType getUserType() {
        return userType;
    }

    public LocalDateTime getEntryTime() {
        return entryTime;
    }

    public String getFormattedEntryTime() {
        return entryTime != null ? entryTime.format(FORMATTER) : "-";
    }

    public LocalDateTime getExitTime() {
        return exitTime;
    }

    public String getFormattedExitTime() {
        return exitTime != null ? exitTime.format(FORMATTER) : "Active";
    }

    public boolean isSurrenderedVisitorId() {
        return surrenderedVisitorId;
    }

    public void recordEntry() {
        this.entryTime = LocalDateTime.now();
        this.exitTime = null;
    }

    public void recordExit() {
        this.exitTime = LocalDateTime.now();
    }

    public void recordExit(LocalDateTime time) {
        this.exitTime = time;
    }

    public void markVisitorIdSurrendered(boolean surrendered) {
        this.surrenderedVisitorId = surrendered;
    }
}
