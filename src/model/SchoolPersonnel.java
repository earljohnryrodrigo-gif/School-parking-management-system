package model;

import security.PasswordHasher;

public class SchoolPersonnel {
    private final String personnelId;
    private final String name;
    private final String passwordHash;
    private String assignedSlotNumber;
    private String reservedSlotNumber;
    private final String department;
    private final String userId;
    private final String username;
    private final String fullName;

    public SchoolPersonnel(String personnelId, String name, String password) {
        this.personnelId = personnelId;
        this.userId = null;
        this.department = "";
        this.fullName = name;
        this.username = null;
        this.name = name;
        this.passwordHash = PasswordHasher.hash(password);
        this.assignedSlotNumber = null;
        this.reservedSlotNumber = null;
    }

    public SchoolPersonnel(String personnelId, String userId, String department, String fullName, String username, String password) {
        this.personnelId = personnelId;
        this.userId = userId;
        this.department = department;
        this.fullName = fullName;
        this.username = username;
        this.name = fullName;  // Use fullName as the display name
        this.passwordHash = PasswordHasher.hash(password);
        this.assignedSlotNumber = null;
        this.reservedSlotNumber = null;
    }

    // Constructor for read-only DB operations (no password needed)
    public SchoolPersonnel(String personnelId, String userId, String department, String fullName, String username) {
        this(personnelId, userId, department, fullName, username, "");
    }

    public String getPersonnelId() {
        return personnelId;
    }

    public String getName() {
        return name;
    }

    public String getPassword() {
        return passwordHash;
    }

    public String getDepartment() {
        return department;
    }

    public String getUserId() {
        return userId;
    }

    public String getUsername() {
        return username;
    }

    public String getFullName() {
        return fullName;
    }

    public String viewAssignedSlot() {
        return assignedSlotNumber;
    }

    public void setAssignedSlotNumber(String assignedSlotNumber) {
        this.assignedSlotNumber = assignedSlotNumber;
    }

    public boolean selectSlot(ParkingSlot slot) {
        if (assignedSlotNumber != null || slot == null) {
            return false;
        }
        if (!"School Personnel".equalsIgnoreCase(slot.getZoneType()) || !slot.checkAvailability()) {
            return false;
        }
        slot.updateAvailability(false);
        slot.setAssignedPersonnelId(personnelId);
        this.assignedSlotNumber = slot.getSlotNumber();
        return true;
    }

    public String viewReservedSlot() {
        return reservedSlotNumber;
    }

    public boolean reservedSlot(String slotNumber) {
        if (slotNumber == null || slotNumber.trim().isEmpty()) {
            return false;
        }
        this.reservedSlotNumber = slotNumber.trim();
        return true;
    }

    public void clearReservedSlot() {
        this.reservedSlotNumber = null;
    }
}
