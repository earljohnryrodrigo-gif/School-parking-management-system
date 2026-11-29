package database;

import model.Reservation;
import model.ParkingRecord;
import model.ParkingSlot;
import model.UserType;
import model.Vehicle;
import model.VehicleApplication;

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
import java.util.List;
import java.util.UUID;

/** Database operations for account and initial-registration workflows. */
public final class AccountRepository {
    private static final DateTimeFormatter RESERVATION_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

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
            while (results.next()) accounts.add(mapAccount(results));
        }
        return accounts;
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
                                          String fullName, String vehicleType, String plateNumber,
                                          String purpose, LocalDate requestedDate,
                                          String reservationId) throws SQLException {
        inTransaction(connection -> {
            insertAccount(connection, userId, username, passwordHash, "VISITOR", fullName,
                    "Visitor", "APPROVED");
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO reservations (reservation_id, requester_id, requester_role, requester_name, "
                            + "plate_number, vehicle_type, visit_purpose, requested_date, reservation_status) "
                            + "VALUES (?, ?, 'VISITOR', ?, ?, ?, ?, ?, 'PENDING')")) {
                statement.setString(1, reservationId);
                statement.setString(2, userId);
                statement.setString(3, fullName);
                statement.setString(4, plateNumber);
                statement.setString(5, vehicleType);
                statement.setString(6, purpose);
                statement.setDate(7, Date.valueOf(requestedDate));
                statement.executeUpdate();
            }
        });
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
        boolean[] created = {false};
        inTransaction(connection -> {
            lockVisitorAccount(connection, requesterId);
            if (hasActiveVisitorReservation(connection, requesterId)) return;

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

    public void updateVisitorReservation(Reservation reservation) throws SQLException {
        validateVisitorReservation(reservation);
        inTransaction(connection -> {
            lockVisitorAccount(connection, reservation.getRequesterId());
            updateVisitorReservation(connection, reservation);
        });
    }

    public void updateVisitorReservation(Reservation reservation, ParkingSlot slot) throws SQLException {
        validateVisitorReservation(reservation);
        if (slot == null || !"Visitor".equalsIgnoreCase(slot.getZoneType())
                || !slot.getSlotNumber().equals(reservation.getSlotNumber())) {
            throw new IllegalArgumentException("The assigned Visitor slot must match the reservation.");
        }
        inTransaction(connection -> {
            lockVisitorAccount(connection, reservation.getRequesterId());
            ensureVisitorSlotExists(connection, slot);
            requireVisitorReservationStatus(connection, reservation, "PENDING");
            ensureNoActiveParkingRecord(connection, slot.getSlotNumber());
            ensureNoActiveReservation(connection, slot.getSlotNumber(), reservation.getReservationId());
            updateVisitorReservation(connection, reservation);
        });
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
            if (ex.getErrorCode() != 1062) throw ex;
        }

        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT slot_type, zone_type, is_active FROM parking_slots WHERE slot_number = ? FOR UPDATE")) {
            statement.setString(1, slot.getSlotNumber());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()
                        || !slot.getSlotType().equalsIgnoreCase(result.getString("slot_type"))
                        || !"Visitor".equalsIgnoreCase(result.getString("zone_type"))
                        || !result.getBoolean("is_active")) {
                    throw new SQLException("The assigned Visitor slot is missing, inactive, or has conflicting database details.");
                }
            }
        }
    }

    private void updateVisitorReservation(Connection connection, Reservation reservation) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE reservations SET reservation_status = ?, slot_number = ?, start_at = ?, end_at = ?, "
                        + "rejection_reason = ?, arrived_at = ?, departed_at = ?, no_show_at = ? "
                        + "WHERE reservation_id = ? AND requester_id = ? AND requester_role = 'VISITOR'")) {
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
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Visitor reservation was not found for status update.");
            }
        }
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
                if (!results.next()) throw new SQLException("School Personnel account was not found.");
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
            if (exceptReservationId != null) statement.setString(2, exceptReservationId);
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
            if (exceptReservationId != null) statement.setString(parameter++, exceptReservationId);
            statement.setString(parameter++, reservation.getRequesterId());
            statement.setString(parameter, reservation.getSlotNumber());
            try (ResultSet results = statement.executeQuery()) {
                if (results.next()) throw new SQLException("A conflicting Personnel reservation already exists.");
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
                while (results.next()) vehicles.add(mapVehicle(results));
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
            while (results.next()) vehicles.add(mapVehicle(results));
        }
        return vehicles;
    }

    public List<VehicleApplication> findApplicationsForOwner(String ownerId) throws SQLException {
        return findApplications(applicationSelect() + " WHERE va.owner_id = ? ORDER BY va.submitted_at", ownerId);
    }

    public List<VehicleApplication> findAllApplications() throws SQLException {
        return findApplications(applicationSelect() + " ORDER BY va.submitted_at", null);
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
                while (results.next()) reservations.add(mapReservation(results));
            }
        }
        return reservations;
    }

    public List<Reservation> findAllReservations() throws SQLException {
        String sql = "SELECT reservation_id, requester_id, requester_name, requester_role, slot_number, "
                + "start_at, end_at, reservation_status, vehicle_id, plate_number, vehicle_type, "
                + "visit_purpose, requested_date, rejection_reason, arrived_at, departed_at, no_show_at "
                + "FROM reservations ORDER BY requested_date, reservation_id";
        List<Reservation> reservations = new ArrayList<>();
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet results = statement.executeQuery()) {
            while (results.next()) reservations.add(mapReservation(results));
        }
        return reservations;
    }

    public List<ParkingSlot> findAllParkingSlots() throws SQLException {
        String sql = "SELECT slot_number, slot_type, zone_type, is_active FROM parking_slots ORDER BY slot_number";
        List<ParkingSlot> slots = new ArrayList<>();
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql);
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
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet results = statement.executeQuery()) {
            while (results.next()) records.add(mapParkingRecord(results));
        }
        return records;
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

    public void createParkingRecord(ParkingRecord record) throws SQLException {
        inTransaction(connection -> {
            lockActiveParkingSlot(connection, record.getSlotNumber());
            ensureNoActiveParkingRecord(connection, record.getSlotNumber());
            ensureNoActiveReservation(connection, record.getSlotNumber());
            insertParkingRecord(connection, record);
        });
    }

    public void recordVisitorArrival(Reservation reservation, ParkingRecord record) throws SQLException {
        validateVisitorReservation(reservation);
        if (record == null || !reservation.getReservationId().equals(record.getReservationId())
                || !reservation.getRequesterId().equals(record.getVisitorId())
                || !reservation.getSlotNumber().equals(record.getSlotNumber())) {
            throw new IllegalArgumentException("The Visitor parking record must match its reservation.");
        }
        inTransaction(connection -> {
            lockVisitorAccount(connection, reservation.getRequesterId());
            lockActiveParkingSlot(connection, reservation.getSlotNumber());
            requireVisitorReservationState(connection, reservation, "APPROVED");
            ensureNoActiveParkingRecord(connection, reservation.getSlotNumber());
            insertParkingRecord(connection, record);
            updateVisitorReservation(connection, reservation);
        });
    }

    public void recordVisitorDeparture(Reservation reservation, String recordId,
                                      LocalDateTime exitTime) throws SQLException {
        validateVisitorReservation(reservation);
        if (recordId == null || exitTime == null) {
            throw new IllegalArgumentException("A parking record and departure time are required.");
        }
        inTransaction(connection -> {
            lockVisitorAccount(connection, reservation.getRequesterId());
            lockActiveParkingSlot(connection, reservation.getSlotNumber());
            requireVisitorReservationState(connection, reservation, "ARRIVED");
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
            updateVisitorReservation(connection, reservation);
        });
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
                if (!results.next()) throw new SQLException("The parking slot does not exist or is inactive.");
            }
        }
    }

    private void ensureNoActiveParkingRecord(Connection connection, String slotNumber) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT record_id FROM parking_records WHERE slot_number = ? AND exit_time IS NULL "
                        + "LIMIT 1 FOR UPDATE")) {
            statement.setString(1, slotNumber);
            try (ResultSet results = statement.executeQuery()) {
                if (results.next()) throw new SQLException("The parking slot already has an active parking record.");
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
            if (exceptReservationId != null) statement.setString(2, exceptReservationId);
            try (ResultSet results = statement.executeQuery()) {
                if (results.next()) throw new SQLException("The parking slot is reserved.");
            }
        }
    }

    private void requireVisitorReservationState(Connection connection, Reservation reservation,
                                                String expectedState) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT reservation_status, slot_number FROM reservations WHERE reservation_id = ? "
                        + "AND requester_id = ? AND requester_role = 'VISITOR' FOR UPDATE")) {
            statement.setString(1, reservation.getReservationId());
            statement.setString(2, reservation.getRequesterId());
            try (ResultSet results = statement.executeQuery()) {
                if (!results.next() || !expectedState.equals(results.getString("reservation_status"))
                        || !reservation.getSlotNumber().equals(results.getString("slot_number"))) {
                    throw new SQLException("The Visitor reservation status or assigned slot changed.");
                }
            }
        }
    }

    private void requireVisitorReservationStatus(Connection connection, Reservation reservation,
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
                if (!lockAcquired) throw new SQLException("Could not acquire the Administrator bootstrap lock.");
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
        final String[] result = {"NOT_FOUND"};
        inTransaction(connection -> {
            String accountId = null;
            try (PreparedStatement account = connection.prepareStatement(
                    "SELECT user_id, registration_status FROM user_accounts "
                            + "WHERE username = ? AND user_role IN ('STUDENT', 'SCHOOL_PERSONNEL') FOR UPDATE")) {
                account.setString(1, username);
                try (ResultSet rows = account.executeQuery()) {
                    if (!rows.next()) return;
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
            if (parameter != null) statement.setString(1, parameter);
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
                if (!results.next()) throw new SQLException("Visitor account was not found.");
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
        if (value == null) statement.setNull(parameter, java.sql.Types.TIMESTAMP);
        else statement.setTimestamp(parameter, Timestamp.valueOf(value));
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
    private interface SqlWork {
        void run(Connection connection) throws SQLException;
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

        public String getUserId() { return userId; }
        public String getUsername() { return username; }
        public String getPasswordHash() { return passwordHash; }
        public UserType getUserType() { return userType; }
        public String getFullName() { return fullName; }
        public String getProfileInfo() { return profileInfo; }
        public LocalDateTime getRegisteredAt() { return registeredAt; }
        public String getRegistrationStatus() { return registrationStatus; }
        public String getRegistrationRejectionReason() { return registrationRejectionReason; }
        public String getStudentNumber() { return studentNumber; }
        public String getCourseYear() { return courseYear; }
        public String getPersonnelNumber() { return personnelNumber; }
        public String getDepartment() { return department; }
    }
}
