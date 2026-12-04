package database;

import model.ParkingSlot;
import model.Reservation;
import model.UserType;
import security.PasswordHasher;
import service.ParkingService;

import java.net.URLDecoder;
import java.net.URI;
import java.net.URISyntaxException;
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
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Opt-in MySQL integration tests; all setup and writes are restricted to parking_kaboss_visitor_test. */
public final class ReservationPersistenceIntegrationTest {
    private static final String TEST_DATABASE = "parking_kaboss_visitor_test";
    private static final String TEST_LOCK_NAME = "parking_kaboss_test_integration_suite";
    private static final int TEST_LOCK_TIMEOUT_SECONDS = 30;
    private static final DateTimeFormatter DATE_TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final String TEST_PASSWORD = "ParkingTest!Pass1";
    private static final AccountRepository REPOSITORY = new AccountRepository();
    private static final Set<String> APPROVED_JDBC_OPTIONS = Set.of();
    private static final Set<String> GENERATED_USER_IDS = new LinkedHashSet<>();
    private static final Set<String> GENERATED_SLOT_NUMBERS = new LinkedHashSet<>();

    private ReservationPersistenceIntegrationTest() { }

    public static void main(String[] args) throws Exception {
        requireTestDatabaseUrl();
        try (Connection lockConnection = acquireTestLock()) {
            try {
                initializeTestSchema();
                requireEmptyReservationTable();
                try {
                    Fixture administrator = createFixture(UserType.PARKING_ADMINISTRATOR);
                    testVisitorSignupPersistence();
                    testVisitorStatusTransitions(administrator);
                    testVisitorRejectionAfterArrival(administrator);
                    testStaleVisitorDepartureRefreshesState(administrator);
                    testVisitorNoShowAfterArrival(administrator);
                    testConcurrentVisitorStatusTransitions();
                    testVisitorCompletionAndCancellationAreRejected(administrator);
                    testPersonnelReservationLifecycle(administrator);
                    testPersonnelRejection(administrator);
                    testPersonnelSingleActiveRequestRule();
                    testConcurrentPersonnelRequests();
                    testStudentImmediateParkingRestoration();
                } finally {
                    cleanupTestData();
                }
            } finally {
                releaseTestLock(lockConnection);
            }
        }
        System.out.println("PASS: isolated MySQL reservation persistence integration tests.");
    }

    private static void testVisitorSignupPersistence() throws Exception {
        String username = "visitor_signup_" + UUID.randomUUID().toString().replace("-", "");
        String fullName = "Visitor Signup Integration";
        String contact = "visitor-signup@example.test";
        ParkingService signup = new ParkingService();
        require("OK".equals(signup.submitVisitorRegistration(fullName, contact, username, TEST_PASSWORD)),
                "Visitor account signup failed.");

        String userId = findUserId(username);
        GENERATED_USER_IDS.add(userId);
        require("VISITOR".equals(accountRole(userId)), "Visitor signup persisted the wrong account role.");
        require(countRows("vehicles", "owner_id", userId) == 0,
                "Visitor signup unexpectedly created a vehicle.");

        ParkingService login = new ParkingService();
        require(login.login(username, TEST_PASSWORD, UserType.VISITOR) != null,
                "A successfully signed-up Visitor could not log in.");

        require("That username already exists.".equals(
                        signup.submitVisitorRegistration("Another Visitor", "other@example.test",
                                username, TEST_PASSWORD)),
                "Duplicate Visitor username was not rejected.");
        require(countRows("user_accounts", "username", username) == 1
                        && "VISITOR".equals(accountRole(userId)),
                "Duplicate signup changed the existing Visitor account.");

        String failedUserId = AccountRepository.newId("VIS-");
        boolean databaseFailureObserved = false;
        try {
            REPOSITORY.createVisitorRegistration(failedUserId, username,
                    PasswordHasher.hash(TEST_PASSWORD), "Failed Duplicate", "failure@example.test");
        } catch (SQLException expectedDuplicateKey) {
            databaseFailureObserved = true;
        }
        require(databaseFailureObserved, "The duplicate-key database failure was not exercised.");
        require(countRows("user_accounts", "user_id", failedUserId) == 0
                        && countRows("user_accounts", "username", username) == 1,
                "A failed Visitor database insert left a partial account.");
    }

    private static void testVisitorStatusTransitions(Fixture administrator) throws Exception {
        Fixture visitor = createFixture(UserType.VISITOR);
        String reservationId = createVisitorRequest(visitor);
        String slotNumber = createVisitorSlot();
        ParkingService service = administratorService(administrator);
        LocalDateTime start = LocalDateTime.now().plusDays(1).withSecond(0).withNano(0);

        require("OK".equals(service.assignAndApproveVisitorReservation(reservationId, slotNumber,
                        start.format(DateTimeFormatter.ofPattern("HH:mm")),
                        start.plusHours(1).format(DateTimeFormatter.ofPattern("HH:mm")))),
                "Visitor reservation approval failed.");
        require("APPROVED".equals(visitorReservationStatus(reservationId)),
                "Visitor approval status was not persisted.");
        require("OK".equals(service.markVisitorArrived(reservationId)),
                "Visitor arrival failed.");
        require("ARRIVED".equals(visitorReservationStatus(reservationId)),
                "Visitor arrival status was not persisted.");
        require(countParkingRecords(visitor.userId, slotNumber) == 1,
                "Visitor arrival did not persist exactly one parking record.");
        require("OK".equals(service.markVisitorDeparted(reservationId)),
                "Visitor departure failed.");
        require("DEPARTED".equals(visitorReservationStatus(reservationId)),
                "Visitor departure status was not persisted.");
        require(countActiveParkingRecords(visitor.userId, slotNumber) == 0,
                "Visitor departure did not close the active parking record.");
    }

    private static void testVisitorRejectionAfterArrival(Fixture administrator) throws Exception {
        Fixture visitor = createFixture(UserType.VISITOR);
        String reservationId = createVisitorRequest(visitor);
        String slotNumber = createVisitorSlot();
        ParkingService staleAdministrator = administratorService(administrator);
        require("Pending".equals(reservationFor(staleAdministrator, reservationId).getStatus()),
                "The stale Administrator fixture did not load the pending request.");

        ParkingService currentAdministrator = administratorService(administrator);
        LocalDateTime start = LocalDateTime.now().plusDays(1).withSecond(0).withNano(0);
        require("OK".equals(currentAdministrator.assignAndApproveVisitorReservation(reservationId,
                        slotNumber, start.format(DateTimeFormatter.ofPattern("HH:mm")),
                        start.plusHours(1).format(DateTimeFormatter.ofPattern("HH:mm")))),
                "Visitor reservation approval failed before the stale rejection test.");
        require("OK".equals(currentAdministrator.markVisitorArrived(reservationId)),
                "Visitor arrival failed before the stale rejection test.");

        String staleResult = staleAdministrator.rejectReservation(reservationId, "Stale rejection");
        require(!"OK".equals(staleResult), "A stale rejection overwrote an arrived Visitor reservation.");
        require("ARRIVED".equals(visitorReservationStatus(reservationId)),
                "A stale rejection changed the persisted arrived status.");
        require("Arrived".equals(reservationFor(staleAdministrator, reservationId).getStatus()),
                "The stale Administrator state was not refreshed from the database.");
        require(countParkingRecords(visitor.userId, slotNumber) == 1,
                "A stale rejection disturbed the Visitor parking record.");
    }

    private static void testStaleVisitorDepartureRefreshesState(Fixture administrator) throws Exception {
        Fixture visitor = createFixture(UserType.VISITOR);
        String reservationId = createVisitorRequest(visitor);
        String slotNumber = createVisitorSlot();
        ParkingService staleAdministrator = administratorService(administrator);
        require("Pending".equals(reservationFor(staleAdministrator, reservationId).getStatus()),
                "The stale Administrator fixture did not load the pending request.");

        ParkingService currentAdministrator = administratorService(administrator);
        LocalDateTime start = LocalDateTime.now().plusDays(1).withSecond(0).withNano(0);
        require("OK".equals(currentAdministrator.assignAndApproveVisitorReservation(reservationId,
                        slotNumber, start.format(DateTimeFormatter.ofPattern("HH:mm")),
                        start.plusHours(1).format(DateTimeFormatter.ofPattern("HH:mm")))),
                "Visitor reservation approval failed before the stale departure test.");
        require("OK".equals(currentAdministrator.markVisitorArrived(reservationId)),
                "Visitor arrival failed before the stale departure test.");

        String staleResult = staleAdministrator.markVisitorDeparted(reservationId);
        require(!"OK".equals(staleResult), "A stale departure was reported as successful.");
        require("ARRIVED".equals(visitorReservationStatus(reservationId)),
                "The stale departure changed the persisted arrived status.");
        require("Arrived".equals(reservationFor(staleAdministrator, reservationId).getStatus()),
                "The stale departure did not refresh the Visitor reservation.");
        require(staleAdministrator.getRecords().stream()
                        .anyMatch(record -> slotNumber.equals(record.getSlotNumber())
                                && record.getExitTime() == null),
                "The stale departure did not refresh the active Visitor parking record.");
        ParkingSlot occupied = staleAdministrator.findSlot(slotNumber);
        require(occupied != null
                        && staleAdministrator.classifySlot(occupied) == ParkingService.SlotStatus.OCCUPIED,
                "The stale departure did not refresh the occupied slot state.");
    }

    private static void testVisitorNoShowAfterArrival(Fixture administrator) throws Exception {
        Fixture visitor = createFixture(UserType.VISITOR);
        String reservationId = createVisitorRequest(visitor);
        String slotNumber = createVisitorSlot();
        ParkingService approvingAdministrator = administratorService(administrator);
        LocalDateTime futureStart = LocalDateTime.now().plusDays(1).withSecond(0).withNano(0);
        require("OK".equals(approvingAdministrator.assignAndApproveVisitorReservation(reservationId,
                        slotNumber, futureStart.format(DateTimeFormatter.ofPattern("HH:mm")),
                        futureStart.plusHours(1).format(DateTimeFormatter.ofPattern("HH:mm")))),
                "Visitor reservation approval failed before the no-show race test.");

        LocalDateTime elapsedStart = LocalDateTime.now().minusHours(1).withSecond(0).withNano(0);
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE reservations SET start_at = ?, end_at = ? WHERE reservation_id = ?")) {
            statement.setTimestamp(1, java.sql.Timestamp.valueOf(elapsedStart));
            statement.setTimestamp(2, java.sql.Timestamp.valueOf(elapsedStart.plusMinutes(30)));
            statement.setString(3, reservationId);
            require(statement.executeUpdate() == 1, "Could not prepare the elapsed Visitor reservation fixture.");
        }

        ParkingService staleNoShowVisitor = new ParkingService();
        require(staleNoShowVisitor.login(visitor.username, TEST_PASSWORD, UserType.VISITOR) != null,
                "Visitor could not load the stale no-show fixture.");
        require("OK".equals(approvingAdministrator.markVisitorArrived(reservationId)),
                "Visitor arrival failed before the stale no-show operation.");

        staleNoShowVisitor.processVisitorNoShows();
        require("ARRIVED".equals(visitorReservationStatus(reservationId)),
                "No-show processing overwrote the arrived Visitor status.");
        require(countActiveParkingRecords(visitor.userId, slotNumber) == 1,
                "No-show processing closed or duplicated the arrived Visitor parking session.");
        require("Arrived".equals(reservationFor(staleNoShowVisitor, reservationId).getStatus()),
                "No-show processing did not refresh the latest Visitor reservation state.");
        ParkingSlot occupied = staleNoShowVisitor.findSlot(slotNumber);
        require(occupied != null
                        && staleNoShowVisitor.classifySlot(occupied) == ParkingService.SlotStatus.OCCUPIED,
                "The stale no-show operation did not restore the occupied slot state.");
    }

    private static void testConcurrentVisitorStatusTransitions() throws Exception {
        Fixture visitor = createFixture(UserType.VISITOR);
        String reservationId = createVisitorRequest(visitor);
        String slotNumber = createVisitorSlot();
        Reservation pending = reservationForRequester(visitor.userId, reservationId);

        Reservation invalid = pending.copy();
        invalid.markDeparted(LocalDateTime.now());
        boolean invalidTransitionRejected = false;
        try {
            REPOSITORY.updateVisitorReservation(invalid, "Pending");
        } catch (IllegalArgumentException expected) {
            invalidTransitionRejected = true;
        }
        require(invalidTransitionRejected, "An invalid PENDING-to-DEPARTED transition was accepted.");
        require("PENDING".equals(visitorReservationStatus(reservationId)),
                "An invalid transition changed the Visitor reservation.");

        Reservation staleNoShow = pending.copy();
        staleNoShow.markNoShow(LocalDateTime.now());
        require(!REPOSITORY.updateVisitorReservation(staleNoShow, "Approved"),
                "A no-show transition with an outdated expected state was accepted.");

        LocalDateTime start = LocalDateTime.now().plusDays(2).withSecond(0).withNano(0);
        Reservation approved = pending.copy();
        approved.assignSlotAndTime(slotNumber, format(start), format(start.plusHours(1)));
        approved.approve();
        Reservation rejected = pending.copy();
        rejected.reject("Concurrent rejection");
        CountDownLatch startTogether = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> approval = executor.submit(() -> {
                startTogether.await();
                return REPOSITORY.updateVisitorReservation(approved, "Pending");
            });
            Future<Boolean> rejection = executor.submit(() -> {
                startTogether.await();
                return REPOSITORY.updateVisitorReservation(rejected, "Pending");
            });
            startTogether.countDown();
            boolean approvalWon = approval.get();
            boolean rejectionWon = rejection.get();
            require(approvalWon ^ rejectionWon,
                    "Concurrent Visitor status transitions did not serialize to one successful update.");
            String finalStatus = visitorReservationStatus(reservationId);
            require((approvalWon && "APPROVED".equals(finalStatus))
                            || (rejectionWon && "REJECTED".equals(finalStatus)),
                    "The final Visitor status does not match the successful transition.");
        } finally {
            executor.shutdownNow();
        }
    }

    private static void testVisitorCompletionAndCancellationAreRejected(Fixture administrator) throws Exception {
        Fixture visitor = createFixture(UserType.VISITOR);
        String reservationId = createVisitorRequest(visitor);
        Reservation pending = reservationForRequester(visitor.userId, reservationId);

        Reservation pendingCompletion = pending.copy();
        pendingCompletion.complete();
        boolean pendingCompletionRejected = false;
        try {
            REPOSITORY.updateVisitorReservation(pendingCompletion, "Pending");
        } catch (IllegalArgumentException expected) {
            pendingCompletionRejected = true;
        }
        require(pendingCompletionRejected, "A PENDING-to-COMPLETED Visitor transition was accepted.");
        require("PENDING".equals(visitorReservationStatus(reservationId)),
                "An invalid pending transition changed the persisted status.");

        String slotNumber = createVisitorSlot();
        ParkingService administratorService = administratorService(administrator);
        LocalDateTime start = LocalDateTime.now().plusDays(1).withSecond(0).withNano(0);
        require("OK".equals(administratorService.assignAndApproveVisitorReservation(reservationId, slotNumber,
                        start.format(DateTimeFormatter.ofPattern("HH:mm")),
                        start.plusHours(1).format(DateTimeFormatter.ofPattern("HH:mm")))),
                "Visitor reservation approval failed before the completion/cancellation checks.");
        Reservation approved = reservationForRequester(visitor.userId, reservationId);

        Reservation completed = approved.copy();
        completed.complete();
        boolean completionRejected = false;
        try {
            REPOSITORY.updateVisitorReservation(completed, "Approved");
        } catch (IllegalArgumentException expected) {
            completionRejected = true;
        }
        require(completionRejected, "An APPROVED-to-COMPLETED Visitor transition was accepted.");
        require("APPROVED".equals(visitorReservationStatus(reservationId)),
                "An invalid completion changed the persisted Visitor status.");

        Reservation cancelled = approved.copy();
        cancelled.cancel();
        boolean cancellationRejected = false;
        try {
            REPOSITORY.updateVisitorReservation(cancelled, "Approved");
        } catch (IllegalArgumentException expected) {
            cancellationRejected = true;
        }
        require(cancellationRejected, "An APPROVED-to-CANCELLED Visitor transition was accepted.");
        require("APPROVED".equals(visitorReservationStatus(reservationId)),
                "An invalid cancellation changed the persisted Visitor status.");

        require("Visitor reservations must be completed with the Administrator's departure action."
                        .equals(administratorService.releaseSlot(slotNumber)),
                "Generic slot release bypassed the dedicated Visitor workflow.");
        require("APPROVED".equals(visitorReservationStatus(reservationId)),
                "Generic slot release changed the approved Visitor reservation.");
        ParkingSlot reserved = administratorService.findSlot(slotNumber);
        require(reserved != null
                        && administratorService.classifySlot(reserved) == ParkingService.SlotStatus.RESERVED,
                "Generic slot release changed the approved Visitor slot state.");
    }

    private static void requireTestDatabaseUrl() {
        String url = System.getenv("PARKING_DB_URL");
        if (url == null || !url.startsWith("jdbc:")) {
            throw new IllegalStateException("PARKING_DB_URL must target the isolated " + TEST_DATABASE + " database.");
        }
        URI parsedUrl;
        try {
            parsedUrl = new URI(url.substring("jdbc:".length()));
        } catch (URISyntaxException ex) {
            throw new IllegalStateException("PARKING_DB_URL is malformed.", ex);
        }
        String authority = parsedUrl.getRawAuthority();
        int port = parsedUrl.getPort();
        if (!"mysql".equalsIgnoreCase(parsedUrl.getScheme()) || parsedUrl.getHost() == null
                || parsedUrl.getRawUserInfo() != null || parsedUrl.getRawFragment() != null
                || !("/" + TEST_DATABASE).equals(parsedUrl.getRawPath())
                || (authority != null && authority.endsWith(":")) || port == 0 || port > 65535) {
            throw new IllegalStateException("PARKING_DB_URL must target the isolated "
                    + TEST_DATABASE + " database with a valid host and port.");
        }
        rejectDatabaseSelectorOptions(url);
    }

    private static void initializeTestSchema() throws Exception {
        String testUrl = System.getenv("PARKING_DB_URL");
        String serverUrl = testUrl.replaceFirst("/" + TEST_DATABASE + "(?=\\?|$)", "");
        String user = System.getenv("PARKING_DB_USER");
        String password = System.getenv("PARKING_DB_PASSWORD");
        String schema = Files.readString(Path.of("database", "parking_kaboss_schema.sql"),
                StandardCharsets.UTF_8);
        schema = rewriteAndValidateTestSchema(schema);
        try (Connection connection = DriverManager.getConnection(serverUrl, user, password);
             Statement statement = connection.createStatement()) {
            for (String sql : schema.split(";")) {
                if (!sql.isBlank()) statement.execute(sql.trim());
            }
        }
    }

    private static Connection acquireTestLock() throws SQLException {
        Connection connection = DriverManager.getConnection(System.getenv("PARKING_DB_URL"),
                System.getenv("PARKING_DB_USER"), System.getenv("PARKING_DB_PASSWORD"));
        try (PreparedStatement statement = connection.prepareStatement("SELECT GET_LOCK(?, ?)")) {
            statement.setString(1, TEST_LOCK_NAME);
            statement.setInt(2, TEST_LOCK_TIMEOUT_SECONDS);
            try (ResultSet results = statement.executeQuery()) {
                if (!results.next() || results.getInt(1) != 1) {
                    throw new SQLException("Timed out acquiring the shared integration-test lock.");
                }
            }
            return connection;
        } catch (SQLException | RuntimeException | Error ex) {
            try {
                connection.close();
            } catch (SQLException closeError) {
                ex.addSuppressed(closeError);
            }
            throw ex;
        }
    }

    private static void releaseTestLock(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT RELEASE_LOCK(?)")) {
            statement.setString(1, TEST_LOCK_NAME);
            try (ResultSet results = statement.executeQuery()) {
                if (!results.next() || results.getInt(1) != 1) {
                    throw new SQLException("Unable to release the shared integration-test lock.");
                }
            }
        }
    }

    private static void rejectDatabaseSelectorOptions(String url) {
        int queryStart = url.indexOf('?');
        if (queryStart < 0) return;
        String query = url.substring(queryStart + 1);
        try {
            URLDecoder.decode(query, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("PARKING_DB_URL contains malformed query options.", ex);
        }
        for (String option : query.split("[&;]", -1)) {
            if (option.isEmpty()) {
                throw new IllegalStateException("PARKING_DB_URL contains malformed query options.");
            }
            int equals = option.indexOf('=');
            String name = equals < 0 ? option : option.substring(0, equals);
            try {
                name = URLDecoder.decode(name, StandardCharsets.UTF_8).trim().toLowerCase(Locale.ROOT);
            } catch (IllegalArgumentException ex) {
                throw new IllegalStateException("PARKING_DB_URL contains malformed query options.", ex);
            }
            if (!APPROVED_JDBC_OPTIONS.contains(name)) {
                throw new IllegalStateException(
                        "PARKING_DB_URL query options are not approved for integration tests.");
            }
        }
    }

    private static String rewriteAndValidateTestSchema(String schema) {
        if (!schema.contains("CREATE DATABASE IF NOT EXISTS parking_kaboss")
                || !schema.contains("USE parking_kaboss;")) {
            throw new IllegalStateException("The expected Parking-ka-BOSS schema setup was not found.");
        }
        String testSchema = schema.replace("CREATE DATABASE IF NOT EXISTS parking_kaboss",
                        "CREATE DATABASE IF NOT EXISTS " + TEST_DATABASE)
                .replace("USE parking_kaboss;", "USE " + TEST_DATABASE + ";");

        int createDatabaseCount = 0;
        int useDatabaseCount = 0;
        for (String sql : testSchema.split(";")) {
            String statement = sql.trim().replaceAll("\\s+", " ");
            if (statement.regionMatches(true, 0, "CREATE DATABASE", 0, "CREATE DATABASE".length())) {
                if (!statement.matches("(?i)^CREATE DATABASE IF NOT EXISTS "
                        + java.util.regex.Pattern.quote(TEST_DATABASE) + "\\b.*$")) {
                    throw new IllegalStateException("Schema initialization may create only " + TEST_DATABASE + ".");
                }
                createDatabaseCount++;
            } else if (statement.regionMatches(true, 0, "USE ", 0, "USE ".length())) {
                if (!statement.equalsIgnoreCase("USE " + TEST_DATABASE)) {
                    throw new IllegalStateException("Schema initialization may use only " + TEST_DATABASE + ".");
                }
                useDatabaseCount++;
            } else if (statement.matches("(?i)^(DROP|TRUNCATE)\\b.*")) {
                throw new IllegalStateException("Schema initialization must not drop or truncate database objects.");
            }
        }
        if (createDatabaseCount != 1 || useDatabaseCount != 1) {
            throw new IllegalStateException("Schema initialization must create and select only " + TEST_DATABASE + ".");
        }
        return testSchema;
    }

    private static void requireEmptyReservationTable() throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             Statement statement = connection.createStatement();
             ResultSet results = statement.executeQuery("SELECT reservation_id FROM reservations LIMIT 1")) {
            if (results.next()) {
                throw new IllegalStateException("The disposable test database must contain no reservations before "
                        + "the run; existing reservation rows were not modified.");
            }
        }
    }

    private static void cleanupTestData() throws SQLException {
        if (GENERATED_USER_IDS.isEmpty() && GENERATED_SLOT_NUMBERS.isEmpty()) return;
        try (Connection connection = DatabaseConnection.getConnection()) {
            connection.setAutoCommit(false);
            try {
                deleteRowsByGeneratedIds(connection, "admin_activity_log", "admin_id", GENERATED_USER_IDS);
                deleteRowsByGeneratedIds(connection, "parking_records", "user_id", GENERATED_USER_IDS);
                deleteRowsByGeneratedIds(connection, "reservations", "requester_id", GENERATED_USER_IDS);
                deleteRowsByGeneratedIds(connection, "vehicle_reminders", "owner_id", GENERATED_USER_IDS);
                deleteRowsByGeneratedIds(connection, "vehicle_applications", "owner_id", GENERATED_USER_IDS);
                deleteRowsByGeneratedIds(connection, "vehicles", "owner_id", GENERATED_USER_IDS);
                deleteRowsByGeneratedIds(connection, "student_profiles", "user_id", GENERATED_USER_IDS);
                deleteRowsByGeneratedIds(connection, "personnel_profiles", "user_id", GENERATED_USER_IDS);
                deleteUnreferencedGeneratedSlots(connection);
                deleteRowsByGeneratedIds(connection, "user_accounts", "user_id", GENERATED_USER_IDS);
                connection.commit();
            } catch (SQLException ex) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    ex.addSuppressed(rollbackError);
                }
                throw ex;
            }
        }
    }

    private static void deleteRowsByGeneratedIds(Connection connection, String table, String column,
                                                  Set<String> generatedIds) throws SQLException {
        if (generatedIds.isEmpty()) return;
        String placeholders = String.join(", ", Collections.nCopies(generatedIds.size(), "?"));
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM " + table + " WHERE " + column + " IN (" + placeholders + ")")) {
            int parameter = 1;
            for (String generatedId : generatedIds) statement.setString(parameter++, generatedId);
            statement.executeUpdate();
        }
    }

    private static void deleteUnreferencedGeneratedSlots(Connection connection) throws SQLException {
        for (String slotNumber : GENERATED_SLOT_NUMBERS) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM parking_slots WHERE slot_number = ? "
                            + "AND NOT EXISTS (SELECT 1 FROM reservations WHERE slot_number = ?) "
                            + "AND NOT EXISTS (SELECT 1 FROM parking_records WHERE slot_number = ?)")) {
                statement.setString(1, slotNumber);
                statement.setString(2, slotNumber);
                statement.setString(3, slotNumber);
                if (statement.executeUpdate() == 0) {
                    System.err.println("WARNING: leaving referenced generated parking slot untouched: "
                            + slotNumber);
                }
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
            connection.setAutoCommit(false);
            try {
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
                connection.commit();
            } catch (SQLException | RuntimeException | Error ex) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    ex.addSuppressed(rollbackError);
                }
                throw ex;
            }
        }
        GENERATED_USER_IDS.add(userId);
        return new Fixture(userId, username, fullName, vehicleId);
    }

    private static String createSlot(String zonePrefix) throws SQLException {
        String zone = "P".equals(zonePrefix) ? "School Personnel" : "Student";
        for (int attempt = 0; attempt < 20; attempt++) {
            String slotNumber = zonePrefix + "T-"
                    + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
            try (Connection connection = DatabaseConnection.getConnection();
                 PreparedStatement statement = connection.prepareStatement(
                         "INSERT INTO parking_slots (slot_number, slot_type, zone_type, is_active) "
                                 + "VALUES (?, 'Standard', ?, TRUE)")) {
                statement.setString(1, slotNumber);
                statement.setString(2, zone);
                statement.executeUpdate();
                GENERATED_SLOT_NUMBERS.add(slotNumber);
                return slotNumber;
            } catch (SQLException ex) {
                if (ex.getErrorCode() != 1062) throw ex;
            }
        }
        throw new SQLException("Could not allocate a unique test parking slot after repeated collisions.");
    }

    private static String createVisitorSlot() throws SQLException {
        for (int attempt = 0; attempt < 20; attempt++) {
            String slotNumber = "VIT-"
                    + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
            try (Connection connection = DatabaseConnection.getConnection();
                 PreparedStatement statement = connection.prepareStatement(
                         "INSERT INTO parking_slots (slot_number, slot_type, zone_type, is_active) "
                                 + "VALUES (?, 'Standard', 'Visitor', TRUE)")) {
                statement.setString(1, slotNumber);
                statement.executeUpdate();
                GENERATED_SLOT_NUMBERS.add(slotNumber);
                return slotNumber;
            } catch (SQLException ex) {
                if (ex.getErrorCode() != 1062) throw ex;
            }
        }
        throw new SQLException("Could not allocate a unique Visitor test slot after repeated collisions.");
    }

    private static String createVisitorRequest(Fixture visitor) throws SQLException {
        String reservationId = AccountRepository.newId("RES-");
        boolean created = REPOSITORY.createVisitorReservationIfNoneActive(reservationId, visitor.userId,
                visitor.fullName, "V" + UUID.randomUUID().toString().replace("-", "").substring(0, 9),
                "Car", "Integration test visit", LocalDate.now().plusDays(1));
        require(created, "Could not create the Visitor reservation fixture.");
        return reservationId;
    }

    private static Reservation reservationFor(ParkingService service, String reservationId) {
        return service.getReservations().stream()
                .filter(reservation -> reservationId.equals(reservation.getReservationId()))
                .findFirst().orElseThrow(() -> new AssertionError("Visitor reservation was not loaded."));
    }

    private static Reservation reservationForRequester(String requesterId, String reservationId)
            throws SQLException {
        return REPOSITORY.findReservationsForRequester(requesterId).stream()
                .filter(reservation -> reservationId.equals(reservation.getReservationId()))
                .findFirst().orElseThrow(() -> new AssertionError("Visitor reservation was not loaded."));
    }

    private static String visitorReservationStatus(String reservationId) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT reservation_status FROM reservations WHERE reservation_id = ?")) {
            statement.setString(1, reservationId);
            try (ResultSet results = statement.executeQuery()) {
                require(results.next(), "Visitor reservation row was not found.");
                return results.getString(1);
            }
        }
    }

    private static String findUserId(String username) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT user_id FROM user_accounts WHERE username = ?")) {
            statement.setString(1, username);
            try (ResultSet results = statement.executeQuery()) {
                require(results.next(), "Visitor signup account was not persisted.");
                return results.getString("user_id");
            }
        }
    }

    private static String accountRole(String userId) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT user_role FROM user_accounts WHERE user_id = ?")) {
            statement.setString(1, userId);
            try (ResultSet results = statement.executeQuery()) {
                require(results.next(), "Generated account was not found.");
                return results.getString("user_role");
            }
        }
    }

    private static int countRows(String table, String column, String value) throws SQLException {
        if (!Set.of("user_accounts.user_id", "user_accounts.username", "vehicles.owner_id")
                .contains(table + "." + column)) {
            throw new IllegalArgumentException("Unsupported test count query.");
        }
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM " + table + " WHERE " + column + " = ?")) {
            statement.setString(1, value);
            try (ResultSet results = statement.executeQuery()) {
                results.next();
                return results.getInt(1);
            }
        }
    }

    private static int countActiveParkingRecords(String userId, String slotNumber) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM parking_records WHERE user_id = ? AND slot_number = ? "
                             + "AND exit_time IS NULL")) {
            statement.setString(1, userId);
            statement.setString(2, slotNumber);
            try (ResultSet results = statement.executeQuery()) {
                results.next();
                return results.getInt(1);
            }
        }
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
