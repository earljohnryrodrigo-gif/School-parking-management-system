package database;

import model.ParkingSlot;
import model.Reservation;
import model.UserType;
import security.PasswordHasher;
import service.ParkingService;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Opt-in MySQL integration tests; all setup and writes are restricted to parking_kaboss_test. */
public final class ReservationPersistenceIntegrationTest {
    private static final String TEST_DATABASE = "parking_kaboss_test";
    private static final DateTimeFormatter DATE_TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final String TEST_PASSWORD = "ParkingTest!Pass1";
    private static final AccountRepository REPOSITORY = new AccountRepository();

    private ReservationPersistenceIntegrationTest() { }

    public static void main(String[] args) throws Exception {
        requireTestDatabaseUrl();
        initializeTestSchema();
        Fixture administrator = createFixture(UserType.PARKING_ADMINISTRATOR);
        testPersonnelReservationLifecycle(administrator);
        testPersonnelRejection(administrator);
        testPersonnelSingleActiveRequestRule();
        testConcurrentPersonnelRequests();
        testStudentImmediateParkingRestoration();
        System.out.println("PASS: isolated MySQL reservation persistence integration tests.");
    }

    private static void requireTestDatabaseUrl() {
        String url = System.getenv("PARKING_DB_URL");
        if (url == null || !url.matches("^jdbc:mysql://[^/]+/" + TEST_DATABASE + "(?:\\?.*)?$")) {
            throw new IllegalStateException("PARKING_DB_URL must target the isolated " + TEST_DATABASE + " database.");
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

    private static void testPersonnelReservationLifecycle(Fixture administrator) throws Exception {
        Fixture personnel = createFixture(UserType.SCHOOL_PERSONNEL);
        String slotNumber = createSlot("P");
        ParkingService personnelService = new ParkingService();
        require(personnelService.login(personnel.username, TEST_PASSWORD, UserType.SCHOOL_PERSONNEL) != null,
                "Personnel test account could not log in.");
        LocalDateTime start = LocalDateTime.now().plusDays(1).withSecond(0).withNano(0);
        LocalDateTime end = start.plusHours(1);
        require("OK".equals(personnelService.requestReservation(slotNumber, format(start), format(end),
                personnel.vehicleId)), "Personnel request was not accepted.");
        Reservation pending = onlyReservation(personnel.userId);
        require("Pending".equals(pending.getStatus()), "New Personnel reservation was not pending.");

        ParkingService administratorService = administratorService(administrator);
        String approvalResult = administratorService.approveReservation(pending.getReservationId());
        require("OK".equals(approvalResult), "Personnel reservation approval failed: " + approvalResult);
        Reservation approved = onlyReservation(personnel.userId);
        require("Approved".equals(approved.getStatus()), "Approval was not persisted.");
        require(administrator.userId.equals(findAssignedBy(approved.getReservationId())),
                "Administrator attribution was not persisted.");
        require(countParkingRecords(personnel.userId, slotNumber) == 0,
                "Approval created a parking-entry record before vehicle arrival.");

        ParkingService restartedService = new ParkingService();
        require(restartedService.login(personnel.username, TEST_PASSWORD, UserType.SCHOOL_PERSONNEL) != null,
                "Personnel could not log in after service restart.");
        require(slotNumber.equals(restartedService.getAssignedSlotForCurrentUser()),
                "Approved Personnel slot assignment was not restored.");
        ParkingSlot restoredSlot = restartedService.findSlot(slotNumber);
        require(restartedService.classifySlot(restoredSlot) == ParkingService.SlotStatus.RESERVED,
                "Approved reservation was restored as occupied instead of reserved.");
        require("OK".equals(restartedService.releaseSlot(slotNumber)),
                "Personnel reservation release failed.");
        require("Cancelled".equals(onlyReservation(personnel.userId).getStatus()),
                "Pre-start release did not persist the existing cancellation outcome.");
        require(countParkingRecords(personnel.userId, slotNumber) == 0,
                "Reservation release created a parking-entry record.");
    }

    private static void testPersonnelRejection(Fixture administrator) throws Exception {
        Fixture personnel = createFixture(UserType.SCHOOL_PERSONNEL);
        String slotNumber = createSlot("P");
        ParkingService personnelService = new ParkingService();
        require(personnelService.login(personnel.username, TEST_PASSWORD, UserType.SCHOOL_PERSONNEL) != null,
                "Personnel rejection test account could not log in.");
        LocalDateTime start = LocalDateTime.now().plusDays(2).withSecond(0).withNano(0);
        require("OK".equals(personnelService.requestReservation(slotNumber, format(start),
                format(start.plusHours(1)), personnel.vehicleId)), "Personnel rejection request was not accepted.");
        String reservationId = onlyReservation(personnel.userId).getReservationId();

        ParkingService administratorService = administratorService(administrator);
        require("OK".equals(administratorService.rejectReservation(reservationId, "Test rejection reason")),
                "Personnel reservation rejection failed.");
        Reservation rejected = onlyReservation(personnel.userId);
        require("Rejected".equals(rejected.getStatus()), "Rejection status was not persisted.");
        require("Test rejection reason".equals(rejected.getRejectionReason()),
                "Rejection reason was not persisted.");
    }

    private static void testConcurrentPersonnelRequests() throws Exception {
        Fixture first = createFixture(UserType.SCHOOL_PERSONNEL);
        Fixture second = createFixture(UserType.SCHOOL_PERSONNEL);
        String slotNumber = createSlot("P");
        LocalDateTime start = LocalDateTime.now().plusDays(3).withSecond(0).withNano(0);
        String startText = format(start);
        String endText = format(start.plusHours(1));
        Reservation firstReservation = reservation(first, slotNumber, startText, endText);
        Reservation secondReservation = reservation(second, slotNumber, startText, endText);
        CountDownLatch startTogether = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> firstResult = executor.submit(() -> tryCreateAfter(startTogether, firstReservation));
            Future<Boolean> secondResult = executor.submit(() -> tryCreateAfter(startTogether, secondReservation));
            startTogether.countDown();
            int created = (firstResult.get() ? 1 : 0) + (secondResult.get() ? 1 : 0);
            require(created == 1, "Concurrent overlapping requests were not serialized to a single success.");
            require(countOverlappingReservations(slotNumber, startText, endText) == 1,
                    "Concurrent request race persisted more than one overlapping reservation.");
        } finally {
            executor.shutdownNow();
        }
    }

    private static void testPersonnelSingleActiveRequestRule() throws Exception {
        Fixture personnel = createFixture(UserType.SCHOOL_PERSONNEL);
        String firstSlot = createSlot("P");
        String secondSlot = createSlot("P");
        LocalDateTime start = LocalDateTime.now().plusDays(4).withSecond(0).withNano(0);
        Reservation first = reservation(personnel, firstSlot, format(start), format(start.plusHours(1)));
        Reservation second = reservation(personnel, secondSlot, format(start.plusHours(2)),
                format(start.plusHours(3)));
        REPOSITORY.createPersonnelReservation(first);
        boolean rejected = false;
        try {
            REPOSITORY.createPersonnelReservation(second);
        } catch (SQLException expectedConflict) {
            rejected = true;
        }
        require(rejected, "A second active reservation for one Personnel requester was accepted.");
        require(REPOSITORY.findReservationsForRequester(personnel.userId).size() == 1,
                "The single-active-request rule did not preserve the first request.");
    }

    private static boolean tryCreateAfter(CountDownLatch latch, Reservation reservation) throws Exception {
        latch.await();
        try {
            REPOSITORY.createPersonnelReservation(reservation);
            return true;
        } catch (SQLException expectedConflict) {
            return false;
        }
    }

    private static void testStudentImmediateParkingRestoration() throws Exception {
        Fixture student = createFixture(UserType.STUDENT);
        String slotNumber = createSlot("S");
        ParkingService service = new ParkingService();
        require(service.login(student.username, TEST_PASSWORD, UserType.STUDENT) != null,
                "Student test account could not log in.");
        require("OK".equals(service.selectSlotForStudent(slotNumber, student.vehicleId)),
                "Student immediate parking flow changed.");
        require(countParkingRecords(student.userId, slotNumber) == 1,
                "Student immediate parking record was not persisted.");

        ParkingService restartedService = new ParkingService();
        require(restartedService.login(student.username, TEST_PASSWORD, UserType.STUDENT) != null,
                "Student could not log in after service restart.");
        require(slotNumber.equals(restartedService.getAssignedSlotForCurrentUser()),
                "Student immediate slot assignment was not restored.");
        require("OK".equals(restartedService.releaseSlot(slotNumber)),
                "Student immediate parking release flow changed.");
    }

    private static ParkingService administratorService(Fixture administrator) {
        ParkingService service = new ParkingService();
        require(service.login(administrator.username, TEST_PASSWORD, UserType.PARKING_ADMINISTRATOR) != null,
                "Administrator test account could not log in.");
        service.getReservations();
        return service;
    }

    private static Reservation reservation(Fixture personnel, String slotNumber, String start, String end) {
        return new Reservation(AccountRepository.newId("RES-"), personnel.userId, personnel.fullName,
                UserType.SCHOOL_PERSONNEL, slotNumber, start, end, "Pending",
                personnel.vehicleId, null, null, null, null);
    }

    private static Fixture createFixture(UserType role) throws Exception {
        String userId = AccountRepository.newId("IT-");
        String username = "it_" + UUID.randomUUID().toString().replace("-", "");
        String fullName = "Integration Test " + role.getLabel();
        String passwordHash = PasswordHasher.hash(TEST_PASSWORD);
        String vehicleId = role == UserType.STUDENT || role == UserType.SCHOOL_PERSONNEL
                ? AccountRepository.newId("VEH-") : null;
        String personnelNumber = AccountRepository.newId("PN-");
        String studentNumber = AccountRepository.newId("SN-");

        try (Connection connection = DatabaseConnection.getConnection()) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO user_accounts (user_id, username, password_hash, user_role, full_name, "
                            + "profile_info, registration_status) VALUES (?, ?, ?, ?, ?, '', 'APPROVED')")) {
                statement.setString(1, userId);
                statement.setString(2, username);
                statement.setString(3, passwordHash);
                statement.setString(4, role.name());
                statement.setString(5, fullName);
                statement.executeUpdate();
            }
            if (role == UserType.SCHOOL_PERSONNEL) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO personnel_profiles (user_id, personnel_number, department) VALUES (?, ?, ?)")) {
                    statement.setString(1, userId);
                    statement.setString(2, personnelNumber);
                    statement.setString(3, "Integration Test");
                    statement.executeUpdate();
                }
            } else if (role == UserType.STUDENT) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO student_profiles (user_id, student_number, course_year) VALUES (?, ?, ?)")) {
                    statement.setString(1, userId);
                    statement.setString(2, studentNumber);
                    statement.setString(3, "Integration Test");
                    statement.executeUpdate();
                }
            }
            if (vehicleId != null) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO vehicles (vehicle_id, owner_id, plate_number, vehicle_type, sticker_category, "
                                + "registration_status, approval_date, expiration_date, payment_status) "
                                + "VALUES (?, ?, ?, 'Car', ?, 'APPROVED', ?, ?, 'VERIFIED')")) {
                    statement.setString(1, vehicleId);
                    statement.setString(2, userId);
                    statement.setString(3, "T" + UUID.randomUUID().toString().replace("-", "").substring(0, 10));
                    statement.setString(4, role == UserType.STUDENT ? "Student" : "School Personnel");
                    statement.setDate(5, Date.valueOf(LocalDate.now()));
                    statement.setDate(6, Date.valueOf(LocalDate.now().plusYears(1)));
                    statement.executeUpdate();
                }
            }
        }
        return new Fixture(userId, username, fullName, vehicleId);
    }

    private static String createSlot(String zonePrefix) throws SQLException {
        String slotNumber = zonePrefix + "T-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String zone = "P".equals(zonePrefix) ? "School Personnel" : "Student";
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "INSERT INTO parking_slots (slot_number, slot_type, zone_type, is_active) "
                             + "VALUES (?, 'Standard', ?, TRUE)")) {
            statement.setString(1, slotNumber);
            statement.setString(2, zone);
            statement.executeUpdate();
        }
        return slotNumber;
    }

    private static Reservation onlyReservation(String requesterId) throws SQLException {
        List<Reservation> reservations = REPOSITORY.findReservationsForRequester(requesterId);
        require(reservations.size() == 1, "Expected exactly one reservation for an integration fixture.");
        return reservations.get(0);
    }

    private static String findAssignedBy(String reservationId) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT assigned_by FROM reservations WHERE reservation_id = ?")) {
            statement.setString(1, reservationId);
            try (ResultSet results = statement.executeQuery()) {
                require(results.next(), "Reservation row was not found.");
                return results.getString(1);
            }
        }
    }

    private static int countParkingRecords(String userId, String slotNumber) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM parking_records WHERE user_id = ? AND slot_number = ?")) {
            statement.setString(1, userId);
            statement.setString(2, slotNumber);
            try (ResultSet results = statement.executeQuery()) {
                results.next();
                return results.getInt(1);
            }
        }
    }

    private static int countOverlappingReservations(String slotNumber, String start, String end)
            throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM reservations WHERE slot_number = ? "
                             + "AND reservation_status IN ('PENDING', 'APPROVED', 'ARRIVED') "
                             + "AND start_at < ? AND end_at > ?")) {
            statement.setString(1, slotNumber);
            statement.setTimestamp(2, java.sql.Timestamp.valueOf(LocalDateTime.parse(end, DATE_TIME_FORMAT)));
            statement.setTimestamp(3, java.sql.Timestamp.valueOf(LocalDateTime.parse(start, DATE_TIME_FORMAT)));
            try (ResultSet results = statement.executeQuery()) {
                results.next();
                return results.getInt(1);
            }
        }
    }

    private static String format(LocalDateTime value) {
        return value.format(DATE_TIME_FORMAT);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class Fixture {
        private final String userId;
        private final String username;
        private final String fullName;
        private final String vehicleId;

        private Fixture(String userId, String username, String fullName, String vehicleId) {
            this.userId = userId;
            this.username = username;
            this.fullName = fullName;
            this.vehicleId = vehicleId;
        }
    }
}
