package model;

import security.PasswordHasher;

public class Student {
    private final String studentId;
    private final String name;
    private final String passwordHash;
    private String assignedSlotNumber;
    private final String courseYear;
    private final String userId;
    private final String username;
    private final String fullName;

    public Student(String studentId, String name, String password) {
        this.studentId = studentId;
        this.userId = null;
        this.courseYear = "";
        this.fullName = name;
        this.username = null;
        this.name = name;
        this.passwordHash = PasswordHasher.hash(password);
        this.assignedSlotNumber = null;
    }

    public Student(String studentId, String userId, String courseYear, String fullName, String username, String password) {
        this.studentId = studentId;
        this.userId = userId;
        this.courseYear = courseYear;
        this.fullName = fullName;
        this.username = username;
        this.name = fullName;  // Use fullName as the display name
        this.passwordHash = PasswordHasher.hash(password);
        this.assignedSlotNumber = null;
    }

    // Constructor for read-only DB operations (no password needed)
    public Student(String studentId, String userId, String courseYear, String fullName, String username) {
        this(studentId, userId, courseYear, fullName, username, "");
    }

    public String getStudentId() {
        return studentId;
    }

    public String getName() {
        return name;
    }

    public String getPassword() {
        return passwordHash;
    }

    public String getCourseYear() {
        return courseYear;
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

    public boolean selectSlot(ParkingSlot slot) {
        if (assignedSlotNumber != null || slot == null) {
            return false;
        }
        if (!"Student".equalsIgnoreCase(slot.getZoneType()) || !slot.checkAvailability()) {
            return false;
        }
        slot.updateAvailability(false);
        slot.setAssignedStudentId(studentId);
        this.assignedSlotNumber = slot.getSlotNumber();
        return true;
    }

    public void setAssignedSlotNumber(String assignedSlotNumber) {
        this.assignedSlotNumber = assignedSlotNumber;
    }

    public void clearAssignedSlot() {
        this.assignedSlotNumber = null;
    }
}
