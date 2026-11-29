package database;

import model.ParkingSlot;
import model.UserType;
import security.PasswordHasher;
import service.ParkingService;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/** Opt-in MySQL slot-management tests; all setup and writes are restricted to parking_kaboss_test. */
public final class ParkingSlotPersistenceIntegrationTest {
    private static final String TEST_DATABASE = "parking_kaboss_test";
    private static final String TEST_PASSWORD = "ParkingTest!Pass1";
    private static final AccountRepository REPOSITORY = new AccountRepository();

    private ParkingSlotPersistenceIntegrationTest() { }

    public static void main(String[] args) throws Exception {
        requireTestDatabaseUrl();
        initializeTestSchema();
        Fixture administrator = createFixture(UserType.PARKING_ADMINISTRATOR);
        Fixture visitor = createFixture(UserType.VISITOR);

        testSlotLifecycleAndRestart(administrator);
        testReservationDeletionProtection(administrator, visitor);
        testParkingRecordDeletionProtection(administrator, visitor);
        testAuthorization(administrator, visitor);
        System.out.println("PASS: isolated MySQL parking slot persistence integration tests.");
    }

    private static void requireTestDatabaseUrl() {
        String url = System.getenv("PARKING_DB_URL");
        if (url == null || !url.matches("^jdbc:mysql://[^/]+/" + TEST_DATABASE + "(?:\\?.*)?$")) {
            throw new IllegalStateException("PARKING_DB_URL must target the isolated "
                    + TEST_DATABASE + " database.");
        }
    }

    private static void initializeTestSchema() throws Exception {
        String testUrl = System.getenv("PARKING_DB_URL");
        String serverUrl = testUrl.replaceFirst("/" + TEST_DATABASE + "(?=\\?|$)", "");
        String user = System.getenv("PARKING_DB_USER");
        String password = System.getenv("PARKING_DB_PASSWORD");
        String schema = Files.readString(Path.of("database", "parking_kaboss_schema.sql"),
                StandardCharsets.UTF_8);
        if (!schema.contains("CREATE DATABASE IF NOT EXISTS parking_kaboss")
                || !schema.contains("USE parking_kaboss;")) {
            throw new IllegalStateException("The expected Parking-ka-BOSS schema setup was not found.");
        }
        schema = schema.replace("CREATE DATABASE IF NOT EXISTS parking_kaboss",
                        "CREATE DATABASE IF NOT EXISTS " + TEST_DATABASE)
                .replace("USE parking_kaboss;", "USE " + TEST_DATABASE + ";");
        try (Connection connection = DriverManager.getConnection(serverUrl, user, password);
             Statement statement = connection.createStatement()) {
            for (String sql : schema.split(";")) {
                if (!sql.isBlank()) statement.execute(sql.trim());
            }
        }
    }

    private static void testSlotLifecycleAndRestart(Fixture administrator) throws Exception {
        String slotNumber = unusedStudentSlot();
        ParkingService service = administratorService(administrator);
        require("OK".equals(service.addSlot(slotNumber, "Standard", "Student")),
                "Administrator could not add a parking slot.");
        requireSlot(slotNumber, "Standard", "Student");

        require("OK".equals(service.updateSlot(slotNumber, "Motorcycle", "Student")),
                "Administrator could not update a parking slot.");
        requireSlot(slotNumber, "Motorcycle", "Student");

        ParkingService restartedService = administratorService(administrator);
        ParkingSlot restored = restartedService.findSlot(slotNumber);
        require(restored != null && "Motorcycle".equals(restored.getSlotType())
                        && "Student".equals(restored.getZoneType()) && restored.isActive(),
                "Updated slot details did not restore after service restart.");
        require("OK".equals(restartedService.deleteSlot(slotNumber)),
                "Administrator could not delete an unreferenced parking slot.");
        require(!slotExists(slotNumber), "Deleted slot remained in MySQL.");

        ParkingService afterDeletion = administratorService(administrator);
        require(afterDeletion.findSlot(slotNumber) == null,
                "Deleted slot restored after service restart.");
    }

    private static void testReservationDeletionProtection(Fixture administrator, Fixture visitor)
            throws Exception {
        String slotNumber = unusedStudentSlot();
        ParkingService service = administratorService(administrator);
        require("OK".equals(service.addSlot(slotNumber, "Standard", "Student")),
                "Could not create slot for reservation protection test.");
        String reservationId = "IT-RES-" + UUID.randomUUID().toString().replace("-", "");
        insertReservation(reservationId, slotNumber, visitor, "PENDING");
        try {
            ParkingService serviceWithReservation = administratorService(administrator);
            String result = serviceWithReservation.deleteSlot(slotNumber);
            require(result.contains("active reservation"),
                    "Deletion of a slot with an active reservation was not rejected.");
            require(slotExists(slotNumber), "Active reservation rejection removed the slot.");

            boolean repositoryRejectedUpdate = false;
            try {
                REPOSITORY.updateParkingSlot(slotNumber, "Motorcycle", "Student", administrator.userId);
            } catch (AccountRepository.SlotManagementException expected) {
                repositoryRejectedUpdate = expected.getMessage().contains("active reservation");
            }
            require(repositoryRejectedUpdate,
                    "Repository accepted an update that conflicts with an active reservation.");
        } finally {
            deleteReservation(reservationId);
        }

        ParkingService afterReservation = administratorService(administrator);
        require("OK".equals(afterReservation.deleteSlot(slotNumber)),
                "Slot could not be deleted after its test reservation was removed.");

        String historicalSlot = unusedStudentSlot();
        ParkingService historicalService = administratorService(administrator);
        require("OK".equals(historicalService.addSlot(historicalSlot, "Standard", "Student")),
                "Could not create slot for reservation-history test.");
        String completedReservationId = "IT-RES-" + UUID.randomUUID().toString().replace("-", "");
        insertReservation(completedReservationId, historicalSlot, visitor, "COMPLETED");
        try {
            String result = historicalService.deleteSlot(historicalSlot);
            require(result.contains("reservation history"),
                    "Deletion of a slot with reservation history was not rejected.");
            require(slotExists(historicalSlot), "Reservation-history rejection removed the slot.");
        } finally {
            deleteReservation(completedReservationId);
        }
        require("OK".equals(administratorService(administrator).deleteSlot(historicalSlot)),
                "Slot could not be deleted after its test reservation history was removed.");
    }

    private static void testParkingRecordDeletionProtection(Fixture administrator, Fixture visitor)
            throws Exception {
        String slotNumber = unusedStudentSlot();
        ParkingService service = administratorService(administrator);
        require("OK".equals(service.addSlot(slotNumber, "Standard", "Student")),
                "Could not create slot for parking-record protection test.");
        String recordId = "IT-REC-" + UUID.randomUUID().toString().replace("-", "");
        insertActiveParkingRecord(recordId, slotNumber, visitor);
        try {
            boolean repositoryRejectedDelete = false;
            try {
                REPOSITORY.deleteParkingSlot(slotNumber, administrator.userId);
            } catch (AccountRepository.SlotManagementException expected) {
                repositoryRejectedDelete = expected.getMessage().contains("active");
            }
            require(repositoryRejectedDelete,
                    "Repository accepted deletion of a slot with an active parking record.");
            require(slotExists(slotNumber), "Active parking record rejection removed the slot.");

            String result = administratorService(administrator).deleteSlot(slotNumber);
            require(result.contains("active reservation"),
                    "Service did not protect a slot with an active parking record.");
        } finally {
            deleteParkingRecord(recordId);
        }
        require("OK".equals(administratorService(administrator).deleteSlot(slotNumber)),
                "Slot could not be deleted after its active parking record was removed.");
    }

    private static void testAuthorization(Fixture administrator, Fixture visitor) throws Exception {
        String slotNumber = unusedStudentSlot();
        require("OK".equals(administratorService(administrator).addSlot(
                        slotNumber, "Standard", "Student")),
                "Could not create slot for authorization test.");
        ParkingService visitorService = new ParkingService();
        require(visitorService.login(visitor.username, TEST_PASSWORD, UserType.VISITOR) != null,
                "Test Visitor could not log in.");

        require(visitorService.addSlot(unusedStudentSlot(), "Standard", "Student")
                        .startsWith("Only Parking Administrators"),
                "Non-Administrator service call added a slot.");
        require(visitorService.updateSlot(slotNumber, "Motorcycle", "Student")
                        .startsWith("Only Parking Administrators"),
                "Non-Administrator service call updated a slot.");
        require(visitorService.deleteSlot(slotNumber).startsWith("Only Parking Administrators"),
                "Non-Administrator service call deleted a slot.");

        String unauthorizedSlot = unusedStudentSlot();
        requireRepositoryAuthorizationFailure(() ->
                REPOSITORY.createParkingSlot(
                        new ParkingSlot(unauthorizedSlot, "Standard", "Student", true), visitor.userId));
        requireRepositoryAuthorizationFailure(() ->
                REPOSITORY.updateParkingSlot(slotNumber, "Motorcycle", "Student", visitor.userId));
        requireRepositoryAuthorizationFailure(() ->
                REPOSITORY.deleteParkingSlot(slotNumber, visitor.userId));
        require(!slotExists(unauthorizedSlot), "Unauthorized repository call inserted a slot.");
        requireSlot(slotNumber, "Standard", "Student");

        require("OK".equals(administratorService(administrator).deleteSlot(slotNumber)),
                "Administrator could not clean up authorization-test slot.");
    }

    private static void requireRepositoryAuthorizationFailure(SqlOperation operation) throws Exception {
        try {
            operation.run();
            throw new AssertionError("Repository accepted a non-Administrator slot operation.");
        } catch (AccountRepository.SlotManagementException expected) {
            require(expected.getMessage().contains("Administrator"),
                    "Repository returned an unexpected authorization error.");
        }
    }

    private static Fixture createFixture(UserType role) throws Exception {
        String userId = AccountRepository.newId("IT-");
        String username = "it_" + UUID.randomUUID().toString().replace("-", "");
        String fullName = "Integration Test " + role.getLabel();
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "INSERT INTO user_accounts (user_id, username, password_hash, user_role, full_name, "
                             + "profile_info, registration_status) VALUES (?, ?, ?, ?, ?, '', 'APPROVED')")) {
            statement.setString(1, userId);
            statement.setString(2, username);
            statement.setString(3, PasswordHasher.hash(TEST_PASSWORD));
            statement.setString(4, role.name());
            statement.setString(5, fullName);
            statement.executeUpdate();
        }
        return new Fixture(userId, username, fullName);
    }

    private static ParkingService administratorService(Fixture administrator) {
        ParkingService service = new ParkingService();
        require(service.login(administrator.username, TEST_PASSWORD,
                        UserType.PARKING_ADMINISTRATOR) != null,
                "Administrator test account could not log in.");
        return service;
    }

    private static String unusedStudentSlot() throws SQLException {
        for (int attempt = 0; attempt < 200; attempt++) {
            int number = ThreadLocalRandom.current().nextInt(5, 100);
            String slotNumber = "S-" + String.format(Locale.ROOT, "%02d", number);
            if (!slotExists(slotNumber)) return slotNumber;
        }
        throw new IllegalStateException("No unused Student slot name is available in the test database.");
    }

    private static void requireSlot(String slotNumber, String slotType, String zoneType) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT slot_type, zone_type, is_active FROM parking_slots WHERE slot_number = ?")) {
            statement.setString(1, slotNumber);
            try (ResultSet results = statement.executeQuery()) {
                require(results.next(), "Parking slot was not persisted.");
                require(slotType.equals(results.getString("slot_type")), "Persisted slot type did not match.");
                require(zoneType.equals(results.getString("zone_type")), "Persisted slot zone did not match.");
                require(results.getBoolean("is_active"), "Newly managed slot should remain active.");
            }
        }
    }

    private static boolean slotExists(String slotNumber) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT 1 FROM parking_slots WHERE slot_number = ?")) {
            statement.setString(1, slotNumber);
            try (ResultSet results = statement.executeQuery()) {
                return results.next();
            }
        }
    }

    private static void insertReservation(String reservationId, String slotNumber, Fixture visitor,
                                          String status) throws SQLException {
        LocalDateTime start = LocalDateTime.now().plusDays(2).withNano(0);
        LocalDateTime end = start.plusHours(1);
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "INSERT INTO reservations (reservation_id, requester_id, requester_role, requester_name, "
                             + "plate_number, vehicle_type, slot_number, start_at, end_at, reservation_status) "
                             + "VALUES (?, ?, 'VISITOR', ?, 'TESTPLATE', 'Car', ?, ?, ?, ?)")) {
            statement.setString(1, reservationId);
            statement.setString(2, visitor.userId);
            statement.setString(3, visitor.fullName);
            statement.setString(4, slotNumber);
            if ("COMPLETED".equals(status)) {
                statement.setTimestamp(5, Timestamp.valueOf(start.minusDays(3)));
                statement.setTimestamp(6, Timestamp.valueOf(start.minusDays(3).plusHours(1)));
            } else {
                statement.setTimestamp(5, Timestamp.valueOf(start));
                statement.setTimestamp(6, Timestamp.valueOf(end));
            }
            statement.setString(7, status);
            statement.executeUpdate();
        }
    }

    private static void insertActiveParkingRecord(String recordId, String slotNumber, Fixture visitor)
            throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "INSERT INTO parking_records (record_id, user_id, slot_number, plate_number_snapshot, "
                             + "entry_time, exit_time, visitor_id_surrendered) "
                             + "VALUES (?, ?, ?, 'TESTPLATE', CURRENT_TIMESTAMP(6), NULL, FALSE)")) {
            statement.setString(1, recordId);
            statement.setString(2, visitor.userId);
            statement.setString(3, slotNumber);
            statement.executeUpdate();
        }
    }

    private static void deleteReservation(String reservationId) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "DELETE FROM reservations WHERE reservation_id = ?")) {
            statement.setString(1, reservationId);
            statement.executeUpdate();
        }
    }

    private static void deleteParkingRecord(String recordId) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "DELETE FROM parking_records WHERE record_id = ?")) {
            statement.setString(1, recordId);
            statement.executeUpdate();
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    @FunctionalInterface
    private interface SqlOperation {
        void run() throws Exception;
    }

    private static final class Fixture {
        private final String userId;
        private final String username;
        private final String fullName;

        private Fixture(String userId, String username, String fullName) {
            this.userId = userId;
            this.username = username;
            this.fullName = fullName;
        }
    }
}
