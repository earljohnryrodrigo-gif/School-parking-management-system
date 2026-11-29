package database;

import model.CampusMapLayout;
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
import java.util.Map;
import java.util.UUID;

/** Opt-in MySQL campus-map tests; all setup and writes are restricted to parking_kaboss_test. */
public final class CampusMapPersistenceIntegrationTest {
    private static final String TEST_DATABASE = "parking_kaboss_test";
    private static final String TEST_PASSWORD = "ParkingTest!Pass1";

    private CampusMapPersistenceIntegrationTest() { }

    public static void main(String[] args) throws Exception {
        requireTestDatabaseUrl();
        if (args.length == 5 && "--restart-check".equals(args[0])) {
            runRestartCheck(args);
            return;
        }
        initializeTestSchema();
        Fixture administrator = createFixture(UserType.PARKING_ADMINISTRATOR);
        Fixture visitor = createFixture(UserType.VISITOR);

        testAdministratorMoveAndFreshProcessRestore(administrator);
        testAuthorization(visitor);
        testResetAndFreshProcessRestore(administrator);
        System.out.println("PASS: isolated MySQL campus map persistence integration tests.");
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

    private static void testAdministratorMoveAndFreshProcessRestore(Fixture administrator) throws Exception {
        ParkingService service = administratorService(administrator);
        require(service.moveCampusMapLandmark("LIBRARY", 0.71345, 0.27126),
                "Administrator landmark move was rejected.");
        CampusMapLayout.Point saved = service.getCampusMapLayout().getLocation("LIBRARY");
        requireClose(saved.getX(), 0.7135, "In-memory x coordinate was not normalized to the database precision.");
        requireClose(saved.getY(), 0.2713, "In-memory y coordinate was not normalized to the database precision.");

        LandmarkRow row = findLandmark("LIBRARY");
        requireClose(row.x, 0.7135, "Moved x coordinate was not persisted.");
        requireClose(row.y, 0.2713, "Moved y coordinate was not persisted.");
        require(administrator.userId.equals(row.updatedBy), "Administrator attribution was not persisted.");
        runFreshProcessCheck(administrator.username, "LIBRARY", 0.7135, 0.2713);
    }

    private static void testAuthorization(Fixture visitor) throws Exception {
        ParkingService service = new ParkingService();
        require(service.login(visitor.username, TEST_PASSWORD, UserType.VISITOR) != null,
                "Test Visitor could not log in.");
        CampusMapLayout.Point before = service.getCampusMapLayout().getLocation("LIBRARY");
        require(!service.moveCampusMapLandmark("LIBRARY", 0.4, 0.4),
                "A non-Administrator was allowed to move a landmark.");
        require(!service.resetCampusMapLayout(), "A non-Administrator was allowed to reset the map.");
        CampusMapLayout.Point after = service.getCampusMapLayout().getLocation("LIBRARY");
        requireClose(after.getX(), before.getX(), "Denied map operation changed the in-memory x coordinate.");
        requireClose(after.getY(), before.getY(), "Denied map operation changed the in-memory y coordinate.");
        LandmarkRow persisted = findLandmark("LIBRARY");
        requireClose(persisted.x, before.getX(), "Denied map operation changed the database x coordinate.");
        requireClose(persisted.y, before.getY(), "Denied map operation changed the database y coordinate.");

        try {
            new AccountRepository().saveCampusMapLandmark("LIBRARY", 0.4, 0.4, visitor.userId);
            throw new AssertionError("Repository accepted a non-Administrator map update.");
        } catch (SQLException expected) {
            require(expected.getMessage().contains("approved Parking Administrator"),
                    "Repository rejected the non-Administrator for an unexpected reason.");
        }
        requireClose(findLandmark("LIBRARY").x, before.getX(),
                "Rejected repository write changed the database coordinate.");
    }

    private static void testResetAndFreshProcessRestore(Fixture administrator) throws Exception {
        ParkingService service = administratorService(administrator);
        require(service.resetCampusMapLayout(), "Administrator map reset failed.");
        CampusMapLayout defaults = new CampusMapLayout();
        Map<String, CampusMapLayout.Point> saved = new AccountRepository().findCampusMapLandmarks();
        require(saved.size() >= defaults.getLocations().size(),
                "Reset did not persist every default landmark position.");
        for (Map.Entry<String, CampusMapLayout.Point> entry : defaults.getLocations().entrySet()) {
            CampusMapLayout.Point point = saved.get(entry.getKey());
            require(point != null, "Reset did not persist landmark " + entry.getKey() + ".");
            requireClose(point.getX(), entry.getValue().getX(), "Reset x coordinate differs for " + entry.getKey() + ".");
            requireClose(point.getY(), entry.getValue().getY(), "Reset y coordinate differs for " + entry.getKey() + ".");
        }
        runFreshProcessCheck(administrator.username, "LIBRARY",
                defaults.getLocation("LIBRARY").getX(), defaults.getLocation("LIBRARY").getY());
    }

    private static void runFreshProcessCheck(String username, String landmarkId, double x, double y)
            throws Exception {
        Process process = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java.exe").toString(),
                "-cp", System.getProperty("java.class.path"),
                CampusMapPersistenceIntegrationTest.class.getName(),
                "--restart-check", username, landmarkId, Double.toString(x), Double.toString(y))
                .inheritIO()
                .start();
        require(process.waitFor() == 0, "Fresh-process map restoration check failed.");
    }

    private static void runRestartCheck(String[] args) {
        ParkingService service = new ParkingService();
        require(service.login(args[1], TEST_PASSWORD, UserType.PARKING_ADMINISTRATOR) != null,
                "Administrator could not log in after process restart.");
        CampusMapLayout.Point restored = service.getCampusMapLayout().getLocation(args[2]);
        requireClose(restored.getX(), Double.parseDouble(args[3]), "Landmark x coordinate was not restored after restart.");
        requireClose(restored.getY(), Double.parseDouble(args[4]), "Landmark y coordinate was not restored after restart.");
    }

    private static Fixture createFixture(UserType role) throws SQLException {
        String userId = AccountRepository.newId("IT-");
        String username = "map_" + role.name().toLowerCase() + "_"
                + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement account = connection.prepareStatement(
                     "INSERT INTO user_accounts (user_id, username, password_hash, user_role, full_name, "
                             + "profile_info, registration_status) VALUES (?, ?, ?, ?, ?, '', 'APPROVED')")) {
            account.setString(1, userId);
            account.setString(2, username);
            account.setString(3, PasswordHasher.hash(TEST_PASSWORD));
            account.setString(4, role.name());
            account.setString(5, "Campus Map Integration " + role.getLabel());
            account.executeUpdate();
        }
        return new Fixture(userId, username);
    }

    private static ParkingService administratorService(Fixture administrator) {
        ParkingService service = new ParkingService();
        require(service.login(administrator.username, TEST_PASSWORD, UserType.PARKING_ADMINISTRATOR) != null,
                "Test Administrator could not log in.");
        return service;
    }

    private static LandmarkRow findLandmark(String landmarkId) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT x_coordinate, y_coordinate, updated_by FROM campus_map_landmarks WHERE landmark_id = ?")) {
            statement.setString(1, landmarkId);
            try (ResultSet results = statement.executeQuery()) {
                if (!results.next()) throw new AssertionError("Landmark was not persisted: " + landmarkId);
                return new LandmarkRow(results.getDouble("x_coordinate"), results.getDouble("y_coordinate"),
                        results.getString("updated_by"));
            }
        }
    }

    private static void requireClose(double actual, double expected, String message) {
        if (Math.abs(actual - expected) > 0.00001) throw new AssertionError(message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class Fixture {
        private final String userId;
        private final String username;

        private Fixture(String userId, String username) {
            this.userId = userId;
            this.username = username;
        }
    }

    private static final class LandmarkRow {
        private final double x;
        private final double y;
        private final String updatedBy;

        private LandmarkRow(double x, double y, String updatedBy) {
            this.x = x;
            this.y = y;
            this.updatedBy = updatedBy;
        }
    }
}
