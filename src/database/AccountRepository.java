package database;

import model.Reservation;
import model.ParkingRecord;
import model.ParkingSlot;
import model.CampusMapLayout;
import model.Student;
import model.SchoolPersonnel;
import model.UserType;
import model.Vehicle;
import model.VehicleApplication;
import model.VehicleReminder;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Database operations for account and initial-registration workflows. */
public final class AccountRepository {
    private static final DateTimeFormatter RESERVATION_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private final ParkingStateConnectionProvider parkingStateConnectionProvider;

    public AccountRepository() {
        this(DatabaseConnection::getConnection);
    }

    AccountRepository(ParkingStateConnectionProvider connectionProvider) {
        if (connectionProvider == null)
            throw new IllegalArgumentException("Connection provider is required.");
        this.parkingStateConnectionProvider = connectionProvider;
    }

    public AccountRecord findAccountByUsername(String username) throws SQLException {
        String sql = accountSelect() + " WHERE ua.username = ?";
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, username);
            try (ResultSet results = statement.executeQuery()) {
                return results.next() ? mapAccount(results) : null;
            }
        }
    }

    public List<AccountRecord> findAccounts() throws SQLException {
        String sql = accountSelect() + " ORDER BY ua.registered_at, ua.username";
        List<AccountRecord> accounts = new ArrayList<>();
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet results = statement.executeQuery()) {
            while (results.next())
                accounts.add(mapAccount(results));
        }
        return accounts;
    }

    public String findFullNameByUserId(String userId) throws SQLException {
        if (userId == null || userId.isBlank()) return null;
        String sql = "SELECT full_name FROM user_accounts WHERE user_id = ?";
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, userId);
            try (ResultSet results = statement.executeQuery()) {
                return results.next() ? results.getString("full_name") : null;
            }
        }
    }

    public String findStudentFullNameByNumber(String studentNumber) throws SQLException {
        if (studentNumber == null || studentNumber.isBlank()) return null;
        String sql = "SELECT ua.full_name FROM student_profiles sp "
                + "JOIN user_accounts ua ON ua.user_id = sp.user_id WHERE sp.student_number = ?";
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, studentNumber);
            try (ResultSet results = statement.executeQuery()) {
                return results.next() ? results.getString("full_name") : null;
            }
        }
    }

    public String findPersonnelFullNameByNumber(String personnelNumber) throws SQLException {
        if (personnelNumber == null || personnelNumber.isBlank()) return null;
        String sql = "SELECT ua.full_name FROM personnel_profiles pp "
                + "JOIN user_accounts ua ON ua.user_id = pp.user_id WHERE pp.personnel_number = ?";
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, personnelNumber);
            try (ResultSet results = statement.executeQuery()) {
                return results.next() ? results.getString("full_name") : null;
            }
        }
    }

    public boolean usernameExists(String username) throws SQLException {
        return exists("SELECT 1 FROM user_accounts WHERE username = ?", username);
    }

    public boolean studentNumberExists(String studentNumber) throws SQLException {
        return exists("SELECT 1 FROM student_profiles WHERE student_number = ?", studentNumber);
    }

    public boolean personnelNumberExists(String personnelNumber) throws SQLException {
        return exists("SELECT 1 FROM personnel_profiles WHERE personnel_number = ?", personnelNumber);
    }

    public boolean plateNumberExists(String plateNumber) throws SQLException {
        return exists("SELECT 1 FROM vehicles WHERE plate_number = ?", plateNumber);
    }

    public boolean administratorExists() throws SQLException {
        String sql = "SELECT 1 FROM user_accounts WHERE user_role = 'PARKING_ADMINISTRATOR' LIMIT 1";
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet results = statement.executeQuery()) {
            return results.next();
        }
    }

    public void createStudentRegistration(String userId, String username, String passwordHash,
            String fullName, String studentNumber, String courseYear,
            String vehicleId, String vehicleType, String plateNumber,
            String applicationId) throws SQLException {
        inTransaction(connection -> {
            insertAccount(connection, userId, username, passwordHash, "STUDENT", fullName,
                    "Student ID: " + studentNumber + " | Course & Year: " + courseYear, "PENDING");
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO student_profiles (user_id, student_number, course_year) VALUES (?, ?, ?)")) {
                statement.setString(1, userId);
                statement.setString(2, studentNumber);
                statement.setString(3, courseYear);
                statement.executeUpdate();
            }
            insertInitialVehicle(connection, vehicleId, userId, "Student", vehicleType, plateNumber);
            insertInitialApplication(connection, applicationId, vehicleId, userId,
                    "STUDENT_INITIAL_REGISTRATION", fullName, studentNumber, courseYear,
                    vehicleType, plateNumber);
        });
    }

    public void createVisitorRegistration(String userId, String username, String passwordHash,
            String fullName, String contactInformation) throws SQLException {
        inTransaction(connection -> insertAccount(connection, userId, username, passwordHash,
                "VISITOR", fullName, contactInformation, "APPROVED"));
    }

    public Reservation findActiveVisitorReservation(String requesterId) throws SQLException {
        String sql = "SELECT reservation_id, requester_id, requester_name, requester_role, slot_number, "
                + "start_at, end_at, reservation_status, vehicle_id, plate_number, vehicle_type, "
                + "visit_purpose, requested_date, rejection_reason, arrived_at, departed_at, no_show_at "
                + "FROM reservations WHERE requester_id = ? AND requester_role = 'VISITOR' "
                + "AND reservation_status IN ('PENDING', 'APPROVED', 'ARRIVED') "
                + "ORDER BY requested_date, reservation_id LIMIT 1";
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, requesterId);
            try (ResultSet results = statement.executeQuery()) {
                return results.next() ? mapReservation(results) : null;
            }
        }
    }

    public boolean createVisitorReservationIfNoneActive(String reservationId, String requesterId,
            String requesterName, String plateNumber,
            String vehicleType, String purpose,
            LocalDate requestedDate) throws SQLException {
        boolean[] created = { false };
        inTransaction(connection -> {
            lockVisitorAccount(connection, requesterId);
            if (hasActiveVisitorReservation(connection, requesterId))
                return;

            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO reservations (reservation_id, requester_id, requester_role, requester_name, "
                            + "plate_number, vehicle_type, visit_purpose, requested_date, reservation_status) "
                            + "VALUES (?, ?, 'VISITOR', ?, ?, ?, ?, ?, 'PENDING')")) {
                statement.setString(1, reservationId);
                statement.setString(2, requesterId);
                statement.setString(3, requesterName);
                statement.setString(4, plateNumber);
                statement.setString(5, vehicleType);
                statement.setString(6, purpose);
                statement.setDate(7, Date.valueOf(requestedDate));
                statement.executeUpdate();
            }
            created[0] = true;
        });
        return created[0];
    }

    public boolean updateVisitorReservation(Reservation reservation, String expectedStatus) throws SQLException {
        validateVisitorReservation(reservation);
        String expectedSlotNumber = "PENDING".equals(databaseReservationStatus(expectedStatus))
                ? null
                : reservation.getSlotNumber();
        boolean[] updated = { false };
        inTransaction(connection -> {
            lockVisitorAccount(connection, reservation.getRequesterId());
            updated[0] = updateVisitorReservation(connection, reservation, expectedStatus,
                    expectedSlotNumber);
        });
        return updated[0];
    }

    public boolean updateVisitorReservation(Reservation reservation, ParkingSlot slot) throws SQLException {
        validateVisitorReservation(reservation);
        if (slot == null || !"Visitor".equalsIgnoreCase(slot.getZoneType())
                || !slot.getSlotNumber().equals(reservation.getSlotNumber())) {
            throw new IllegalArgumentException("The assigned Visitor slot must match the reservation.");
        }
        boolean[] updated = { false };
        inTransaction(connection -> {
            lockVisitorAccount(connection, reservation.getRequesterId());
            if (!requireVisitorReservationStatus(connection, reservation, "PENDING"))
                return;
            ensureVisitorSlotExists(connection, slot);
            ensureNoActiveParkingRecord(connection, slot.getSlotNumber());
            ensureNoActiveReservation(connection, slot.getSlotNumber(), reservation.getReservationId());
            updated[0] = updateVisitorReservation(connection, reservation, "Pending", null);
        });
        return updated[0];
    }

    private void validateVisitorReservation(Reservation reservation) {
        if (reservation == null || reservation.getRequesterRole() != UserType.VISITOR) {
            throw new IllegalArgumentException("A Visitor reservation is required.");
        }
    }

    private void ensureVisitorSlotExists(Connection connection, ParkingSlot slot) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO parking_slots (slot_number, slot_type, zone_type, is_active) VALUES (?, ?, ?, TRUE)")) {
            statement.setString(1, slot.getSlotNumber());
            statement.setString(2, slot.getSlotType());
            statement.setString(3, slot.getZoneType());
            statement.executeUpdate();
        } catch (SQLException ex) {
            if (ex.getErrorCode() != 1062)
                throw ex;
        }

        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT slot_type, zone_type, is_active FROM parking_slots WHERE slot_number = ? FOR UPDATE")) {
            statement.setString(1, slot.getSlotNumber());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()
                        || !slot.getSlotType().equalsIgnoreCase(result.getString("slot_type"))
                        || !"Visitor".equalsIgnoreCase(result.getString("zone_type"))
                        || !result.getBoolean("is_active")) {
                    throw new SQLException(
                            "The assigned Visitor slot is missing, inactive, or has conflicting database details.");
                }
            }
        }
    }

    private boolean updateVisitorReservation(Connection connection, Reservation reservation,
            String expectedStatus, String expectedSlotNumber)
            throws SQLException {
        String expectedDatabaseStatus = databaseReservationStatus(expectedStatus);
        String nextDatabaseStatus = databaseReservationStatus(reservation.getStatus());
        if (!isValidVisitorStatusTransition(expectedDatabaseStatus, nextDatabaseStatus)) {
            throw new IllegalArgumentException("The Visitor reservation status transition is not allowed.");
        }
        String slotCondition = expectedSlotNumber == null
                ? "AND slot_number IS NULL "
                : "AND slot_number = ? ";
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE reservations SET reservation_status = ?, slot_number = ?, start_at = ?, end_at = ?, "
                        + "rejection_reason = ?, arrived_at = ?, departed_at = ?, no_show_at = ? "
                        + "WHERE reservation_id = ? AND requester_id = ? AND requester_role = 'VISITOR' "
                        + "AND reservation_status = ? " + slotCondition)) {
            statement.setString(1, databaseReservationStatus(reservation.getStatus()));
            statement.setString(2, reservation.getSlotNumber());
            setTimestamp(statement, 3, reservation.getStartDateTime());
            setTimestamp(statement, 4, reservation.getEndDateTime());
            statement.setString(5, reservation.getRejectionReason());
            setTimestamp(statement, 6, reservation.getArrivedAt());
            setTimestamp(statement, 7, reservation.getDepartedAt());
            setTimestamp(statement, 8, reservation.getNoShowAt());
            statement.setString(9, reservation.getReservationId());
            statement.setString(10, reservation.getRequesterId());
            statement.setString(11, expectedDatabaseStatus);
            if (expectedSlotNumber != null)
                statement.setString(12, expectedSlotNumber);
            return statement.executeUpdate() == 1;
        }
    }

    private boolean isValidVisitorStatusTransition(String expectedStatus, String nextStatus) {
        return switch (expectedStatus) {
            case "PENDING" -> "APPROVED".equals(nextStatus) || "REJECTED".equals(nextStatus);
            case "APPROVED" -> "ARRIVED".equals(nextStatus) || "NO_SHOW".equals(nextStatus);
            case "ARRIVED" -> "DEPARTED".equals(nextStatus);
            default -> false;
        };
    }

    public void createPersonnelReservation(Reservation reservation) throws SQLException {
        validatePersonnelReservation(reservation);
        inTransaction(connection -> {
            lockPersonnelAccount(connection, reservation.getRequesterId());
            lockPersonnelSlot(connection, reservation.getSlotNumber());
            ensureNoActivePersonnelReservation(connection, reservation.getRequesterId(), null);
            ensureNoPersonnelReservationConflict(connection, reservation, null, false);
            ensureNoActiveParkingRecord(connection, reservation.getSlotNumber());
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO reservations (reservation_id, requester_id, requester_role, requester_name, "
                            + "vehicle_id, slot_number, start_at, end_at, reservation_status) "
                            + "VALUES (?, ?, 'SCHOOL_PERSONNEL', ?, ?, ?, ?, ?, 'PENDING')")) {
                statement.setString(1, reservation.getReservationId());
                statement.setString(2, reservation.getRequesterId());
                statement.setString(3, reservation.getRequesterName());
                statement.setString(4, reservation.getVehicleId());
                statement.setString(5, reservation.getSlotNumber());
                setTimestamp(statement, 6, reservation.getStartDateTime());
                setTimestamp(statement, 7, reservation.getEndDateTime());
                statement.executeUpdate();
            }
        });
    }

    public void approvePersonnelReservation(Reservation reservation, String administratorId)
            throws SQLException {
        validatePersonnelReservation(reservation);
        if (administratorId == null || administratorId.isBlank()) {
            throw new IllegalArgumentException("An Administrator account is required to approve a reservation.");
        }
        inTransaction(connection -> {
            lockPersonnelAccount(connection, reservation.getRequesterId());
            lockPersonnelSlot(connection, reservation.getSlotNumber());
            requirePersonnelReservationStatus(connection, reservation, "PENDING");
            ensureNoActiveParkingRecord(connection, reservation.getSlotNumber());
            ensureNoPersonnelReservationConflict(connection, reservation,
                    reservation.getReservationId(), true);
            ensureNoActivePersonnelReservation(connection, reservation.getRequesterId(),
                    reservation.getReservationId());
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE reservations SET reservation_status = 'APPROVED', assigned_by = ? "
                            + "WHERE reservation_id = ? AND requester_id = ? "
                            + "AND requester_role = 'SCHOOL_PERSONNEL' AND reservation_status = 'PENDING'")) {
                statement.setString(1, administratorId);
                statement.setString(2, reservation.getReservationId());
                statement.setString(3, reservation.getRequesterId());
                if (statement.executeUpdate() != 1) {
                    throw new SQLException("The Personnel reservation is no longer pending.");
                }
            }
        });
    }

    public void rejectPersonnelReservation(Reservation reservation) throws SQLException {
        validatePersonnelReservation(reservation);
        if (reservation.getRejectionReason().isBlank()) {
            throw new IllegalArgumentException("A rejection reason is required.");
        }
        inTransaction(connection -> {
            lockPersonnelAccount(connection, reservation.getRequesterId());
            requirePersonnelReservationStatus(connection, reservation, "PENDING");
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE reservations SET reservation_status = 'REJECTED', rejection_reason = ? "
                            + "WHERE reservation_id = ? AND requester_id = ? "
                            + "AND requester_role = 'SCHOOL_PERSONNEL' AND reservation_status = 'PENDING'")) {
                statement.setString(1, reservation.getRejectionReason());
                statement.setString(2, reservation.getReservationId());
                statement.setString(3, reservation.getRequesterId());
                if (statement.executeUpdate() != 1) {
                    throw new SQLException("The Personnel reservation is no longer pending.");
                }
            }
        });
    }

    public void releasePersonnelReservation(String recordId, String slotNumber, String requesterId,
            LocalDateTime exitTime, List<Reservation> endedReservations)
            throws SQLException {
        if (slotNumber == null || requesterId == null || exitTime == null || endedReservations == null) {
            throw new IllegalArgumentException("A slot, requester, exit time, and reservation list are required.");
        }
        inTransaction(connection -> {
            lockPersonnelAccount(connection, requesterId);
            lockPersonnelSlot(connection, slotNumber);
            if (recordId != null) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "UPDATE parking_records SET exit_time = ? WHERE record_id = ? AND slot_number = ? "
                                + "AND user_id = ? AND exit_time IS NULL")) {
                    statement.setTimestamp(1, Timestamp.valueOf(exitTime));
                    statement.setString(2, recordId);
                    statement.setString(3, slotNumber);
                    statement.setString(4, requesterId);
                    if (statement.executeUpdate() != 1) {
                        throw new SQLException("The active parking record was not found for exit.");
                    }
                }
            }
            for (Reservation reservation : endedReservations) {
                validatePersonnelReservation(reservation);
                if (!requesterId.equals(reservation.getRequesterId())
                        || !slotNumber.equalsIgnoreCase(reservation.getSlotNumber())
                        || !("Completed".equalsIgnoreCase(reservation.getStatus())
                                || "Cancelled".equalsIgnoreCase(reservation.getStatus()))) {
                    throw new IllegalArgumentException("The released reservation does not match the Personnel slot.");
                }
                try (PreparedStatement statement = connection.prepareStatement(
                        "UPDATE reservations SET reservation_status = ? WHERE reservation_id = ? "
                                + "AND requester_id = ? AND requester_role = 'SCHOOL_PERSONNEL' "
                                + "AND slot_number = ? AND reservation_status = 'APPROVED'")) {
                    statement.setString(1, databaseReservationStatus(reservation.getStatus()));
                    statement.setString(2, reservation.getReservationId());
                    statement.setString(3, requesterId);
                    statement.setString(4, slotNumber);
                    if (statement.executeUpdate() != 1) {
                        throw new SQLException("The Personnel reservation is no longer approved.");
                    }
                }
            }
        });
    }

    private void validatePersonnelReservation(Reservation reservation) {
        if (reservation == null || reservation.getRequesterRole() != UserType.SCHOOL_PERSONNEL
                || reservation.getReservationId() == null || reservation.getRequesterId() == null
                || reservation.getSlotNumber() == null || reservation.getVehicleId() == null
                || reservation.getStartDateTime() == null || reservation.getEndDateTime() == null) {
            throw new IllegalArgumentException("A complete School Personnel reservation is required.");
        }
    }

    private void lockPersonnelAccount(Connection connection, String requesterId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT user_id FROM user_accounts WHERE user_id = ? "
                        + "AND user_role = 'SCHOOL_PERSONNEL' FOR UPDATE")) {
            statement.setString(1, requesterId);
            try (ResultSet results = statement.executeQuery()) {
                if (!results.next())
                    throw new SQLException("School Personnel account was not found.");
            }
        }
    }

    private void lockPersonnelSlot(Connection connection, String slotNumber) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT zone_type, is_active FROM parking_slots WHERE slot_number = ? FOR UPDATE")) {
            statement.setString(1, slotNumber);
            try (ResultSet results = statement.executeQuery()) {
                if (!results.next() || !"School Personnel".equalsIgnoreCase(results.getString("zone_type"))
                        || !results.getBoolean("is_active")) {
                    throw new SQLException("The School Personnel parking slot does not exist or is inactive.");
                }
            }
        }
    }

    private void requirePersonnelReservationStatus(Connection connection, Reservation reservation,
            String expectedStatus) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT reservation_status, slot_number FROM reservations WHERE reservation_id = ? "
                        + "AND requester_id = ? AND requester_role = 'SCHOOL_PERSONNEL' FOR UPDATE")) {
            statement.setString(1, reservation.getReservationId());
            statement.setString(2, reservation.getRequesterId());
            try (ResultSet results = statement.executeQuery()) {
                if (!results.next() || !expectedStatus.equals(results.getString("reservation_status"))
                        || !reservation.getSlotNumber().equalsIgnoreCase(results.getString("slot_number"))) {
                    throw new SQLException("The Personnel reservation status or assigned slot changed.");
                }
            }
        }
    }

    private void ensureNoActivePersonnelReservation(Connection connection, String requesterId,
            String exceptReservationId) throws SQLException {
        String sql = "SELECT reservation_id FROM reservations WHERE requester_id = ? "
                + "AND requester_role = 'SCHOOL_PERSONNEL' "
                + "AND reservation_status IN ('PENDING', 'APPROVED', 'ARRIVED') "
                + "AND (reservation_status = 'ARRIVED' OR end_at IS NULL "
                + "OR end_at > CURRENT_TIMESTAMP(6))"
                + (exceptReservationId == null ? "" : " AND reservation_id <> ?")
                + " LIMIT 1 FOR UPDATE";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, requesterId);
            if (exceptReservationId != null)
                statement.setString(2, exceptReservationId);
            try (ResultSet results = statement.executeQuery()) {
                if (results.next()) {
                    throw new SQLException("School Personnel can hold only one active reservation at a time.");
                }
            }
        }
    }

    private void ensureNoPersonnelReservationConflict(Connection connection, Reservation reservation,
            String exceptReservationId, boolean approvedOnly)
            throws SQLException {
        String statuses = approvedOnly
                ? "reservation_status IN ('APPROVED', 'ARRIVED')"
                : "reservation_status IN ('PENDING', 'APPROVED', 'ARRIVED')";
        String sql = "SELECT reservation_id FROM reservations WHERE requester_role = 'SCHOOL_PERSONNEL' "
                + "AND " + statuses + " AND start_at < ? AND end_at > ? "
                + "AND (reservation_status = 'ARRIVED' OR end_at IS NULL "
                + "OR end_at > CURRENT_TIMESTAMP(6))"
                + (exceptReservationId == null ? "" : " AND reservation_id <> ?")
                + " AND (requester_id = ? OR slot_number = ?) LIMIT 1 FOR UPDATE";
        LocalDateTime start = LocalDateTime.parse(reservation.getStartDateTime(), RESERVATION_FORMAT);
        LocalDateTime end = LocalDateTime.parse(reservation.getEndDateTime(), RESERVATION_FORMAT);
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setTimestamp(1, Timestamp.valueOf(end));
            statement.setTimestamp(2, Timestamp.valueOf(start));
            int parameter = 3;
            if (exceptReservationId != null)
                statement.setString(parameter++, exceptReservationId);
            statement.setString(parameter++, reservation.getRequesterId());
            statement.setString(parameter, reservation.getSlotNumber());
            try (ResultSet results = statement.executeQuery()) {
                if (results.next())
                    throw new SQLException("A conflicting Personnel reservation already exists.");
            }
        }
    }

    public void createPersonnelAccount(String userId, String username, String passwordHash,
            String fullName, String personnelNumber, String department)
            throws SQLException {
        inTransaction(connection -> {
            insertAccount(connection, userId, username, passwordHash, "SCHOOL_PERSONNEL", fullName,
                    "Personnel ID: " + personnelNumber + " | Department: " + department, "APPROVED");
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO personnel_profiles (user_id, personnel_number, department) VALUES (?, ?, ?)")) {
                statement.setString(1, userId);
                statement.setString(2, personnelNumber);
                statement.setString(3, department);
                statement.executeUpdate();
            }
        });
    }

    public List<VehicleApplication> findPendingInitialRegistrations() throws SQLException {
        String sql = applicationSelect()
                + " JOIN user_accounts ua ON ua.user_id = va.owner_id"
                + " WHERE va.application_type IN ('STUDENT_INITIAL_REGISTRATION', 'PERSONNEL_INITIAL_REGISTRATION')"
                + " AND va.application_status = 'PENDING' AND ua.registration_status = 'PENDING'"
                + " ORDER BY va.submitted_at";
        return findApplications(sql, null);
    }

    public VehicleApplication findInitialRegistrationApplication(String username) throws SQLException {
        String sql = applicationSelect()
                + " JOIN user_accounts ua ON ua.user_id = va.owner_id"
                + " WHERE ua.username = ?"
                + " AND va.application_type IN ('STUDENT_INITIAL_REGISTRATION', 'PERSONNEL_INITIAL_REGISTRATION')"
                + " ORDER BY va.submitted_at DESC LIMIT 1";
        List<VehicleApplication> applications = findApplications(sql, username);
        return applications.isEmpty() ? null : applications.get(0);
    }

    public int countPendingAccountRegistrations() throws SQLException {
        String sql = "SELECT COUNT(*) FROM user_accounts WHERE user_role IN ('STUDENT', 'SCHOOL_PERSONNEL') "
                + "AND registration_status = 'PENDING'";
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet results = statement.executeQuery()) {
            results.next();
            return results.getInt(1);
        }
    }

    public int countNewVisitorRegistrations() throws SQLException {
        String sql = "SELECT COUNT(*) FROM user_accounts WHERE user_role = 'VISITOR' "
                + "AND registered_at >= CURDATE()";
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet results = statement.executeQuery()) {
            results.next();
            return results.getInt(1);
        }
    }

    public String approveInitialRegistration(String username, String administratorId,
            LocalDate approvalDate) throws SQLException {
        return reviewInitialRegistration(username, administratorId, approvalDate, true, "");
    }

    public String rejectInitialRegistration(String username, String administratorId,
            String reason) throws SQLException {
        return reviewInitialRegistration(username, administratorId, LocalDate.now(), false, reason);
    }

    public List<Vehicle> findVehiclesForOwner(String ownerId) throws SQLException {
        String sql = "SELECT vehicle_id, owner_id, plate_number, vehicle_type, sticker_category, "
                + "registration_status, approval_date, expiration_date, rejection_reason, payment_status "
                + "FROM vehicles WHERE owner_id = ? ORDER BY vehicle_id";
        List<Vehicle> vehicles = new ArrayList<>();
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, ownerId);
            try (ResultSet results = statement.executeQuery()) {
                while (results.next())
                    vehicles.add(mapVehicle(results));
            }
        }
        return vehicles;
    }

    public List<Vehicle> findAllVehicles() throws SQLException {
        String sql = "SELECT vehicle_id, owner_id, plate_number, vehicle_type, sticker_category, "
                + "registration_status, approval_date, expiration_date, rejection_reason, payment_status "
                + "FROM vehicles ORDER BY vehicle_id";
        List<Vehicle> vehicles = new ArrayList<>();
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet results = statement.executeQuery()) {
            while (results.next())
                vehicles.add(mapVehicle(results));
        }
        return vehicles;
    }

    public List<VehicleApplication> findApplicationsForOwner(String ownerId) throws SQLException {
        return findApplications(applicationSelect() + " WHERE va.owner_id = ? ORDER BY va.submitted_at", ownerId);
    }

    public List<VehicleApplication> findAllApplications() throws SQLException {
        return findApplications(applicationSelect() + " ORDER BY va.submitted_at", null);
    }

    public String createVehicleRegistration(String vehicleId, String applicationId, String ownerId,
            boolean resubmission,
            String category, String applicantName,
            String identificationNumber, String programOrDepartment,
            String vehicleType, String plateNumber, int expectedFee)
            throws SQLException {
        String[] result = { "OK" };
        try {
            inTransaction(connection -> {
                if (!lockApprovedVehicleOwner(connection, ownerId)) {
                    result[0] = "ACCOUNT_UNAVAILABLE";
                    return;
                }

                String existingStatus = null;
                int fee;
                if (!resubmission) {
                    fee = countOwnerVehicles(connection, ownerId) == 0 ? 0 : 1500;
                } else {
                    try (PreparedStatement vehicle = connection.prepareStatement(
                            "SELECT registration_status FROM vehicles WHERE vehicle_id = ? AND owner_id = ? FOR UPDATE")) {
                        vehicle.setString(1, vehicleId);
                        vehicle.setString(2, ownerId);
                        try (ResultSet rows = vehicle.executeQuery()) {
                            if (!rows.next()) {
                                result[0] = "VEHICLE_NOT_FOUND";
                                return;
                            }
                            existingStatus = rows.getString("registration_status");
                        }
                    }
                    if (!"REJECTED".equalsIgnoreCase(existingStatus)) {
                        result[0] = "VEHICLE_NOT_REJECTED";
                        return;
                    }
                    if (hasPendingApplication(connection, vehicleId)) {
                        result[0] = "APPLICATION_PENDING";
                        return;
                    }
                    fee = countOwnerVehicles(connection, ownerId) == 0 ? 0 : 1500;
                    try (PreparedStatement previous = connection.prepareStatement(
                            "SELECT application_type, fee_amount FROM vehicle_applications "
                                    + "WHERE vehicle_id = ? ORDER BY submitted_at DESC, application_id DESC "
                                    + "LIMIT 1 FOR UPDATE")) {
                        previous.setString(1, vehicleId);
                        try (ResultSet rows = previous.executeQuery()) {
                            if (rows.next() && "REGISTRATION".equals(rows.getString("application_type"))) {
                                fee = rows.getBigDecimal("fee_amount").intValue();
                            }
                        }
                    }
                }
                if (expectedFee != fee) {
                    result[0] = "FEE_CHANGED";
                    return;
                }
                if (plateNumberExistsForOtherVehicle(connection, plateNumber, vehicleId)) {
                    result[0] = "DUPLICATE_PLATE";
                    return;
                }

                if (!resubmission) {
                    try (PreparedStatement vehicle = connection.prepareStatement(
                            "INSERT INTO vehicles (vehicle_id, owner_id, plate_number, vehicle_type, "
                                    + "sticker_category, registration_status, payment_status) "
                                    + "VALUES (?, ?, ?, ?, ?, 'PENDING', ?)")) {
                        vehicle.setString(1, vehicleId);
                        vehicle.setString(2, ownerId);
                        vehicle.setString(3, plateNumber);
                        vehicle.setString(4, vehicleType);
                        vehicle.setString(5, category);
                        vehicle.setString(6, fee == 0 ? "NOT_REQUIRED" : "NOT_SUBMITTED");
                        vehicle.executeUpdate();
                    }
                } else {
                    try (PreparedStatement vehicle = connection.prepareStatement(
                            "UPDATE vehicles SET plate_number = ?, vehicle_type = ?, registration_status = 'PENDING', "
                                    + "approval_date = NULL, expiration_date = NULL, rejection_reason = '', "
                                    + "payment_status = ? WHERE vehicle_id = ? AND owner_id = ? "
                                    + "AND registration_status = 'REJECTED'")) {
                        vehicle.setString(1, plateNumber);
                        vehicle.setString(2, vehicleType);
                        vehicle.setString(3, fee == 0 ? "NOT_REQUIRED" : "NOT_SUBMITTED");
                        vehicle.setString(4, vehicleId);
                        vehicle.setString(5, ownerId);
                        if (vehicle.executeUpdate() != 1) {
                            result[0] = "VEHICLE_NOT_REJECTED";
                            return;
                        }
                    }
                }
                insertVehicleApplication(connection, applicationId, vehicleId, ownerId, "REGISTRATION",
                        fee, applicantName, identificationNumber, programOrDepartment, vehicleType, plateNumber);
            });
        } catch (SQLException ex) {
            if (ex.getErrorCode() == 1062)
                return "DUPLICATE_PLATE";
            throw ex;
        }
        return result[0];
    }

    public String createVehicleRenewal(String applicationId, String vehicleId, String ownerId,
            String applicantName, String identificationNumber,
            String programOrDepartment, String vehicleType,
            String plateNumber, int expectedFee) throws SQLException {
        String[] result = { "OK" };
        try {
            inTransaction(connection -> {
                if (!lockApprovedVehicleOwner(connection, ownerId)) {
                    result[0] = "ACCOUNT_UNAVAILABLE";
                    return;
                }
                String status;
                Date expirationDate;
                try (PreparedStatement vehicle = connection.prepareStatement(
                        "SELECT registration_status, expiration_date FROM vehicles "
                                + "WHERE vehicle_id = ? AND owner_id = ? FOR UPDATE")) {
                    vehicle.setString(1, vehicleId);
                    vehicle.setString(2, ownerId);
                    try (ResultSet rows = vehicle.executeQuery()) {
                        if (!rows.next()) {
                            result[0] = "VEHICLE_NOT_FOUND";
                            return;
                        }
                        status = rows.getString("registration_status");
                        expirationDate = rows.getDate("expiration_date");
                    }
                }
                if (!"APPROVED".equalsIgnoreCase(status) || expirationDate == null) {
                    result[0] = "VEHICLE_NOT_RENEWABLE";
                    return;
                }
                if (hasPendingRenewal(connection, vehicleId)) {
                    result[0] = "APPLICATION_PENDING";
                    return;
                }
                if (plateNumberExistsForOtherVehicle(connection, plateNumber, vehicleId)) {
                    result[0] = "DUPLICATE_PLATE";
                    return;
                }
                int fee = expirationDate.toLocalDate().isBefore(LocalDate.now()) ? 1000 : 0;
                if (expectedFee != fee) {
                    result[0] = "FEE_CHANGED";
                    return;
                }
                insertVehicleApplication(connection, applicationId, vehicleId, ownerId, "RENEWAL",
                        fee, applicantName, identificationNumber, programOrDepartment, vehicleType, plateNumber);
            });
        } catch (SQLException ex) {
            if (ex.getErrorCode() == 1062)
                return "DUPLICATE_PLATE";
            throw ex;
        }
        return result[0];
    }

    public String submitVehiclePayment(String applicationId, String ownerId, String paymentMethod,
            String referenceNumber, byte[] receiptImage) throws SQLException {
        String[] result = { "OK" };
        inTransaction(connection -> {
            String vehicleId;
            String applicationStatus;
            int fee;
            try (PreparedStatement application = connection.prepareStatement(
                    "SELECT vehicle_id FROM vehicle_applications WHERE application_id = ? AND owner_id = ?")) {
                application.setString(1, applicationId);
                application.setString(2, ownerId);
                try (ResultSet rows = application.executeQuery()) {
                    if (!rows.next()) {
                        result[0] = "APPLICATION_NOT_FOUND";
                        return;
                    }
                    vehicleId = rows.getString("vehicle_id");
                }
            }
            try (PreparedStatement vehicle = connection.prepareStatement(
                    "SELECT vehicle_id FROM vehicles WHERE vehicle_id = ? AND owner_id = ? FOR UPDATE")) {
                vehicle.setString(1, vehicleId);
                vehicle.setString(2, ownerId);
                try (ResultSet rows = vehicle.executeQuery()) {
                    if (!rows.next()) {
                        result[0] = "VEHICLE_NOT_FOUND";
                        return;
                    }
                }
            }
            try (PreparedStatement application = connection.prepareStatement(
                    "SELECT application_status, fee_amount FROM vehicle_applications "
                            + "WHERE application_id = ? AND owner_id = ? AND vehicle_id = ? FOR UPDATE")) {
                application.setString(1, applicationId);
                application.setString(2, ownerId);
                application.setString(3, vehicleId);
                try (ResultSet rows = application.executeQuery()) {
                    if (!rows.next()) {
                        result[0] = "APPLICATION_NOT_FOUND";
                        return;
                    }
                    applicationStatus = rows.getString("application_status");
                    fee = rows.getBigDecimal("fee_amount").intValue();
                }
            }
            if (!"PENDING".equalsIgnoreCase(applicationStatus)) {
                result[0] = "APPLICATION_NOT_PENDING";
                return;
            }
            if (fee <= 0) {
                result[0] = "PAYMENT_NOT_REQUIRED";
                return;
            }
            String latestPaymentStatus = null;
            try (PreparedStatement payment = connection.prepareStatement(
                    "SELECT payment_status FROM vehicle_application_payments "
                            + "WHERE application_id = ? ORDER BY payment_id DESC LIMIT 1 FOR UPDATE")) {
                payment.setString(1, applicationId);
                try (ResultSet rows = payment.executeQuery()) {
                    if (rows.next())
                        latestPaymentStatus = rows.getString("payment_status");
                }
            }
            if (latestPaymentStatus != null && !"REJECTED".equalsIgnoreCase(latestPaymentStatus)) {
                result[0] = "PAYMENT_ALREADY_SUBMITTED";
                return;
            }
            try (PreparedStatement payment = connection.prepareStatement(
                    "INSERT INTO vehicle_application_payments (application_id, payment_method, reference_number, "
                            + "receipt_image, payment_status, payment_rejection_reason) "
                            + "VALUES (?, ?, ?, ?, 'PENDING_VERIFICATION', '')")) {
                payment.setString(1, applicationId);
                payment.setString(2, paymentMethod);
                payment.setString(3, referenceNumber);
                payment.setBytes(4, receiptImage);
                payment.executeUpdate();
            }
            try (PreparedStatement vehicle = connection.prepareStatement(
                    "UPDATE vehicles SET payment_status = 'PENDING_VERIFICATION' WHERE vehicle_id = ?")) {
                vehicle.setString(1, vehicleId);
                vehicle.executeUpdate();
            }
        });
        return result[0];
    }

    public String reviewVehiclePayment(String applicationId, String administratorId,
            boolean approve, String reason) throws SQLException {
        String[] result = { "OK" };
        inTransaction(connection -> {
            String vehicleId;
            String applicationStatus;
            try (PreparedStatement application = connection.prepareStatement(
                    "SELECT vehicle_id FROM vehicle_applications WHERE application_id = ?")) {
                application.setString(1, applicationId);
                try (ResultSet rows = application.executeQuery()) {
                    if (!rows.next()) {
                        result[0] = "APPLICATION_NOT_FOUND";
                        return;
                    }
                    vehicleId = rows.getString("vehicle_id");
                }
            }
            try (PreparedStatement vehicle = connection.prepareStatement(
                    "SELECT vehicle_id FROM vehicles WHERE vehicle_id = ? FOR UPDATE")) {
                vehicle.setString(1, vehicleId);
                try (ResultSet rows = vehicle.executeQuery()) {
                    if (!rows.next()) {
                        result[0] = "VEHICLE_NOT_FOUND";
                        return;
                    }
                }
            }
            try (PreparedStatement application = connection.prepareStatement(
                    "SELECT application_status FROM vehicle_applications "
                            + "WHERE application_id = ? AND vehicle_id = ? FOR UPDATE")) {
                application.setString(1, applicationId);
                application.setString(2, vehicleId);
                try (ResultSet rows = application.executeQuery()) {
                    if (!rows.next()) {
                        result[0] = "APPLICATION_NOT_FOUND";
                        return;
                    }
                    applicationStatus = rows.getString("application_status");
                }
            }
            if (!"PENDING".equalsIgnoreCase(applicationStatus)) {
                result[0] = "APPLICATION_NOT_PENDING";
                return;
            }
            long paymentId;
            try (PreparedStatement payment = connection.prepareStatement(
                    "SELECT payment_id, payment_status FROM vehicle_application_payments "
                            + "WHERE application_id = ? ORDER BY payment_id DESC LIMIT 1 FOR UPDATE")) {
                payment.setString(1, applicationId);
                try (ResultSet rows = payment.executeQuery()) {
                    if (!rows.next() || !"PENDING_VERIFICATION".equalsIgnoreCase(rows.getString("payment_status"))) {
                        result[0] = "PAYMENT_NOT_PENDING";
                        return;
                    }
                    paymentId = rows.getLong("payment_id");
                }
            }
            try (PreparedStatement payment = connection.prepareStatement(
                    "UPDATE vehicle_application_payments SET payment_status = ?, payment_rejection_reason = ?, "
                            + "reviewed_at = CURRENT_TIMESTAMP(6), reviewed_by = ? "
                            + "WHERE payment_id = ? AND payment_status = 'PENDING_VERIFICATION'")) {
                payment.setString(1, approve ? "VERIFIED" : "REJECTED");
                payment.setString(2, approve ? "" : reason);
                payment.setString(3, administratorId);
                payment.setLong(4, paymentId);
                if (payment.executeUpdate() != 1) {
                    result[0] = "PAYMENT_NOT_PENDING";
                    return;
                }
            }
            try (PreparedStatement vehicle = connection.prepareStatement(
                    "UPDATE vehicles SET payment_status = ? WHERE vehicle_id = ?")) {
                vehicle.setString(1, approve ? "VERIFIED" : "REJECTED");
                vehicle.setString(2, vehicleId);
                vehicle.executeUpdate();
            }
        });
        return result[0];
    }

    public String reviewVehicleApplication(String applicationId, String administratorId,
            boolean approve, String reason, LocalDate reviewDate)
            throws SQLException {
        String[] result = { "OK" };
        try {
            inTransaction(connection -> {
                String vehicleId;
                String applicationType;
                String status;
                int fee;
                try (PreparedStatement application = connection.prepareStatement(
                        "SELECT vehicle_id FROM vehicle_applications WHERE application_id = ?")) {
                    application.setString(1, applicationId);
                    try (ResultSet rows = application.executeQuery()) {
                        if (!rows.next()) {
                            result[0] = "APPLICATION_NOT_FOUND";
                            return;
                        }
                        vehicleId = rows.getString("vehicle_id");
                    }
                }
                String vehicleStatus;
                try (PreparedStatement vehicle = connection.prepareStatement(
                        "SELECT registration_status FROM vehicles WHERE vehicle_id = ? FOR UPDATE")) {
                    vehicle.setString(1, vehicleId);
                    try (ResultSet rows = vehicle.executeQuery()) {
                        if (!rows.next()) {
                            result[0] = "VEHICLE_NOT_FOUND";
                            return;
                        }
                        vehicleStatus = rows.getString("registration_status");
                    }
                }
                try (PreparedStatement application = connection.prepareStatement(
                        "SELECT application_type, application_status, fee_amount FROM vehicle_applications "
                                + "WHERE application_id = ? AND vehicle_id = ? FOR UPDATE")) {
                    application.setString(1, applicationId);
                    application.setString(2, vehicleId);
                    try (ResultSet rows = application.executeQuery()) {
                        if (!rows.next()) {
                            result[0] = "APPLICATION_NOT_FOUND";
                            return;
                        }
                        applicationType = rows.getString("application_type");
                        status = rows.getString("application_status");
                        fee = rows.getBigDecimal("fee_amount").intValue();
                    }
                }
                if (!"PENDING".equalsIgnoreCase(status)) {
                    result[0] = "APPLICATION_NOT_PENDING";
                    return;
                }
                if (approve && fee > 0) {
                    try (PreparedStatement payment = connection.prepareStatement(
                            "SELECT payment_status FROM vehicle_application_payments "
                                    + "WHERE application_id = ? ORDER BY payment_id DESC LIMIT 1 FOR UPDATE")) {
                        payment.setString(1, applicationId);
                        try (ResultSet rows = payment.executeQuery()) {
                            if (!rows.next() || !"VERIFIED".equalsIgnoreCase(rows.getString("payment_status"))) {
                                result[0] = "PAYMENT_NOT_VERIFIED";
                                return;
                            }
                        }
                    }
                }
                if (approve && "REGISTRATION".equals(applicationType)
                        && !"PENDING".equalsIgnoreCase(vehicleStatus)) {
                    result[0] = "VEHICLE_NOT_PENDING";
                    return;
                }
                if (approve && "RENEWAL".equals(applicationType)
                        && !"APPROVED".equalsIgnoreCase(vehicleStatus)) {
                    result[0] = "VEHICLE_NOT_RENEWABLE";
                    return;
                }
                if (!"REGISTRATION".equals(applicationType) && !"RENEWAL".equals(applicationType)) {
                    result[0] = "APPLICATION_NOT_SUPPORTED";
                    return;
                }
                if (approve) {
                    try (PreparedStatement application = connection.prepareStatement(
                            "UPDATE vehicle_applications SET application_status = 'APPROVED', "
                                    + "rejection_reason = '', reviewed_at = CURRENT_TIMESTAMP(6), reviewed_by = ? "
                                    + "WHERE application_id = ? AND application_status = 'PENDING'")) {
                        application.setString(1, administratorId);
                        application.setString(2, applicationId);
                        if (application.executeUpdate() != 1) {
                            result[0] = "APPLICATION_NOT_PENDING";
                            return;
                        }
                    }
                    try (PreparedStatement application = connection.prepareStatement(
                            "SELECT plate_number, vehicle_type FROM vehicle_applications WHERE application_id = ?")) {
                        application.setString(1, applicationId);
                        try (ResultSet rows = application.executeQuery()) {
                            if (!rows.next())
                                throw new SQLException("Reviewed vehicle application disappeared.");
                            try (PreparedStatement vehicle = connection.prepareStatement(
                                    "UPDATE vehicles SET plate_number = ?, vehicle_type = ?, "
                                            + "registration_status = 'APPROVED', approval_date = ?, expiration_date = ?, "
                                            + "rejection_reason = '', payment_status = ? WHERE vehicle_id = ?")) {
                                vehicle.setString(1, rows.getString("plate_number"));
                                vehicle.setString(2, rows.getString("vehicle_type"));
                                vehicle.setDate(3, Date.valueOf(reviewDate));
                                vehicle.setDate(4, Date.valueOf(reviewDate.plusMonths(5)));
                                vehicle.setString(5, fee == 0 ? "NOT_REQUIRED" : "VERIFIED");
                                vehicle.setString(6, vehicleId);
                                vehicle.executeUpdate();
                            }
                        }
                    }
                } else {
                    try (PreparedStatement application = connection.prepareStatement(
                            "UPDATE vehicle_applications SET application_status = 'REJECTED', "
                                    + "rejection_reason = ?, reviewed_at = CURRENT_TIMESTAMP(6), reviewed_by = ? "
                                    + "WHERE application_id = ? AND application_status = 'PENDING'")) {
                        application.setString(1, reason);
                        application.setString(2, administratorId);
                        application.setString(3, applicationId);
                        if (application.executeUpdate() != 1) {
                            result[0] = "APPLICATION_NOT_PENDING";
                            return;
                        }
                    }
                    if ("REGISTRATION".equals(applicationType)) {
                        try (PreparedStatement vehicle = connection.prepareStatement(
                                "UPDATE vehicles SET registration_status = 'REJECTED', rejection_reason = ? "
                                        + "WHERE vehicle_id = ?")) {
                            vehicle.setString(1, reason);
                            vehicle.setString(2, vehicleId);
                            vehicle.executeUpdate();
                        }
                    }
                }
            });
        } catch (SQLException ex) {
            if (ex.getErrorCode() == 1062)
                return "DUPLICATE_PLATE";
            throw ex;
        }
        return result[0];
    }

    public String updateVehicle(String vehicleId, String plateNumber, String vehicleType,
            LocalDate expirationDate) throws SQLException {
        String[] result = { "OK" };
        try {
            inTransaction(connection -> {
                LocalDate storedExpiration;
                String status;
                try (PreparedStatement vehicle = connection.prepareStatement(
                        "SELECT registration_status, expiration_date FROM vehicles "
                                + "WHERE vehicle_id = ? FOR UPDATE")) {
                    vehicle.setString(1, vehicleId);
                    try (ResultSet rows = vehicle.executeQuery()) {
                        if (!rows.next()) {
                            result[0] = "VEHICLE_NOT_FOUND";
                            return;
                        }
                        status = rows.getString("registration_status");
                        Date date = rows.getDate("expiration_date");
                        storedExpiration = date == null ? null : date.toLocalDate();
                    }
                }
                if (!"APPROVED".equalsIgnoreCase(status) || storedExpiration == null
                        || !storedExpiration.equals(expirationDate)) {
                    result[0] = "VEHICLE_NOT_EDITABLE";
                    return;
                }
                if (hasPendingApplication(connection, vehicleId)) {
                    result[0] = "APPLICATION_PENDING";
                    return;
                }
                if (plateNumberExistsForOtherVehicle(connection, plateNumber, vehicleId)) {
                    result[0] = "DUPLICATE_PLATE";
                    return;
                }
                try (PreparedStatement vehicle = connection.prepareStatement(
                        "UPDATE vehicles SET plate_number = ?, vehicle_type = ? WHERE vehicle_id = ?")) {
                    vehicle.setString(1, plateNumber);
                    vehicle.setString(2, vehicleType);
                    vehicle.setString(3, vehicleId);
                    vehicle.executeUpdate();
                }
            });
        } catch (SQLException ex) {
            if (ex.getErrorCode() == 1062)
                return "DUPLICATE_PLATE";
            throw ex;
        }
        return result[0];
    }

    public String deleteVehicle(String vehicleId) throws SQLException {
        String[] result = { "OK" };
        inTransaction(connection -> {
            try (PreparedStatement vehicle = connection.prepareStatement(
                    "SELECT vehicle_id FROM vehicles WHERE vehicle_id = ? FOR UPDATE")) {
                vehicle.setString(1, vehicleId);
                try (ResultSet rows = vehicle.executeQuery()) {
                    if (!rows.next()) {
                        result[0] = "VEHICLE_NOT_FOUND";
                        return;
                    }
                }
            }
            if (hasVehicleHistory(connection, vehicleId)) {
                result[0] = "VEHICLE_HAS_HISTORY";
                return;
            }
            try (PreparedStatement vehicle = connection.prepareStatement(
                    "DELETE FROM vehicles WHERE vehicle_id = ?")) {
                vehicle.setString(1, vehicleId);
                vehicle.executeUpdate();
            }
        });
        return result[0];
    }

    public int countPendingVehiclePayments() throws SQLException {
        String sql = "SELECT COUNT(*) FROM vehicle_applications va "
                + "JOIN vehicle_application_payments pay ON pay.payment_id = ("
                + "SELECT MAX(p2.payment_id) FROM vehicle_application_payments p2 "
                + "WHERE p2.application_id = va.application_id) "
                + "WHERE va.application_status = 'PENDING' AND pay.payment_status = 'PENDING_VERIFICATION'";
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet results = statement.executeQuery()) {
            results.next();
            return results.getInt(1);
        }
    }

    public int countPendingVehicleApplications() throws SQLException {
        String sql = "SELECT COUNT(*) FROM vehicle_applications "
                + "WHERE application_type IN ('REGISTRATION', 'RENEWAL') "
                + "AND application_status = 'PENDING'";
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet results = statement.executeQuery()) {
            results.next();
            return results.getInt(1);
        }
    }

    public List<VehicleReminder> findRemindersForOwner(String ownerId) throws SQLException {
        return findReminders(ownerId);
    }

    public List<VehicleReminder> findAllVehicleReminders() throws SQLException {
        return findReminders(null);
    }

    public String createManualVehicleReminder(VehicleReminder reminder, String administratorId)
            throws SQLException {
        String[] result = { "OK" };
        inTransaction(connection -> {
            LocalDate expirationDate = lockReminderVehicle(connection, reminder.getVehicleId(),
                    reminder.getOwnerId(), reminder.getPlateNumber());
            if (expirationDate == null) {
                result[0] = "VEHICLE_NOT_REMINDABLE";
                return;
            }
            long days = java.time.temporal.ChronoUnit.DAYS.between(LocalDate.now(), expirationDate);
            if (days < 0 || days > 7) {
                result[0] = "VEHICLE_NOT_REMINDABLE";
                return;
            }
            try (PreparedStatement existing = connection.prepareStatement(
                    "SELECT vr.reminder_id FROM vehicle_reminders vr WHERE vr.vehicle_id = ? "
                            + "AND vr.is_manual = TRUE AND DATE(vr.created_at) = ? "
                            + "AND NOT EXISTS (SELECT 1 FROM vehicle_applications va "
                            + "WHERE va.vehicle_id = vr.vehicle_id AND va.application_status = 'APPROVED' "
                            + "AND va.reviewed_at >= vr.created_at) LIMIT 1 FOR UPDATE")) {
                existing.setString(1, reminder.getVehicleId());
                existing.setDate(2, Date.valueOf(LocalDate.now()));
                try (ResultSet rows = existing.executeQuery()) {
                    if (rows.next()) {
                        result[0] = "REMINDER_ALREADY_SENT";
                        return;
                    }
                }
            }
            insertVehicleReminder(connection, reminder, administratorId);
        });
        return result[0];
    }

    public boolean createAutomaticVehicleReminder(VehicleReminder reminder) throws SQLException {
        boolean[] created = { false };
        inTransaction(connection -> {
            LocalDate expirationDate = lockReminderVehicle(connection, reminder.getVehicleId(),
                    reminder.getOwnerId(), reminder.getPlateNumber());
            if (expirationDate == null)
                return;
            long days = java.time.temporal.ChronoUnit.DAYS.between(LocalDate.now(), expirationDate);
            if (days < 0 || days > 7)
                return;
            try (PreparedStatement existing = connection.prepareStatement(
                    "SELECT vr.reminder_id FROM vehicle_reminders vr WHERE vr.vehicle_id = ? "
                            + "AND NOT EXISTS (SELECT 1 FROM vehicle_applications va "
                            + "WHERE va.vehicle_id = vr.vehicle_id AND va.application_status = 'APPROVED' "
                            + "AND va.reviewed_at >= vr.created_at) LIMIT 1 FOR UPDATE")) {
                existing.setString(1, reminder.getVehicleId());
                try (ResultSet rows = existing.executeQuery()) {
                    if (rows.next())
                        return;
                }
            }
            insertVehicleReminder(connection, reminder, null);
            created[0] = true;
        });
        return created[0];
    }

    public List<Reservation> findReservationsForRequester(String requesterId) throws SQLException {
        String sql = "SELECT reservation_id, requester_id, requester_name, requester_role, slot_number, "
                + "start_at, end_at, reservation_status, vehicle_id, plate_number, vehicle_type, "
                + "visit_purpose, requested_date, rejection_reason, arrived_at, departed_at, no_show_at "
                + "FROM reservations WHERE requester_id = ? ORDER BY requested_date, reservation_id";
        List<Reservation> reservations = new ArrayList<>();
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, requesterId);
            try (ResultSet results = statement.executeQuery()) {
                while (results.next())
                    reservations.add(mapReservation(results));
            }
        }
        return reservations;
    }

    public List<Reservation> findAllReservations() throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection()) {
            return findAllReservations(connection);
        }
    }

    private List<Reservation> findAllReservations(Connection connection) throws SQLException {
        String sql = "SELECT reservation_id, requester_id, requester_name, requester_role, slot_number, "
                + "start_at, end_at, reservation_status, vehicle_id, plate_number, vehicle_type, "
                + "visit_purpose, requested_date, rejection_reason, arrived_at, departed_at, no_show_at "
                + "FROM reservations ORDER BY requested_date, reservation_id";
        List<Reservation> reservations = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet results = statement.executeQuery()) {
            while (results.next())
                reservations.add(mapReservation(results));
        }
        return reservations;
    }

    public Map<String, CampusMapLayout.Point> findCampusMapLandmarks() throws SQLException {
        Map<String, CampusMapLayout.Point> landmarks = new LinkedHashMap<>();
        String sql = "SELECT landmark_id, x_coordinate, y_coordinate "
                + "FROM campus_map_landmarks ORDER BY landmark_id";
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet results = statement.executeQuery()) {
            while (results.next()) {
                landmarks.put(results.getString("landmark_id"),
                        new CampusMapLayout.Point(results.getBigDecimal("x_coordinate").doubleValue(),
                                results.getBigDecimal("y_coordinate").doubleValue()));
            }
        }
        return Collections.unmodifiableMap(landmarks);
    }

    public CampusMapLayout.Point saveCampusMapLandmark(String landmarkId, double x, double y,
            String administratorId) throws SQLException {
        BigDecimal xCoordinate = mapCoordinate(x);
        BigDecimal yCoordinate = mapCoordinate(y);
        inCampusMapTransaction(connection -> {
            lockCampusMapAdministrator(connection, administratorId);
            upsertCampusMapLandmark(connection, landmarkId, xCoordinate, yCoordinate, administratorId);
        });
        return new CampusMapLayout.Point(xCoordinate.doubleValue(), yCoordinate.doubleValue());
    }

    public void resetCampusMapLandmarks(CampusMapLayout defaultLayout, String administratorId)
            throws SQLException {
        if (defaultLayout == null)
            throw new IllegalArgumentException("The default campus map layout is required.");
        inCampusMapTransaction(connection -> {
            lockCampusMapAdministrator(connection, administratorId);
            for (Map.Entry<String, CampusMapLayout.Point> entry : defaultLayout.getLocations().entrySet()) {
                CampusMapLayout.Point point = entry.getValue();
                upsertCampusMapLandmark(connection, entry.getKey(),
                        mapCoordinate(point.getX()), mapCoordinate(point.getY()), administratorId);
            }
        });
    }

    public List<ParkingSlot> findAllParkingSlots() throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection()) {
            return findAllParkingSlots(connection);
        }
    }

    private List<ParkingSlot> findAllParkingSlots(Connection connection) throws SQLException {
        String sql = "SELECT slot_number, slot_type, zone_type, is_active FROM parking_slots ORDER BY slot_number";
        List<ParkingSlot> slots = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet results = statement.executeQuery()) {
            while (results.next()) {
                boolean active = results.getBoolean("is_active");
                ParkingSlot slot = new ParkingSlot(results.getString("slot_number"),
                        results.getString("slot_type"), results.getString("zone_type"), active);
                slot.setActive(active);
                slots.add(slot);
            }
        }
        return slots;
    }

    public List<ParkingRecord> findAllParkingRecords() throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection()) {
            return findAllParkingRecords(connection);
        }
    }

    private List<ParkingRecord> findAllParkingRecords(Connection connection) throws SQLException {
        String sql = "SELECT pr.record_id, pr.user_id, "
                + "COALESCE(sp.student_number, pp.personnel_number, pr.user_id) AS holder_id, "
                + "pr.vehicle_id, pr.reservation_id, pr.slot_number, pr.plate_number_snapshot, "
                + "pr.entry_time, pr.exit_time, pr.visitor_id_surrendered, ua.user_role "
                + "FROM parking_records pr "
                + "JOIN user_accounts ua ON ua.user_id = pr.user_id "
                + "LEFT JOIN student_profiles sp ON sp.user_id = pr.user_id "
                + "LEFT JOIN personnel_profiles pp ON pp.user_id = pr.user_id "
                + "ORDER BY pr.entry_time, pr.record_id";
        List<ParkingRecord> records = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet results = statement.executeQuery()) {
            while (results.next())
                records.add(mapParkingRecord(results));
        }
        return records;
    }

    public ParkingStateSnapshot findParkingStateSnapshot() throws SQLException {
        try (Connection connection = parkingStateConnectionProvider.open()) {
            connection.setReadOnly(true);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setAutoCommit(false);
            try {
                List<ParkingSlot> slots = findAllParkingSlots(connection);
                List<Reservation> reservations = findAllReservations(connection);
                List<ParkingRecord> records = findAllParkingRecords(connection);
                connection.commit();
                return new ParkingStateSnapshot(slots, reservations, records);
            } catch (SQLException | RuntimeException ex) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    ex.addSuppressed(rollbackError);
                }
                throw ex;
            }
        }
    }

    public void ensureParkingSlots(List<ParkingSlot> slots) throws SQLException {
        inTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT IGNORE INTO parking_slots (slot_number, slot_type, zone_type, is_active) "
                            + "VALUES (?, ?, ?, TRUE)")) {
                for (ParkingSlot slot : slots) {
                    statement.setString(1, slot.getSlotNumber());
                    statement.setString(2, slot.getSlotType());
                    statement.setString(3, slot.getZoneType());
                    statement.addBatch();
                }
                statement.executeBatch();
            }
        });
    }

    public void createParkingSlot(ParkingSlot slot, String administratorId) throws SQLException {
        validateParkingSlot(slot);
        inTransaction(connection -> {
            lockApprovedParkingAdministrator(connection, administratorId);
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO parking_slots (slot_number, slot_type, zone_type, is_active) "
                            + "VALUES (?, ?, ?, TRUE)")) {
                statement.setString(1, slot.getSlotNumber());
                statement.setString(2, slot.getSlotType());
                statement.setString(3, slot.getZoneType());
                statement.executeUpdate();
            }
        });
    }

    public void updateParkingSlot(String slotNumber, String slotType, String zoneType,
            String administratorId) throws SQLException {
        validateParkingSlot(new ParkingSlot(slotNumber, slotType, zoneType, true));
        inTransaction(connection -> {
            lockApprovedParkingAdministrator(connection, administratorId);
            lockParkingSlotForManagement(connection, slotNumber);
            ensureParkingSlotCanBeChanged(connection, slotNumber);
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE parking_slots SET slot_type = ?, zone_type = ? WHERE slot_number = ?")) {
                statement.setString(1, slotType);
                statement.setString(2, zoneType);
                statement.setString(3, slotNumber);
                if (statement.executeUpdate() != 1) {
                    throw new SlotManagementException("Slot not found.");
                }
            }
        });
    }

    public void deleteParkingSlot(String slotNumber, String administratorId) throws SQLException {
        if (slotNumber == null || slotNumber.isBlank()) {
            throw new SlotManagementException("Slot number cannot be empty.");
        }
        inTransaction(connection -> {
            lockApprovedParkingAdministrator(connection, administratorId);
            lockParkingSlotForManagement(connection, slotNumber);
            ensureParkingSlotCanBeChanged(connection, slotNumber);
            if (hasSlotReferences(connection, "reservations", slotNumber)) {
                throw new SlotManagementException(
                        "This slot has reservation history and cannot be deleted.");
            }
            if (hasSlotReferences(connection, "parking_records", slotNumber)) {
                throw new SlotManagementException(
                        "This slot has parking records and cannot be deleted.");
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM parking_slots WHERE slot_number = ?")) {
                statement.setString(1, slotNumber);
                if (statement.executeUpdate() != 1) {
                    throw new SlotManagementException("Slot not found.");
                }
            }
        });
    }

    private void validateParkingSlot(ParkingSlot slot) throws SlotManagementException {
        if (slot == null || slot.getSlotNumber() == null || slot.getSlotNumber().isBlank()
                || slot.getSlotNumber().length() > 16) {
            throw new SlotManagementException("Slot number is invalid.");
        }
        if (slot.getSlotType() == null || slot.getSlotType().isBlank()
                || slot.getSlotType().length() > 50) {
            throw new SlotManagementException("Slot type must contain 1 to 50 characters.");
        }
        if (!"Student".equals(slot.getZoneType())
                && !"School Personnel".equals(slot.getZoneType())
                && !"Visitor".equals(slot.getZoneType())) {
            throw new SlotManagementException("Choose Student, School Personnel, or Visitor for the zone.");
        }
    }

    private void lockParkingSlotForManagement(Connection connection, String slotNumber) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT is_active FROM parking_slots WHERE slot_number = ? FOR UPDATE")) {
            statement.setString(1, slotNumber);
            try (ResultSet results = statement.executeQuery()) {
                if (!results.next())
                    throw new SlotManagementException("Slot not found.");
                if (!results.getBoolean("is_active")) {
                    throw new SlotManagementException("Inactive slots cannot be edited or deleted.");
                }
            }
        }
    }

    private void ensureParkingSlotCanBeChanged(Connection connection, String slotNumber) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT record_id FROM parking_records WHERE slot_number = ? AND exit_time IS NULL "
                        + "LIMIT 1 FOR UPDATE")) {
            statement.setString(1, slotNumber);
            try (ResultSet results = statement.executeQuery()) {
                if (results.next()) {
                    throw new SlotManagementException(
                            "This slot is occupied, assigned, or involved in an active reservation.");
                }
            }
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT reservation_id FROM reservations WHERE slot_number = ? "
                        + "AND reservation_status IN ('PENDING', 'APPROVED', 'ARRIVED') "
                        + "AND (reservation_status = 'ARRIVED' OR end_at IS NULL "
                        + "OR end_at > CURRENT_TIMESTAMP(6)) LIMIT 1 FOR UPDATE")) {
            statement.setString(1, slotNumber);
            try (ResultSet results = statement.executeQuery()) {
                if (results.next()) {
                    throw new SlotManagementException(
                            "This slot is occupied, assigned, or involved in an active reservation.");
                }
            }
        }
    }

    private boolean hasSlotReferences(Connection connection, String table, String slotNumber)
            throws SQLException {
        if (!"reservations".equals(table) && !"parking_records".equals(table)) {
            throw new IllegalArgumentException("Unsupported parking slot reference table.");
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM " + table + " WHERE slot_number = ? LIMIT 1 FOR UPDATE")) {
            statement.setString(1, slotNumber);
            try (ResultSet results = statement.executeQuery()) {
                return results.next();
            }
        }
    }

    private void lockApprovedParkingAdministrator(Connection connection, String administratorId)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT user_id FROM user_accounts WHERE user_id = ? "
                        + "AND user_role = 'PARKING_ADMINISTRATOR' "
                        + "AND registration_status = 'APPROVED' FOR UPDATE")) {
            statement.setString(1, administratorId);
            try (ResultSet results = statement.executeQuery()) {
                if (!results.next()) {
                    throw new SlotManagementException("An approved Parking Administrator is required.");
                }
            }
        }
    }

    public void createParkingRecord(ParkingRecord record) throws SQLException {
        inTransaction(connection -> {
            lockActiveParkingSlot(connection, record.getSlotNumber());
            ensureNoActiveParkingRecord(connection, record.getSlotNumber());
            ensureNoActiveReservation(connection, record.getSlotNumber());
            insertParkingRecord(connection, record);
        });
    }

    public boolean recordVisitorArrival(Reservation reservation, ParkingRecord record) throws SQLException {
        validateVisitorReservation(reservation);
        if (record == null || !reservation.getReservationId().equals(record.getReservationId())
                || !reservation.getRequesterId().equals(record.getVisitorId())
                || !reservation.getSlotNumber().equals(record.getSlotNumber())) {
            throw new IllegalArgumentException("The Visitor parking record must match its reservation.");
        }
        boolean[] updated = { false };
        inTransaction(connection -> {
            lockVisitorAccount(connection, reservation.getRequesterId());
            lockActiveParkingSlot(connection, reservation.getSlotNumber());
            if (!updateVisitorReservation(connection, reservation, "Approved",
                    reservation.getSlotNumber()))
                return;
            ensureNoActiveParkingRecord(connection, reservation.getSlotNumber());
            insertParkingRecord(connection, record);
            updated[0] = true;
        });
        return updated[0];
    }

    public boolean recordVisitorDeparture(Reservation reservation, String recordId,
            LocalDateTime exitTime) throws SQLException {
        validateVisitorReservation(reservation);
        if (recordId == null || exitTime == null) {
            throw new IllegalArgumentException("A parking record and departure time are required.");
        }
        boolean[] updated = { false };
        inTransaction(connection -> {
            lockVisitorAccount(connection, reservation.getRequesterId());
            lockActiveParkingSlot(connection, reservation.getSlotNumber());
            if (!updateVisitorReservation(connection, reservation, "Arrived",
                    reservation.getSlotNumber()))
                return;
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE parking_records SET exit_time = ? WHERE record_id = ? AND reservation_id = ? "
                            + "AND user_id = ? AND slot_number = ? AND exit_time IS NULL")) {
                statement.setTimestamp(1, Timestamp.valueOf(exitTime));
                statement.setString(2, recordId);
                statement.setString(3, reservation.getReservationId());
                statement.setString(4, reservation.getRequesterId());
                statement.setString(5, reservation.getSlotNumber());
                if (statement.executeUpdate() != 1) {
                    throw new SQLException("The active Visitor parking record was not found for departure.");
                }
            }
            updated[0] = true;
        });
        return updated[0];
    }

    public boolean recordPersonnelArrival(Reservation reservation, ParkingRecord record) throws SQLException {
        validatePersonnelReservation(reservation);
        if (record == null || !reservation.getReservationId().equals(record.getReservationId())
                || !reservation.getRequesterId().equals(record.getVisitorId())
                || !reservation.getSlotNumber().equals(record.getSlotNumber())) {
            throw new IllegalArgumentException("The Personnel parking record must match its reservation.");
        }
        boolean[] updated = { false };
        inTransaction(connection -> {
            lockPersonnelAccount(connection, reservation.getRequesterId());
            lockPersonnelSlot(connection, reservation.getSlotNumber());
            requirePersonnelReservationStatus(connection, reservation, "APPROVED");
            ensureNoActiveParkingRecord(connection, reservation.getSlotNumber());
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE reservations SET reservation_status = 'ARRIVED', arrived_at = ? "
                            + "WHERE reservation_id = ? AND requester_id = ? "
                            + "AND requester_role = 'SCHOOL_PERSONNEL' AND reservation_status = 'APPROVED'")) {
                statement.setTimestamp(1, Timestamp.valueOf(reservation.getArrivedAt()));
                statement.setString(2, reservation.getReservationId());
                statement.setString(3, reservation.getRequesterId());
                if (statement.executeUpdate() != 1) {
                    throw new SQLException("The Personnel reservation is no longer approved.");
                }
            }
            insertParkingRecord(connection, record);
            updated[0] = true;
        });
        return updated[0];
    }

    public boolean recordPersonnelDeparture(Reservation reservation, String recordId,
            LocalDateTime exitTime) throws SQLException {
        validatePersonnelReservation(reservation);
        if (recordId == null || exitTime == null) {
            throw new IllegalArgumentException("A parking record and departure time are required.");
        }
        boolean[] updated = { false };
        inTransaction(connection -> {
            lockPersonnelAccount(connection, reservation.getRequesterId());
            lockPersonnelSlot(connection, reservation.getSlotNumber());
            requirePersonnelReservationStatus(connection, reservation, "ARRIVED");
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE parking_records SET exit_time = ? WHERE record_id = ? AND reservation_id = ? "
                            + "AND user_id = ? AND slot_number = ? AND exit_time IS NULL")) {
                statement.setTimestamp(1, Timestamp.valueOf(exitTime));
                statement.setString(2, recordId);
                statement.setString(3, reservation.getReservationId());
                statement.setString(4, reservation.getRequesterId());
                statement.setString(5, reservation.getSlotNumber());
                if (statement.executeUpdate() != 1) {
                    throw new SQLException("The active Personnel parking record was not found for departure.");
                }
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE reservations SET reservation_status = 'DEPARTED', departed_at = ? "
                            + "WHERE reservation_id = ? AND requester_id = ? "
                            + "AND requester_role = 'SCHOOL_PERSONNEL' AND reservation_status = 'ARRIVED'")) {
                statement.setTimestamp(1, Timestamp.valueOf(exitTime));
                statement.setString(2, reservation.getReservationId());
                statement.setString(3, reservation.getRequesterId());
                if (statement.executeUpdate() != 1) {
                    throw new SQLException("The Personnel reservation is no longer arrived.");
                }
            }
            updated[0] = true;
        });
        return updated[0];
    }

    public boolean releaseReservationWithoutArrival(Reservation reservation, LocalDateTime exitTime)
            throws SQLException {
        if (reservation == null || exitTime == null) {
            throw new IllegalArgumentException("A reservation and departure time are required.");
        }
        UserType role = reservation.getRequesterRole();
        if (role != UserType.VISITOR && role != UserType.SCHOOL_PERSONNEL) {
            throw new IllegalArgumentException("Only Visitor or School Personnel reservations can be released.");
        }
        boolean[] updated = { false };
        inTransaction(connection -> {
            if (role == UserType.VISITOR) {
                lockVisitorAccount(connection, reservation.getRequesterId());
                lockActiveParkingSlot(connection, reservation.getSlotNumber());
            } else {
                lockPersonnelAccount(connection, reservation.getRequesterId());
                lockPersonnelSlot(connection, reservation.getSlotNumber());
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE reservations SET reservation_status = 'DEPARTED', departed_at = ? "
                            + "WHERE reservation_id = ? AND requester_id = ? AND requester_role = ? "
                            + "AND reservation_status = 'APPROVED' AND slot_number = ?")) {
                statement.setTimestamp(1, Timestamp.valueOf(exitTime));
                statement.setString(2, reservation.getReservationId());
                statement.setString(3, reservation.getRequesterId());
                statement.setString(4, role.name());
                statement.setString(5, reservation.getSlotNumber());
                if (statement.executeUpdate() != 1) {
                    throw new SQLException("The reservation is no longer approved.");
                }
            }
            updated[0] = true;
        });
        return updated[0];
    }

    public void recordParkingExit(String recordId, String slotNumber, String userId,
            LocalDateTime exitTime) throws SQLException {
        if (recordId == null || slotNumber == null || userId == null || exitTime == null) {
            throw new IllegalArgumentException("A parking record, slot, account, and exit time are required.");
        }
        inTransaction(connection -> {
            lockActiveParkingSlot(connection, slotNumber);
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE parking_records SET exit_time = ? WHERE record_id = ? AND slot_number = ? "
                            + "AND user_id = ? AND exit_time IS NULL")) {
                statement.setTimestamp(1, Timestamp.valueOf(exitTime));
                statement.setString(2, recordId);
                statement.setString(3, slotNumber);
                statement.setString(4, userId);
                if (statement.executeUpdate() != 1) {
                    throw new SQLException("The active parking record was not found for exit.");
                }
            }
        });
    }

    private void lockActiveParkingSlot(Connection connection, String slotNumber) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT slot_number FROM parking_slots WHERE slot_number = ? AND is_active = TRUE FOR UPDATE")) {
            statement.setString(1, slotNumber);
            try (ResultSet results = statement.executeQuery()) {
                if (!results.next())
                    throw new SQLException("The parking slot does not exist or is inactive.");
            }
        }
    }

    private void ensureNoActiveParkingRecord(Connection connection, String slotNumber) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT record_id FROM parking_records WHERE slot_number = ? AND exit_time IS NULL "
                        + "LIMIT 1 FOR UPDATE")) {
            statement.setString(1, slotNumber);
            try (ResultSet results = statement.executeQuery()) {
                if (results.next())
                    throw new SQLException("The parking slot already has an active parking record.");
            }
        }
    }

    private void ensureNoActiveReservation(Connection connection, String slotNumber) throws SQLException {
        ensureNoActiveReservation(connection, slotNumber, null);
    }

    private void ensureNoActiveReservation(Connection connection, String slotNumber,
            String exceptReservationId) throws SQLException {
        String sql = "SELECT reservation_id FROM reservations WHERE slot_number = ? "
                + "AND reservation_status IN ('APPROVED', 'ARRIVED') "
                + "AND (reservation_status = 'ARRIVED' OR end_at IS NULL "
                + "OR end_at > CURRENT_TIMESTAMP(6))"
                + (exceptReservationId == null ? "" : " AND reservation_id <> ?")
                + " LIMIT 1 FOR UPDATE";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, slotNumber);
            if (exceptReservationId != null)
                statement.setString(2, exceptReservationId);
            try (ResultSet results = statement.executeQuery()) {
                if (results.next())
                    throw new SQLException("The parking slot is reserved.");
            }
        }
    }

    private boolean requireVisitorReservationStatus(Connection connection, Reservation reservation,
            String expectedStatus) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT reservation_status FROM reservations WHERE reservation_id = ? "
                        + "AND requester_id = ? AND requester_role = 'VISITOR' FOR UPDATE")) {
            statement.setString(1, reservation.getReservationId());
            statement.setString(2, reservation.getRequesterId());
            try (ResultSet results = statement.executeQuery()) {
                if (!results.next() || !expectedStatus.equals(results.getString("reservation_status"))) {
                    throw new SQLException("The Visitor reservation status changed.");
                }
                return true;
            }
        }
    }

    private void insertParkingRecord(Connection connection, ParkingRecord record) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO parking_records (record_id, user_id, vehicle_id, reservation_id, slot_number, "
                        + "plate_number_snapshot, entry_time, exit_time, visitor_id_surrendered) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            statement.setString(1, record.getRecordId());
            statement.setString(2, record.getVisitorId());
            statement.setString(3, record.getVehicleId());
            statement.setString(4, record.getReservationId());
            statement.setString(5, record.getSlotNumber());
            statement.setString(6, record.getPlateNumberSnapshot());
            statement.setTimestamp(7, Timestamp.valueOf(record.getEntryTime()));
            setTimestamp(statement, 8, record.getExitTime());
            statement.setBoolean(9, record.isSurrenderedVisitorId());
            statement.executeUpdate();
        }
    }

    private ParkingRecord mapParkingRecord(ResultSet results) throws SQLException {
        Timestamp exit = results.getTimestamp("exit_time");
        return new ParkingRecord(
                results.getString("record_id"),
                results.getString("user_id"),
                results.getString("holder_id"),
                results.getString("vehicle_id"),
                results.getString("reservation_id"),
                results.getString("slot_number"),
                results.getString("plate_number_snapshot"),
                results.getTimestamp("entry_time").toLocalDateTime(),
                exit == null ? null : exit.toLocalDateTime(),
                results.getBoolean("visitor_id_surrendered"),
                UserType.valueOf(results.getString("user_role")));
    }

    public boolean createBootstrapAdministrator(String userId, String username,
            String passwordHash, String fullName)
            throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection()) {
            boolean lockAcquired = false;
            try {
                try (PreparedStatement lock = connection.prepareStatement(
                        "SELECT GET_LOCK('parking_kaboss_admin_bootstrap', 10)");
                        ResultSet result = lock.executeQuery()) {
                    lockAcquired = result.next() && result.getInt(1) == 1;
                }
                if (!lockAcquired)
                    throw new SQLException("Could not acquire the Administrator bootstrap lock.");
                connection.setAutoCommit(false);
                try (PreparedStatement existing = connection.prepareStatement(
                        "SELECT user_id FROM user_accounts WHERE user_role = 'PARKING_ADMINISTRATOR' LIMIT 1 FOR UPDATE");
                        ResultSet results = existing.executeQuery()) {
                    if (results.next()) {
                        connection.rollback();
                        return false;
                    }
                }
                insertAccount(connection, userId, username, passwordHash,
                        "PARKING_ADMINISTRATOR", fullName, "", "APPROVED");
                connection.commit();
                return true;
            } catch (SQLException ex) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    ex.addSuppressed(rollbackError);
                }
                throw ex;
            } finally {
                if (lockAcquired) {
                    try (PreparedStatement release = connection.prepareStatement(
                            "SELECT RELEASE_LOCK('parking_kaboss_admin_bootstrap')")) {
                        release.executeQuery().close();
                    }
                }
            }
        }
    }

    public static String newId(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "");
    }

    private String reviewInitialRegistration(String username, String administratorId,
            LocalDate reviewDate, boolean approve, String reason)
            throws SQLException {
        final String[] result = { "NOT_FOUND" };
        inTransaction(connection -> {
            String accountId = null;
            try (PreparedStatement account = connection.prepareStatement(
                    "SELECT user_id, registration_status FROM user_accounts "
                            + "WHERE username = ? AND user_role IN ('STUDENT', 'SCHOOL_PERSONNEL') FOR UPDATE")) {
                account.setString(1, username);
                try (ResultSet rows = account.executeQuery()) {
                    if (!rows.next())
                        return;
                    accountId = rows.getString("user_id");
                    if (!"PENDING".equalsIgnoreCase(rows.getString("registration_status"))) {
                        result[0] = "NOT_PENDING";
                        return;
                    }
                }
            }

            String applicationId;
            String vehicleId;
            try (PreparedStatement application = connection.prepareStatement(
                    "SELECT application_id, vehicle_id FROM vehicle_applications "
                            + "WHERE owner_id = ? AND application_type IN "
                            + "('STUDENT_INITIAL_REGISTRATION', 'PERSONNEL_INITIAL_REGISTRATION') "
                            + "AND application_status = 'PENDING' ORDER BY submitted_at DESC LIMIT 1 FOR UPDATE")) {
                application.setString(1, accountId);
                try (ResultSet rows = application.executeQuery()) {
                    if (!rows.next()) {
                        result[0] = "MISSING_APPLICATION";
                        return;
                    }
                    applicationId = rows.getString("application_id");
                    vehicleId = rows.getString("vehicle_id");
                }
            }

            try (PreparedStatement vehicle = connection.prepareStatement(
                    "SELECT registration_status FROM vehicles WHERE vehicle_id = ? FOR UPDATE")) {
                vehicle.setString(1, vehicleId);
                try (ResultSet rows = vehicle.executeQuery()) {
                    if (!rows.next() || !"PENDING".equalsIgnoreCase(rows.getString("registration_status"))) {
                        result[0] = "MISSING_VEHICLE";
                        return;
                    }
                }
            }

            String accountStatus = approve ? "APPROVED" : "REJECTED";
            String vehicleStatus = approve ? "APPROVED" : "REJECTED";
            String applicationStatus = approve ? "APPROVED" : "REJECTED";
            try (PreparedStatement account = connection.prepareStatement(
                    "UPDATE user_accounts SET registration_status = ?, registration_rejection_reason = ?, "
                            + "registration_reviewed_at = CURRENT_TIMESTAMP(6), registration_reviewed_by = ? "
                            + "WHERE user_id = ?")) {
                account.setString(1, accountStatus);
                account.setString(2, approve ? "" : reason);
                account.setString(3, administratorId);
                account.setString(4, accountId);
                account.executeUpdate();
            }
            try (PreparedStatement vehicle = connection.prepareStatement(
                    "UPDATE vehicles SET registration_status = ?, approval_date = ?, expiration_date = ?, "
                            + "rejection_reason = ?, payment_status = 'NOT_REQUIRED' WHERE vehicle_id = ?")) {
                vehicle.setString(1, vehicleStatus);
                if (approve) {
                    vehicle.setDate(2, Date.valueOf(reviewDate));
                    vehicle.setDate(3, Date.valueOf(reviewDate.plusMonths(5)));
                } else {
                    vehicle.setNull(2, java.sql.Types.DATE);
                    vehicle.setNull(3, java.sql.Types.DATE);
                }
                vehicle.setString(4, approve ? "" : reason);
                vehicle.setString(5, vehicleId);
                vehicle.executeUpdate();
            }
            try (PreparedStatement application = connection.prepareStatement(
                    "UPDATE vehicle_applications SET application_status = ?, rejection_reason = ?, "
                            + "reviewed_at = CURRENT_TIMESTAMP(6), reviewed_by = ? WHERE application_id = ?")) {
                application.setString(1, applicationStatus);
                application.setString(2, approve ? "" : reason);
                application.setString(3, administratorId);
                application.setString(4, applicationId);
                application.executeUpdate();
            }
            result[0] = "OK";
        });
        return result[0];
    }

    private boolean exists(String sql, String value) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, value);
            try (ResultSet results = statement.executeQuery()) {
                return results.next();
            }
        }
    }

    private void insertAccount(Connection connection, String userId, String username, String passwordHash,
            String role, String fullName, String profileInfo, String status)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO user_accounts (user_id, username, password_hash, user_role, full_name, "
                        + "profile_info, registration_status) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            statement.setString(1, userId);
            statement.setString(2, username);
            statement.setString(3, passwordHash);
            statement.setString(4, role);
            statement.setString(5, fullName);
            statement.setString(6, profileInfo);
            statement.setString(7, status);
            statement.executeUpdate();
        }
    }

    private void insertInitialVehicle(Connection connection, String vehicleId, String ownerId,
            String category, String vehicleType, String plateNumber)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO vehicles (vehicle_id, owner_id, plate_number, vehicle_type, sticker_category, "
                        + "registration_status, approval_date, expiration_date, rejection_reason, payment_status) "
                        + "VALUES (?, ?, ?, ?, ?, 'PENDING', NULL, NULL, '', 'NOT_REQUIRED')")) {
            statement.setString(1, vehicleId);
            statement.setString(2, ownerId);
            statement.setString(3, plateNumber);
            statement.setString(4, vehicleType);
            statement.setString(5, category);
            statement.executeUpdate();
        }
    }

    private void insertInitialApplication(Connection connection, String applicationId, String vehicleId,
            String ownerId, String applicationType, String fullName,
            String identificationNumber, String programOrDepartment,
            String vehicleType, String plateNumber) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO vehicle_applications (application_id, vehicle_id, owner_id, application_type, "
                        + "fee_amount, applicant_name, identification_number, program_or_department, vehicle_type, "
                        + "plate_number, application_status, rejection_reason) "
                        + "VALUES (?, ?, ?, ?, 0, ?, ?, ?, ?, ?, 'PENDING', '')")) {
            statement.setString(1, applicationId);
            statement.setString(2, vehicleId);
            statement.setString(3, ownerId);
            statement.setString(4, applicationType);
            statement.setString(5, fullName);
            statement.setString(6, identificationNumber);
            statement.setString(7, programOrDepartment);
            statement.setString(8, vehicleType);
            statement.setString(9, plateNumber);
            statement.executeUpdate();
        }
    }

    private String accountSelect() {
        return "SELECT ua.user_id, ua.username, ua.password_hash, ua.user_role, ua.full_name, "
                + "ua.profile_info, ua.registered_at, ua.registration_status, ua.registration_rejection_reason, "
                + "sp.student_number, sp.course_year, pp.personnel_number, pp.department "
                + "FROM user_accounts ua "
                + "LEFT JOIN student_profiles sp ON sp.user_id = ua.user_id "
                + "LEFT JOIN personnel_profiles pp ON pp.user_id = ua.user_id";
    }

    private AccountRecord mapAccount(ResultSet results) throws SQLException {
        return new AccountRecord(
                results.getString("user_id"),
                results.getString("username"),
                results.getString("password_hash"),
                UserType.valueOf(results.getString("user_role")),
                results.getString("full_name"),
                results.getString("profile_info"),
                localDateTime(results, "registered_at"),
                results.getString("registration_status"),
                results.getString("registration_rejection_reason"),
                results.getString("student_number"),
                results.getString("course_year"),
                results.getString("personnel_number"),
                results.getString("department"));
    }

    private String applicationSelect() {
        return "SELECT va.application_id, va.vehicle_id, va.owner_id, va.application_type, va.submitted_at, "
                + "va.fee_amount, va.applicant_name, va.identification_number, va.program_or_department, "
                + "va.vehicle_type, va.plate_number, va.application_status, va.rejection_reason, "
                + "COALESCE(pay.payment_status, IF(va.fee_amount = 0, 'NOT_REQUIRED', 'NOT_SUBMITTED')) AS payment_status, "
                + "pay.payment_method, pay.reference_number, pay.receipt_image, pay.payment_rejection_reason "
                + "FROM vehicle_applications va "
                + "LEFT JOIN vehicle_application_payments pay ON pay.payment_id = ("
                + "SELECT MAX(p2.payment_id) FROM vehicle_application_payments p2 "
                + "WHERE p2.application_id = va.application_id)";
    }

    private List<VehicleApplication> findApplications(String sql, String parameter) throws SQLException {
        List<VehicleApplication> applications = new ArrayList<>();
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            if (parameter != null)
                statement.setString(1, parameter);
            try (ResultSet results = statement.executeQuery()) {
                while (results.next()) {
                    VehicleApplication application = VehicleApplication.fromDatabase(
                            results.getString("application_id"),
                            results.getString("vehicle_id"),
                            results.getString("owner_id"),
                            results.getString("application_type"),
                            results.getString("applicant_name"),
                            results.getString("identification_number"),
                            results.getString("program_or_department"),
                            results.getString("vehicle_type"),
                            results.getString("plate_number"),
                            results.getBigDecimal("fee_amount").intValue(),
                            localDateTime(results, "submitted_at"),
                            results.getString("application_status"),
                            results.getString("rejection_reason"),
                            results.getString("payment_status"),
                            results.getString("payment_method"),
                            results.getString("reference_number"),
                            results.getBytes("receipt_image"),
                            results.getString("payment_rejection_reason"));
                    applications.add(application);
                }
            }
        }
        return applications;
    }

    private List<VehicleReminder> findReminders(String ownerId) throws SQLException {
        String sql = "SELECT vr.vehicle_id, vr.owner_id, vr.plate_number, vr.message, vr.created_at, vr.is_manual "
                + "FROM vehicle_reminders vr WHERE NOT EXISTS ("
                + "SELECT 1 FROM vehicle_applications va WHERE va.vehicle_id = vr.vehicle_id "
                + "AND va.application_status = 'APPROVED' AND va.reviewed_at >= vr.created_at)";
        if (ownerId != null)
            sql += " AND vr.owner_id = ?";
        sql += " ORDER BY vr.created_at, vr.reminder_id";
        List<VehicleReminder> reminders = new ArrayList<>();
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            if (ownerId != null)
                statement.setString(1, ownerId);
            try (ResultSet results = statement.executeQuery()) {
                while (results.next()) {
                    Timestamp createdAt = results.getTimestamp("created_at");
                    reminders.add(VehicleReminder.fromDatabase(
                            results.getString("vehicle_id"),
                            results.getString("owner_id"),
                            results.getString("plate_number"),
                            results.getString("message"),
                            createdAt == null ? LocalDateTime.now() : createdAt.toLocalDateTime(),
                            results.getBoolean("is_manual")));
                }
            }
        }
        return reminders;
    }

    private boolean lockApprovedVehicleOwner(Connection connection, String ownerId) throws SQLException {
        try (PreparedStatement account = connection.prepareStatement(
                "SELECT user_id FROM user_accounts WHERE user_id = ? "
                        + "AND user_role IN ('STUDENT', 'SCHOOL_PERSONNEL') "
                        + "AND registration_status = 'APPROVED' FOR UPDATE")) {
            account.setString(1, ownerId);
            try (ResultSet rows = account.executeQuery()) {
                return rows.next();
            }
        }
    }

    private int countOwnerVehicles(Connection connection, String ownerId) throws SQLException {
        try (PreparedStatement count = connection.prepareStatement(
                "SELECT COUNT(*) FROM vehicles WHERE owner_id = ?")) {
            count.setString(1, ownerId);
            try (ResultSet rows = count.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private boolean hasPendingApplication(Connection connection, String vehicleId) throws SQLException {
        try (PreparedStatement application = connection.prepareStatement(
                "SELECT application_id FROM vehicle_applications "
                        + "WHERE vehicle_id = ? AND application_status = 'PENDING' LIMIT 1 FOR UPDATE")) {
            application.setString(1, vehicleId);
            try (ResultSet rows = application.executeQuery()) {
                return rows.next();
            }
        }
    }

    private boolean hasPendingRenewal(Connection connection, String vehicleId) throws SQLException {
        try (PreparedStatement application = connection.prepareStatement(
                "SELECT application_id FROM vehicle_applications WHERE vehicle_id = ? "
                        + "AND application_type = 'RENEWAL' AND application_status = 'PENDING' "
                        + "LIMIT 1 FOR UPDATE")) {
            application.setString(1, vehicleId);
            try (ResultSet rows = application.executeQuery()) {
                return rows.next();
            }
        }
    }

    private boolean plateNumberExistsForOtherVehicle(Connection connection, String plateNumber,
            String vehicleId) throws SQLException {
        String sql = vehicleId == null
                ? "SELECT vehicle_id FROM vehicles WHERE plate_number = ? LIMIT 1 FOR UPDATE"
                : "SELECT vehicle_id FROM vehicles WHERE plate_number = ? AND vehicle_id <> ? LIMIT 1 FOR UPDATE";
        try (PreparedStatement vehicle = connection.prepareStatement(sql)) {
            vehicle.setString(1, plateNumber);
            if (vehicleId != null)
                vehicle.setString(2, vehicleId);
            try (ResultSet rows = vehicle.executeQuery()) {
                return rows.next();
            }
        }
    }

    private void insertVehicleApplication(Connection connection, String applicationId, String vehicleId,
            String ownerId, String applicationType, int fee,
            String applicantName, String identificationNumber,
            String programOrDepartment, String vehicleType, String plateNumber)
            throws SQLException {
        try (PreparedStatement application = connection.prepareStatement(
                "INSERT INTO vehicle_applications (application_id, vehicle_id, owner_id, application_type, "
                        + "fee_amount, applicant_name, identification_number, program_or_department, "
                        + "vehicle_type, plate_number, application_status, rejection_reason) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', '')")) {
            application.setString(1, applicationId);
            application.setString(2, vehicleId);
            application.setString(3, ownerId);
            application.setString(4, applicationType);
            application.setInt(5, fee);
            application.setString(6, applicantName);
            application.setString(7, identificationNumber);
            application.setString(8, programOrDepartment);
            application.setString(9, vehicleType);
            application.setString(10, plateNumber);
            application.executeUpdate();
        }
    }

    private boolean hasVehicleHistory(Connection connection, String vehicleId) throws SQLException {
        String[] queries = {
                "SELECT application_id FROM vehicle_applications WHERE vehicle_id = ? LIMIT 1",
                "SELECT record_id FROM parking_records WHERE vehicle_id = ? LIMIT 1",
                "SELECT reservation_id FROM reservations WHERE vehicle_id = ? LIMIT 1",
                "SELECT reminder_id FROM vehicle_reminders WHERE vehicle_id = ? LIMIT 1"
        };
        for (String sql : queries) {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, vehicleId);
                try (ResultSet rows = statement.executeQuery()) {
                    if (rows.next())
                        return true;
                }
            }
        }
        return false;
    }

    private LocalDate lockReminderVehicle(Connection connection, String vehicleId, String ownerId,
            String plateNumber) throws SQLException {
        try (PreparedStatement vehicle = connection.prepareStatement(
                "SELECT expiration_date FROM vehicles WHERE vehicle_id = ? AND owner_id = ? "
                        + "AND plate_number = ? AND registration_status = 'APPROVED' FOR UPDATE")) {
            vehicle.setString(1, vehicleId);
            vehicle.setString(2, ownerId);
            vehicle.setString(3, plateNumber);
            try (ResultSet rows = vehicle.executeQuery()) {
                if (!rows.next())
                    return null;
                Date expirationDate = rows.getDate("expiration_date");
                return expirationDate == null ? null : expirationDate.toLocalDate();
            }
        }
    }

    private void insertVehicleReminder(Connection connection, VehicleReminder reminder,
            String administratorId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO vehicle_reminders (vehicle_id, owner_id, plate_number, message, created_at, "
                        + "is_manual, created_by) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            statement.setString(1, reminder.getVehicleId());
            statement.setString(2, reminder.getOwnerId());
            statement.setString(3, reminder.getPlateNumber());
            statement.setString(4, reminder.getMessage());
            statement.setTimestamp(5, Timestamp.valueOf(reminder.getCreatedAt()));
            statement.setBoolean(6, reminder.isManual());
            statement.setString(7, administratorId);
            statement.executeUpdate();
        }
    }

    private Vehicle mapVehicle(ResultSet results) throws SQLException {
        Date approvalDate = results.getDate("approval_date");
        Date expirationDate = results.getDate("expiration_date");
        return new Vehicle(
                results.getString("vehicle_id"),
                results.getString("plate_number"),
                results.getString("vehicle_type"),
                results.getString("sticker_category"),
                results.getString("owner_id"),
                expirationDate == null ? null : expirationDate.toLocalDate(),
                results.getString("registration_status"),
                approvalDate == null ? null : approvalDate.toLocalDate(),
                results.getString("rejection_reason"),
                results.getString("payment_status"));
    }

    private Reservation mapReservation(ResultSet results) throws SQLException {
        return Reservation.fromDatabase(
                results.getString("reservation_id"),
                results.getString("requester_id"),
                results.getString("requester_name"),
                UserType.valueOf(results.getString("requester_role")),
                results.getString("slot_number"),
                formatDateTime(results.getTimestamp("start_at")),
                formatDateTime(results.getTimestamp("end_at")),
                toModelStatus(results.getString("reservation_status")),
                results.getString("vehicle_id"),
                results.getString("plate_number"),
                results.getString("vehicle_type"),
                results.getString("visit_purpose"),
                results.getDate("requested_date") == null ? null : results.getDate("requested_date").toLocalDate(),
                localDateTime(results, "arrived_at"),
                localDateTime(results, "departed_at"),
                localDateTime(results, "no_show_at"),
                results.getString("rejection_reason"));
    }

    private String formatDateTime(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toLocalDateTime().format(RESERVATION_FORMAT);
    }

    private String toModelStatus(String status) {
        return switch (status) {
            case "NO_SHOW" -> "No-Show";
            default -> status.charAt(0) + status.substring(1).toLowerCase(java.util.Locale.ROOT);
        };
    }

    private LocalDateTime localDateTime(ResultSet results, String column) throws SQLException {
        Timestamp timestamp = results.getTimestamp(column);
        return timestamp == null ? null : timestamp.toLocalDateTime();
    }

    private boolean hasActiveVisitorReservation(Connection connection, String requesterId)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT reservation_id FROM reservations WHERE requester_id = ? "
                        + "AND requester_role = 'VISITOR' "
                        + "AND reservation_status IN ('PENDING', 'APPROVED', 'ARRIVED') "
                        + "LIMIT 1 FOR UPDATE")) {
            statement.setString(1, requesterId);
            try (ResultSet results = statement.executeQuery()) {
                return results.next();
            }
        }
    }

    private void lockVisitorAccount(Connection connection, String requesterId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT user_id FROM user_accounts WHERE user_id = ? AND user_role = 'VISITOR' FOR UPDATE")) {
            statement.setString(1, requesterId);
            try (ResultSet results = statement.executeQuery()) {
                if (!results.next())
                    throw new SQLException("Visitor account was not found.");
            }
        }
    }

    private String databaseReservationStatus(String status) throws SQLException {
        return switch (status) {
            case "Pending" -> "PENDING";
            case "Approved" -> "APPROVED";
            case "Rejected" -> "REJECTED";
            case "Arrived" -> "ARRIVED";
            case "Departed" -> "DEPARTED";
            case "No-Show" -> "NO_SHOW";
            case "Completed" -> "COMPLETED";
            case "Cancelled" -> "CANCELLED";
            default -> throw new SQLException("Unsupported reservation status.");
        };
    }

    private void setTimestamp(PreparedStatement statement, int parameter, String value) throws SQLException {
        if (value == null || value.isBlank()) {
            statement.setNull(parameter, java.sql.Types.TIMESTAMP);
            return;
        }
        statement.setTimestamp(parameter, Timestamp.valueOf(LocalDateTime.parse(value, RESERVATION_FORMAT)));
    }

    private void setTimestamp(PreparedStatement statement, int parameter, LocalDateTime value)
            throws SQLException {
        if (value == null)
            statement.setNull(parameter, java.sql.Types.TIMESTAMP);
        else
            statement.setTimestamp(parameter, Timestamp.valueOf(value));
    }

    private BigDecimal mapCoordinate(double value) throws SQLException {
        if (!Double.isFinite(value))
            throw new SQLException("Campus map coordinates must be finite.");
        BigDecimal coordinate = BigDecimal.valueOf(value).setScale(4, RoundingMode.HALF_UP);
        if (coordinate.compareTo(new BigDecimal("0.1200")) < 0
                || coordinate.compareTo(new BigDecimal("0.8800")) > 0) {
            throw new SQLException("Campus map coordinates must be between 0.12 and 0.88.");
        }
        return coordinate;
    }

    private void lockCampusMapAdministrator(Connection connection, String administratorId)
            throws SQLException {
        String sql = "SELECT user_id FROM user_accounts WHERE user_id = ? "
                + "AND user_role = 'PARKING_ADMINISTRATOR' AND registration_status = 'APPROVED' FOR UPDATE";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, administratorId);
            try (ResultSet results = statement.executeQuery()) {
                if (!results.next())
                    throw new SQLException("An approved Parking Administrator is required.");
            }
        }
    }

    private void upsertCampusMapLandmark(Connection connection, String landmarkId, BigDecimal x,
            BigDecimal y, String administratorId) throws SQLException {
        String sql = "INSERT INTO campus_map_landmarks "
                + "(landmark_id, x_coordinate, y_coordinate, updated_by) VALUES (?, ?, ?, ?) "
                + "ON DUPLICATE KEY UPDATE x_coordinate = ?, y_coordinate = ?, updated_by = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, landmarkId);
            statement.setBigDecimal(2, x);
            statement.setBigDecimal(3, y);
            statement.setString(4, administratorId);
            statement.setBigDecimal(5, x);
            statement.setBigDecimal(6, y);
            statement.setString(7, administratorId);
            statement.executeUpdate();
        }
    }

    private void inCampusMapTransaction(SqlWork work) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection()) {
            boolean lockAcquired = false;
            try {
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT GET_LOCK('parking_kaboss_campus_map_layout', 10)");
                        ResultSet results = statement.executeQuery()) {
                    if (!results.next() || results.getInt(1) != 1) {
                        throw new SQLException("Timed out waiting to update the campus map layout.");
                    }
                    lockAcquired = true;
                }

                boolean previousAutoCommit = connection.getAutoCommit();
                connection.setAutoCommit(false);
                try {
                    work.run(connection);
                    connection.commit();
                } catch (SQLException | RuntimeException ex) {
                    try {
                        connection.rollback();
                    } catch (SQLException rollbackError) {
                        ex.addSuppressed(rollbackError);
                    }
                    throw ex;
                } finally {
                    connection.setAutoCommit(previousAutoCommit);
                }
            } finally {
                if (lockAcquired) {
                    try (PreparedStatement statement = connection.prepareStatement(
                            "SELECT RELEASE_LOCK('parking_kaboss_campus_map_layout')");
                            ResultSet results = statement.executeQuery()) {
                        if (!results.next() || results.getInt(1) != 1) {
                            throw new SQLException("Unable to release the campus map update lock.");
                        }
                    }
                }
            }
        }
    }

    private void inTransaction(SqlWork work) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection()) {
            boolean previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                work.run(connection);
                connection.commit();
            } catch (SQLException | RuntimeException ex) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    ex.addSuppressed(rollbackError);
                }
                throw ex;
            } finally {
                connection.setAutoCommit(previousAutoCommit);
            }
        }
    }

    @FunctionalInterface
    interface ParkingStateConnectionProvider {
        Connection open() throws SQLException;
    }

    @FunctionalInterface
    private interface SqlWork {
        void run(Connection connection) throws SQLException;
    }

    public static final class ParkingStateSnapshot {
        private final List<ParkingSlot> slots;
        private final List<Reservation> reservations;
        private final List<ParkingRecord> records;

        public ParkingStateSnapshot(List<ParkingSlot> slots, List<Reservation> reservations,
                List<ParkingRecord> records) {
            this.slots = copySlots(slots);
            this.reservations = copyReservations(reservations);
            this.records = copyRecords(records);
        }

        public List<ParkingSlot> getSlots() {
            return copySlots(slots);
        }

        public List<Reservation> getReservations() {
            return copyReservations(reservations);
        }

        public List<ParkingRecord> getRecords() {
            return copyRecords(records);
        }

        private static List<ParkingSlot> copySlots(List<ParkingSlot> source) {
            List<ParkingSlot> copies = new ArrayList<>();
            for (ParkingSlot slot : source)
                copies.add(slot.copy());
            return Collections.unmodifiableList(copies);
        }

        private static List<Reservation> copyReservations(List<Reservation> source) {
            List<Reservation> copies = new ArrayList<>();
            for (Reservation reservation : source)
                copies.add(reservation.copy());
            return Collections.unmodifiableList(copies);
        }

        private static List<ParkingRecord> copyRecords(List<ParkingRecord> source) {
            List<ParkingRecord> copies = new ArrayList<>();
            for (ParkingRecord record : source)
                copies.add(record.copy());
            return Collections.unmodifiableList(copies);
        }
    }

    public static final class SlotManagementException extends SQLException {
        private static final long serialVersionUID = 1L;

        private SlotManagementException(String message) {
            super(message);
        }
    }

    public static final class AccountRecord {
        private final String userId;
        private final String username;
        private final String passwordHash;
        private final UserType userType;
        private final String fullName;
        private final String profileInfo;
        private final LocalDateTime registeredAt;
        private final String registrationStatus;
        private final String registrationRejectionReason;
        private final String studentNumber;
        private final String courseYear;
        private final String personnelNumber;
        private final String department;

        private AccountRecord(String userId, String username, String passwordHash, UserType userType,
                String fullName, String profileInfo, LocalDateTime registeredAt,
                String registrationStatus, String registrationRejectionReason,
                String studentNumber, String courseYear, String personnelNumber,
                String department) {
            this.userId = userId;
            this.username = username;
            this.passwordHash = passwordHash;
            this.userType = userType;
            this.fullName = fullName;
            this.profileInfo = profileInfo;
            this.registeredAt = registeredAt;
            this.registrationStatus = registrationStatus;
            this.registrationRejectionReason = registrationRejectionReason;
            this.studentNumber = studentNumber;
            this.courseYear = courseYear;
            this.personnelNumber = personnelNumber;
            this.department = department;
        }

        public String getUserId() {
            return userId;
        }

        public String getUsername() {
            return username;
        }

        public String getPasswordHash() {
            return passwordHash;
        }

        public UserType getUserType() {
            return userType;
        }

        public String getFullName() {
            return fullName;
        }

        public String getProfileInfo() {
            return profileInfo;
        }

        public LocalDateTime getRegisteredAt() {
            return registeredAt;
        }

        public String getRegistrationStatus() {
            return registrationStatus;
        }

        public String getRegistrationRejectionReason() {
            return registrationRejectionReason;
        }

        public String getStudentNumber() {
            return studentNumber;
        }

        public String getCourseYear() {
            return courseYear;
        }

        public String getPersonnelNumber() {
            return personnelNumber;
        }

        public String getDepartment() {
            return department;
        }
    }

    public String assignSlotToUser(String slotNumber, String userId, String vehicleId, String adminId) throws SQLException {
        if (slotNumber == null || slotNumber.isBlank()
                || userId == null || userId.isBlank()
                || adminId == null || adminId.isBlank()) {
            return "Slot, user, and administrator are required.";
        }
        if (vehicleId == null || vehicleId.isBlank()) {
            return "Select an approved, unexpired vehicle for this user.";
        }
        String normalizedSlot = slotNumber.trim().toUpperCase(java.util.Locale.ROOT);
        String cleanUserId = userId.trim();
        String cleanVehicleId = vehicleId.trim();
        String[] result = { "OK" };
        inTransaction(connection -> {
            try {
                lockApprovedParkingAdministrator(connection, adminId);
            } catch (SlotManagementException ex) {
                result[0] = ex.getMessage();
                return;
            }

            String userRole;
            String accountStatus;
            try (PreparedStatement userStmt = connection.prepareStatement(
                    "SELECT user_role, registration_status FROM user_accounts WHERE user_id = ? FOR UPDATE")) {
                userStmt.setString(1, cleanUserId);
                try (ResultSet rows = userStmt.executeQuery()) {
                    if (!rows.next()) {
                        result[0] = "User account not found.";
                        return;
                    }
                    userRole = rows.getString("user_role");
                    accountStatus = rows.getString("registration_status");
                }
            }
            if (!"STUDENT".equals(userRole) && !"SCHOOL_PERSONNEL".equals(userRole)) {
                result[0] = "Only Students and School Personnel can be assigned to zone slots.";
                return;
            }
            if (!"APPROVED".equalsIgnoreCase(accountStatus)) {
                result[0] = "User account is not approved.";
                return;
            }

            String slotType;
            String zoneType;
            try (PreparedStatement slotStmt = connection.prepareStatement(
                    "SELECT slot_type, zone_type, is_active FROM parking_slots WHERE slot_number = ? FOR UPDATE")) {
                slotStmt.setString(1, normalizedSlot);
                try (ResultSet rows = slotStmt.executeQuery()) {
                    if (!rows.next()) {
                        result[0] = "Slot not found.";
                        return;
                    }
                    if (!rows.getBoolean("is_active")) {
                        result[0] = "Slot is inactive.";
                        return;
                    }
                    slotType = rows.getString("slot_type");
                    zoneType = rows.getString("zone_type");
                }
            }
            String expectedZone = "STUDENT".equals(userRole) ? "Student" : "School Personnel";
            if (!expectedZone.equalsIgnoreCase(zoneType)) {
                result[0] = "Selected user role cannot be assigned to a " + zoneType + " slot.";
                return;
            }

            String plateNumber;
            String vehicleType;
            String vehicleStatus;
            Date expirationDate;
            try (PreparedStatement vehicleStmt = connection.prepareStatement(
                    "SELECT owner_id, plate_number, vehicle_type, registration_status, expiration_date "
                            + "FROM vehicles WHERE vehicle_id = ? FOR UPDATE")) {
                vehicleStmt.setString(1, cleanVehicleId);
                try (ResultSet rows = vehicleStmt.executeQuery()) {
                    if (!rows.next()) {
                        result[0] = "Vehicle record not found.";
                        return;
                    }
                    if (!cleanUserId.equals(rows.getString("owner_id"))) {
                        result[0] = "Vehicle does not belong to the selected user.";
                        return;
                    }
                    plateNumber = rows.getString("plate_number");
                    vehicleType = rows.getString("vehicle_type");
                    vehicleStatus = rows.getString("registration_status");
                    expirationDate = rows.getDate("expiration_date");
                }
            }
            if (!"APPROVED".equalsIgnoreCase(vehicleStatus)
                    || expirationDate == null || expirationDate.toLocalDate().isBefore(LocalDate.now())) {
                result[0] = "Vehicle registration is not approved or has expired.";
                return;
            }
            if (!isVehicleCompatibleWithSlotType(vehicleType, slotType)) {
                result[0] = "Vehicle type (" + vehicleType + ") is not compatible with slot type (" + slotType + ").";
                return;
            }

            try (PreparedStatement activeUserSession = connection.prepareStatement(
                    "SELECT record_id FROM parking_records WHERE user_id = ? AND exit_time IS NULL LIMIT 1 FOR UPDATE")) {
                activeUserSession.setString(1, cleanUserId);
                try (ResultSet rows = activeUserSession.executeQuery()) {
                    if (rows.next()) {
                        result[0] = "This account already has an active parking session.";
                        return;
                    }
                }
            }

            try (PreparedStatement activeSlotRecord = connection.prepareStatement(
                    "SELECT record_id FROM parking_records WHERE slot_number = ? AND exit_time IS NULL LIMIT 1 FOR UPDATE")) {
                activeSlotRecord.setString(1, normalizedSlot);
                try (ResultSet rows = activeSlotRecord.executeQuery()) {
                    if (rows.next()) {
                        result[0] = "Slot is already occupied.";
                        return;
                    }
                }
            }

            try (PreparedStatement activeSlotReservation = connection.prepareStatement(
                    "SELECT reservation_id FROM reservations WHERE slot_number = ? "
                            + "AND reservation_status IN ('APPROVED', 'ARRIVED') "
                            + "AND (reservation_status = 'ARRIVED' OR end_at IS NULL OR end_at > CURRENT_TIMESTAMP(6)) "
                            + "LIMIT 1 FOR UPDATE")) {
                activeSlotReservation.setString(1, normalizedSlot);
                try (ResultSet rows = activeSlotReservation.executeQuery()) {
                    if (rows.next()) {
                        result[0] = "Slot is currently reserved.";
                        return;
                    }
                }
            }

            try (PreparedStatement insertRecord = connection.prepareStatement(
                    "INSERT INTO parking_records (record_id, user_id, vehicle_id, reservation_id, "
                            + "slot_number, plate_number_snapshot, entry_time, exit_time, visitor_id_surrendered) "
                            + "VALUES (?, ?, ?, NULL, ?, ?, CURRENT_TIMESTAMP(6), NULL, FALSE)")) {
                insertRecord.setString(1, newId("REC-"));
                insertRecord.setString(2, cleanUserId);
                insertRecord.setString(3, cleanVehicleId);
                insertRecord.setString(4, normalizedSlot);
                insertRecord.setString(5, plateNumber);
                insertRecord.executeUpdate();
            }
        });
        return result[0];
    }

    private static boolean isVehicleCompatibleWithSlotType(String vehicleType, String slotType) {
        String v = vehicleType == null ? "" : vehicleType.trim().toLowerCase(java.util.Locale.ROOT);
        String s = slotType == null ? "" : slotType.trim().toLowerCase(java.util.Locale.ROOT);
        boolean twoWheelerVehicle = "motorcycle".equals(v) || "motorbike".equals(v);
        boolean fourWheelerVehicle = "car".equals(v) || "sedan".equals(v) || "suv".equals(v) || "van".equals(v);
        boolean twoWheelerSlot = "motorcycle".equals(s) || "2-wheeler".equals(s) || "two-wheeler".equals(s);
        boolean fourWheelerSlot = "standard".equals(s) || "pwd".equals(s) || "car".equals(s)
                || "4-wheeler".equals(s) || "four-wheeler".equals(s);
        return (twoWheelerVehicle && twoWheelerSlot) || (fourWheelerVehicle && fourWheelerSlot);
    }

    public Student findStudentById(String studentNumber) throws SQLException {
        String sql = "SELECT sp.student_number, sp.user_id, sp.course_year, ua.full_name, ua.username "
                + "FROM student_profiles sp JOIN user_accounts ua ON ua.user_id = sp.user_id "
                + "WHERE sp.student_number = ?";
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, studentNumber);
            try (ResultSet results = statement.executeQuery()) {
                if (results.next()) {
                    return new Student(results.getString("student_number"), results.getString("user_id"),
                            results.getString("course_year"), results.getString("full_name"), results.getString("username"));
                }
            }
        }
        return null;
    }

    public SchoolPersonnel findPersonnelById(String personnelNumber) throws SQLException {
        String sql = "SELECT pp.personnel_number, pp.user_id, pp.department, ua.full_name, ua.username "
                + "FROM personnel_profiles pp JOIN user_accounts ua ON ua.user_id = pp.user_id "
                + "WHERE pp.personnel_number = ?";
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, personnelNumber);
            try (ResultSet results = statement.executeQuery()) {
                if (results.next()) {
                    return new SchoolPersonnel(results.getString("personnel_number"), results.getString("user_id"),
                            results.getString("department"), results.getString("full_name"), results.getString("username"));
                }
            }
        }
        return null;
    }

    public void logAdminActivity(String adminId, String action, String target, String details, String status) throws SQLException {
        String sql = "INSERT INTO admin_activity_log (admin_id, action, target, details, status, created_at) "
                + "VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP(6))";
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, adminId);
            statement.setString(2, truncate(action, 80));
            statement.setString(3, truncate(target, 150));
            statement.setString(4, truncate(details, 1000));
            statement.setString(5, truncate(status, 255));
            statement.executeUpdate();
        }
    }

    public List<model.AdminActivityLog> getAdminActivityLog(int limit) throws SQLException {
        String sql = "SELECT admin_id, action, target, details, status, created_at FROM admin_activity_log "
                + "ORDER BY created_at DESC, log_id DESC LIMIT ?";
        List<model.AdminActivityLog> logs = new ArrayList<>();
        try (Connection connection = DatabaseConnection.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, Math.max(1, limit));
            try (ResultSet results = statement.executeQuery()) {
                while (results.next()) {
                    logs.add(new model.AdminActivityLog(
                            localDateTime(results, "created_at"),
                            results.getString("action"),
                            results.getString("target"),
                            results.getString("details"),
                            results.getString("status")
                    ));
                }
            }
        }
        return logs;
    }

    private static String truncate(String value, int maxLength) {
        if (value == null) return "";
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }
}
