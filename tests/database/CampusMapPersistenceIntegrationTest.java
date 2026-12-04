package database;

import model.CampusMapLayout;
import model.UserType;
import security.PasswordHasher;
import service.ParkingService;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.URLDecoder;
import java.net.URI;
import java.net.URISyntaxException;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Opt-in MySQL campus-map tests; all setup and writes are restricted to parking_kaboss_test. */
public final class CampusMapPersistenceIntegrationTest {
    private static final String TEST_DATABASE = "parking_kaboss_test";
    private static final String TEST_LOCK_NAME = "parking_kaboss_test_integration_suite";
    private static final int TEST_LOCK_TIMEOUT_SECONDS = 30;
    private static final String TEST_PASSWORD = "ParkingTest!Pass1";
    private static final Set<String> GENERATED_USER_IDS = new LinkedHashSet<>();
    private static Map<String, LandmarkRow> ORIGINAL_LANDMARKS;
    private static final Map<String, LandmarkRow> LAST_TEST_LANDMARK_STATE = new LinkedHashMap<>();
    private static final Set<String> APPROVED_JDBC_OPTIONS = Set.of();
    private static final Set<String> TEST_SCHEMA_TABLES = Set.of(
            "user_accounts", "student_profiles", "personnel_profiles", "parking_slots", "vehicles",
            "vehicle_applications", "vehicle_application_payments", "reservations", "parking_records",
            "vehicle_reminders", "campus_map_landmarks", "admin_activity_log");

    private CampusMapPersistenceIntegrationTest() { }

    public static void main(String[] args) throws Exception {
        requireTestDatabaseUrl();
        if (args.length == 5 && "--restart-check".equals(args[0])) {
            runRestartCheck(args);
            return;
        }
        try (Connection lockConnection = acquireTestLock()) {
            try {
                initializeTestSchema();
                ORIGINAL_LANDMARKS = readLandmarks();
                Fixture administrator = createFixture(UserType.PARKING_ADMINISTRATOR);
                Fixture visitor = createFixture(UserType.VISITOR);

                testAdministratorMoveAndFreshProcessRestore(administrator);
                testAuthorization(visitor);
                testResetAndFreshProcessRestore(administrator);
                System.out.println("PASS: isolated MySQL campus map persistence integration tests.");
            } finally {
                try {
                    cleanupTestData();
                } finally {
                    releaseTestLock(lockConnection);
                }
            }
        }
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

    private static void rejectDatabaseSelectorOptions(String url) {
        int queryStart = url.indexOf('?');
        if (queryStart < 0) return;
        String query = url.substring(queryStart + 1);
        try {
            URLDecoder.decode(query, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("PARKING_DB_URL contains malformed query options.", ex);
        }
        Set<String> seen = new HashSet<>();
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
            if (!seen.add(name) || !APPROVED_JDBC_OPTIONS.contains(name)) {
                throw new IllegalStateException(
                        "PARKING_DB_URL query options are not approved for integration tests.");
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
        schema = rewriteAndValidateTestSchema(schema);
        try (Connection connection = DriverManager.getConnection(serverUrl, user, password);
             Statement statement = connection.createStatement()) {
            for (String sql : splitSchemaStatements(schema)) statement.execute(sql);
        }
    }

    private static String rewriteAndValidateTestSchema(String schema) {
        String testSchema = schema.replace("CREATE DATABASE IF NOT EXISTS parking_kaboss",
                        "CREATE DATABASE IF NOT EXISTS " + TEST_DATABASE)
                .replace("USE parking_kaboss;", "USE " + TEST_DATABASE + ";");
        List<String> statements = splitSchemaStatements(testSchema);
        if (statements.size() != TEST_SCHEMA_TABLES.size() + 2
                || !matchesTokens(tokenizeSchemaStatement(statements.get(0)),
                "CREATE", "DATABASE", "IF", "NOT", "EXISTS", TEST_DATABASE,
                "CHARACTER", "SET", "utf8mb4", "COLLATE", "utf8mb4_0900_ai_ci")
                || !matchesTokens(tokenizeSchemaStatement(statements.get(1)), "USE", TEST_DATABASE)) {
            throw new IllegalStateException("Schema initialization contains unsupported database statements.");
        }

        Set<String> seenTables = new HashSet<>();
        for (int i = 2; i < statements.size(); i++) {
            validateCreateTableStatement(tokenizeSchemaStatement(statements.get(i)), seenTables);
        }
        if (!seenTables.equals(TEST_SCHEMA_TABLES)) {
            throw new IllegalStateException("Schema initialization does not match the approved test schema.");
        }
        return testSchema;
    }

    private static List<String> splitSchemaStatements(String schema) {
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < schema.length(); i++) {
            char character = schema.charAt(i);
            if (quote != 0) {
                current.append(character);
                if (character == '\\' && i + 1 < schema.length()) {
                    char escaped = schema.charAt(++i);
                    if (escaped == quote && quote != '`') {
                        throw new IllegalStateException("Backslash-escaped quotes are ambiguous in the schema.");
                    }
                    current.append(escaped);
                } else if (character == quote) {
                    if (i + 1 < schema.length() && schema.charAt(i + 1) == quote) {
                        current.append(schema.charAt(++i));
                    } else {
                        quote = 0;
                    }
                }
                continue;
            }
            if (character == '\'' || character == '"' || character == '`') {
                quote = character;
                current.append(character);
            } else if (character == '#' || isMySqlDashComment(schema, i)) {
                while (i < schema.length() && schema.charAt(i) != '\n' && schema.charAt(i) != '\r') i++;
                current.append(' ');
            } else if (character == '/' && i + 1 < schema.length()
                    && schema.charAt(i + 1) == '*') {
                if (i + 2 < schema.length()
                        && (schema.charAt(i + 2) == '!' || schema.charAt(i + 2) == '+'
                        || (Character.toUpperCase(schema.charAt(i + 2)) == 'M'
                        && i + 3 < schema.length() && schema.charAt(i + 3) == '!'))) {
                    throw new IllegalStateException("Executable or optimizer comments are not allowed in the schema.");
                }
                int commentEnd = schema.indexOf("*/", i + 2);
                if (commentEnd < 0) throw new IllegalStateException("Schema contains an unterminated block comment.");
                int nestedComment = schema.indexOf("/*", i + 2);
                if (nestedComment >= 0 && nestedComment < commentEnd) {
                    throw new IllegalStateException("Nested block comments are ambiguous in the schema.");
                }
                current.append(' ');
                i = commentEnd + 1;
            } else if (character == ';') {
                addSchemaStatement(statements, current);
                current.setLength(0);
            } else {
                current.append(character);
            }
        }
        if (quote != 0) throw new IllegalStateException("Schema contains an unterminated quoted value.");
        addSchemaStatement(statements, current);
        return statements;
    }

    private static boolean isMySqlDashComment(String text, int index) {
        return text.charAt(index) == '-' && index + 1 < text.length()
                && text.charAt(index + 1) == '-'
                && index + 2 < text.length()
                && text.charAt(index + 2) <= 0x20;
    }

    private static void addSchemaStatement(List<String> statements, StringBuilder current) {
        if (!current.toString().trim().isEmpty()) statements.add(current.toString().trim());
    }

    private static List<SchemaToken> tokenizeSchemaStatement(String statement) {
        List<SchemaToken> tokens = new ArrayList<>();
        for (int i = 0; i < statement.length();) {
            char character = statement.charAt(i);
            if (Character.isWhitespace(character)) {
                i++;
                continue;
            }
            if (character == '"') {
                throw new IllegalStateException("Double-quoted SQL is ambiguous in the schema.");
            }
            if (character == '\'' || character == '`') {
                char quote = character;
                StringBuilder value = new StringBuilder();
                boolean closed = false;
                i++;
                while (i < statement.length()) {
                    character = statement.charAt(i++);
                    if (character == '\\' && i < statement.length()) {
                        char escaped = statement.charAt(i++);
                        if (escaped == quote && quote != '`') {
                            throw new IllegalStateException("Backslash-escaped quotes are ambiguous in the schema.");
                        }
                        value.append(character).append(escaped);
                    } else if (character == quote) {
                        if (i < statement.length() && statement.charAt(i) == quote) {
                            value.append(quote);
                            i++;
                        } else {
                            closed = true;
                            break;
                        }
                    } else {
                        value.append(character);
                    }
                }
                if (!closed) throw new IllegalStateException("Schema contains an unterminated quoted value.");
                tokens.add(new SchemaToken(value.toString(),
                        quote == '\'' ? SchemaToken.LITERAL : SchemaToken.IDENTIFIER));
            } else if (isIdentifierStart(character)) {
                int start = i++;
                while (i < statement.length() && isIdentifierPart(statement.charAt(i))) i++;
                tokens.add(new SchemaToken(statement.substring(start, i), SchemaToken.IDENTIFIER));
            } else if (Character.isDigit(character)) {
                int start = i++;
                while (i < statement.length()
                        && (Character.isDigit(statement.charAt(i)) || statement.charAt(i) == '.')) i++;
                tokens.add(new SchemaToken(statement.substring(start, i), SchemaToken.NUMBER));
            } else {
                tokens.add(new SchemaToken(String.valueOf(character), SchemaToken.SYMBOL));
                i++;
            }
        }
        return tokens;
    }

    private static boolean isIdentifierStart(char character) {
        return Character.isLetter(character) || character == '_' || character == '$';
    }

    private static boolean isIdentifierPart(char character) {
        return isIdentifierStart(character) || Character.isDigit(character);
    }

    private static boolean matchesTokens(List<SchemaToken> tokens, String... expected) {
        if (tokens.size() != expected.length) return false;
        for (int i = 0; i < expected.length; i++) {
            if (tokens.get(i).kind != SchemaToken.IDENTIFIER
                    || !tokens.get(i).text.equalsIgnoreCase(expected[i])) return false;
        }
        return true;
    }

    private static void validateCreateTableStatement(List<SchemaToken> tokens, Set<String> seenTables) {
        if (tokens.size() < 10 || !isWord(tokens, 0, "CREATE") || !isWord(tokens, 1, "TABLE")
                || !isWord(tokens, 2, "IF") || !isWord(tokens, 3, "NOT")
                || !isWord(tokens, 4, "EXISTS")) {
            throw new IllegalStateException("Schema contains an unsupported SQL statement.");
        }
        QualifiedName tableName = readQualifiedName(tokens, 5);
        String table = tableName.name.toLowerCase(Locale.ROOT);
        if (tableName.qualifier != null && !TEST_DATABASE.equalsIgnoreCase(tableName.qualifier)) {
            throw new IllegalStateException("Schema references a table outside " + TEST_DATABASE + ".");
        }
        if (!TEST_SCHEMA_TABLES.contains(table) || !seenTables.add(table)
                || tableName.nextToken >= tokens.size()
                || !isSymbol(tokens, tableName.nextToken, "(")) {
            throw new IllegalStateException("Schema contains an unsupported or duplicate table definition.");
        }
        validateQualifiedNames(tokens);
        int depth = 0;
        int closingIndex = -1;
        for (int i = tableName.nextToken; i < tokens.size(); i++) {
            if (isSymbol(tokens, i, "(")) depth++;
            if (isSymbol(tokens, i, ")")) {
                if (--depth < 0) throw new IllegalStateException("Schema table definition has unbalanced parentheses.");
                if (depth == 0) {
                    closingIndex = i;
                    break;
                }
            }
        }
        if (closingIndex < 0 || depth != 0 || tokens.size() != closingIndex + 4
                || !isWord(tokens, closingIndex + 1, "ENGINE")
                || !isSymbol(tokens, closingIndex + 2, "=")
                || !isWord(tokens, closingIndex + 3, "InnoDB")) {
            throw new IllegalStateException("Schema table definition has unsupported trailing SQL.");
        }
    }

    private static QualifiedName readQualifiedName(List<SchemaToken> tokens, int start) {
        if (start >= tokens.size() || tokens.get(start).kind != SchemaToken.IDENTIFIER
                || tokens.get(start).text.indexOf('.') >= 0) {
            throw new IllegalStateException("Schema contains an ambiguous object name.");
        }
        String first = tokens.get(start).text;
        if (start + 2 < tokens.size() && isSymbol(tokens, start + 1, ".")) {
            if (tokens.get(start + 2).kind != SchemaToken.IDENTIFIER
                    || tokens.get(start + 2).text.indexOf('.') >= 0) {
                throw new IllegalStateException("Schema contains an ambiguous qualified object name.");
            }
            return new QualifiedName(first, tokens.get(start + 2).text, start + 3);
        }
        return new QualifiedName(null, first, start + 1);
    }

    private static void validateQualifiedNames(List<SchemaToken> tokens) {
        for (int i = 0; i + 2 < tokens.size(); i++) {
            SchemaToken qualifier = tokens.get(i);
            if (qualifier.kind == SchemaToken.IDENTIFIER && isSymbol(tokens, i + 1, ".")
                    && tokens.get(i + 2).kind == SchemaToken.IDENTIFIER
                    && !TEST_DATABASE.equalsIgnoreCase(qualifier.text)) {
                throw new IllegalStateException("Schema contains a qualified reference outside "
                        + TEST_DATABASE + ".");
            }
        }
    }

    private static boolean isWord(List<SchemaToken> tokens, int index, String expected) {
        return index < tokens.size() && tokens.get(index).kind == SchemaToken.IDENTIFIER
                && tokens.get(index).text.equalsIgnoreCase(expected);
    }

    private static boolean isSymbol(List<SchemaToken> tokens, int index, String expected) {
        return index < tokens.size() && tokens.get(index).kind == SchemaToken.SYMBOL
                && tokens.get(index).text.equals(expected);
    }

    private static final class SchemaToken {
        private static final int IDENTIFIER = 0;
        private static final int LITERAL = 1;
        private static final int NUMBER = 2;
        private static final int SYMBOL = 3;
        private final String text;
        private final int kind;

        private SchemaToken(String text, int kind) {
            this.text = text;
            this.kind = kind;
        }
    }

    private static final class QualifiedName {
        private final String qualifier;
        private final String name;
        private final int nextToken;

        private QualifiedName(String qualifier, String name, int nextToken) {
            this.qualifier = qualifier;
            this.name = name;
            this.nextToken = nextToken;
        }
    }

    private static void testAdministratorMoveAndFreshProcessRestore(Fixture administrator) throws Exception {
        ParkingService service = administratorService(administrator);
        require(service.moveCampusMapLandmark("LIBRARY", 0.71345, 0.27126),
                "Administrator landmark move was rejected.");
        captureTestLandmarkState("LIBRARY", 0.7135, 0.2713, administrator.userId);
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
        captureTestLandmarkState(defaults, administrator.userId);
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
        try (Connection connection = DatabaseConnection.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement account = connection.prepareStatement(
                    "INSERT INTO user_accounts (user_id, username, password_hash, user_role, full_name, "
                            + "profile_info, registration_status) VALUES (?, ?, ?, ?, ?, '', 'APPROVED')")) {
                account.setString(1, userId);
                account.setString(2, username);
                account.setString(3, PasswordHasher.hash(TEST_PASSWORD));
                account.setString(4, role.name());
                account.setString(5, "Campus Map Integration " + role.getLabel());
                account.executeUpdate();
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
        return new Fixture(userId, username);
    }

    private static ParkingService administratorService(Fixture administrator) {
        ParkingService service = new ParkingService();
        require(service.login(administrator.username, TEST_PASSWORD, UserType.PARKING_ADMINISTRATOR) != null,
                "Test Administrator could not log in.");
        return service;
    }

    private static LandmarkRow findLandmark(String landmarkId) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection()) {
            LandmarkRow row = readLandmark(connection, landmarkId);
            if (row == null) throw new AssertionError("Landmark was not persisted: " + landmarkId);
            return row;
        }
    }

    private static Map<String, LandmarkRow> readLandmarks() throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT landmark_id, x_coordinate, y_coordinate, updated_at, updated_by "
                             + "FROM campus_map_landmarks ORDER BY landmark_id");
             ResultSet results = statement.executeQuery()) {
            Map<String, LandmarkRow> landmarks = new LinkedHashMap<>();
            while (results.next()) {
                landmarks.put(results.getString("landmark_id"), new LandmarkRow(
                        results.getBigDecimal("x_coordinate"), results.getBigDecimal("y_coordinate"),
                        results.getTimestamp("updated_at"), results.getString("updated_by")));
            }
            return landmarks;
        }
    }

    private static LandmarkRow readLandmark(Connection connection, String landmarkId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT x_coordinate, y_coordinate, updated_at, updated_by "
                        + "FROM campus_map_landmarks WHERE landmark_id = ?")) {
            statement.setString(1, landmarkId);
            try (ResultSet results = statement.executeQuery()) {
                if (!results.next()) return null;
                return new LandmarkRow(results.getBigDecimal("x_coordinate"),
                        results.getBigDecimal("y_coordinate"), results.getTimestamp("updated_at"),
                        results.getString("updated_by"));
            }
        }
    }

    private static void captureTestLandmarkState(String landmarkId, double expectedX, double expectedY,
                                                  String administratorId) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection()) {
            LandmarkRow current = readLandmark(connection, landmarkId);
            if (current != null && current.isOwnedTestValue(expectedX, expectedY, administratorId)) {
                LAST_TEST_LANDMARK_STATE.put(landmarkId, current);
            } else {
                System.err.println("WARNING: map landmark changed before its test-owned state could be captured: "
                        + landmarkId);
            }
        }
    }

    private static void captureTestLandmarkState(CampusMapLayout expectedLayout, String administratorId)
            throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection()) {
            for (Map.Entry<String, CampusMapLayout.Point> entry : expectedLayout.getLocations().entrySet()) {
                CampusMapLayout.Point expected = entry.getValue();
                LandmarkRow current = readLandmark(connection, entry.getKey());
                if (current != null && current.isOwnedTestValue(
                        expected.getX(), expected.getY(), administratorId)) {
                    LAST_TEST_LANDMARK_STATE.put(entry.getKey(), current);
                } else {
                    System.err.println("WARNING: map landmark changed before its test-owned state could be captured: "
                            + entry.getKey());
                }
            }
        }
    }

    private static void cleanupTestData() throws SQLException {
        if (GENERATED_USER_IDS.isEmpty() && LAST_TEST_LANDMARK_STATE.isEmpty()) return;
        try (Connection connection = DatabaseConnection.getConnection()) {
            boolean mapLockAcquired = false;
            try {
                try (PreparedStatement lock = connection.prepareStatement(
                        "SELECT GET_LOCK('parking_kaboss_campus_map_layout', 10)");
                     ResultSet result = lock.executeQuery()) {
                    if (!result.next() || result.getInt(1) != 1) {
                        throw new SQLException("Timed out waiting to restore the campus map test fixture.");
                    }
                    mapLockAcquired = true;
                }
                connection.setAutoCommit(false);
                try {
                    restoreLandmarks(connection);
                    deleteRowsByIds(connection, "student_profiles", "user_id", GENERATED_USER_IDS);
                    deleteRowsByIds(connection, "personnel_profiles", "user_id", GENERATED_USER_IDS);
                    deleteUnreferencedGeneratedAccounts(connection);
                    connection.commit();
                } catch (SQLException | RuntimeException | Error ex) {
                    try {
                        connection.rollback();
                    } catch (SQLException rollbackError) {
                        ex.addSuppressed(rollbackError);
                    }
                    throw ex;
                }
            } finally {
                if (mapLockAcquired) {
                    try (PreparedStatement unlock = connection.prepareStatement(
                            "SELECT RELEASE_LOCK('parking_kaboss_campus_map_layout')");
                         ResultSet result = unlock.executeQuery()) {
                        if (!result.next() || result.getInt(1) != 1) {
                            throw new SQLException("Unable to release the campus map restoration lock.");
                        }
                    }
                }
            }
        }
    }

    private static void deleteUnreferencedGeneratedAccounts(Connection connection) throws SQLException {
        if (GENERATED_USER_IDS.isEmpty()) return;
        String placeholders = String.join(", ", java.util.Collections.nCopies(GENERATED_USER_IDS.size(), "?"));
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM user_accounts WHERE user_id IN (" + placeholders + ") "
                        + "AND NOT EXISTS (SELECT 1 FROM campus_map_landmarks "
                        + "WHERE updated_by = user_accounts.user_id)")) {
            int parameter = 1;
            for (String id : GENERATED_USER_IDS) statement.setString(parameter++, id);
            int deleted = statement.executeUpdate();
            if (deleted != GENERATED_USER_IDS.size()) {
                System.err.println("WARNING: retained a generated account still referenced by an externally "
                        + "changed campus-map landmark.");
            }
        }
    }

    private static void restoreLandmarks(Connection connection) throws SQLException {
        if (ORIGINAL_LANDMARKS == null) return;
        for (Map.Entry<String, LandmarkRow> entry : LAST_TEST_LANDMARK_STATE.entrySet()) {
            String landmarkId = entry.getKey();
            LandmarkRow testState = entry.getValue();
            LandmarkRow original = ORIGINAL_LANDMARKS.get(landmarkId);
            if (original == null) {
                if (!GENERATED_USER_IDS.contains(testState.updatedBy)) continue;
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM campus_map_landmarks WHERE landmark_id = ? "
                                + "AND x_coordinate = ? AND y_coordinate = ? AND updated_by <=> ? "
                                + "AND updated_at = ?")) {
                    statement.setString(1, landmarkId);
                    statement.setBigDecimal(2, testState.xCoordinate);
                    statement.setBigDecimal(3, testState.yCoordinate);
                    statement.setString(4, testState.updatedBy);
                    statement.setTimestamp(5, testState.updatedAt);
                    if (statement.executeUpdate() == 0) {
                        System.err.println("WARNING: leaving externally changed test-created landmark untouched: "
                                + landmarkId);
                    }
                }
                continue;
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE campus_map_landmarks SET x_coordinate = ?, y_coordinate = ?, "
                            + "updated_at = ?, updated_by = ? WHERE landmark_id = ? "
                            + "AND x_coordinate = ? AND y_coordinate = ? AND updated_by <=> ? AND updated_at = ?")) {
                statement.setBigDecimal(1, original.xCoordinate);
                statement.setBigDecimal(2, original.yCoordinate);
                statement.setTimestamp(3, original.updatedAt);
                statement.setString(4, original.updatedBy);
                statement.setString(5, landmarkId);
                statement.setBigDecimal(6, testState.xCoordinate);
                statement.setBigDecimal(7, testState.yCoordinate);
                statement.setString(8, testState.updatedBy);
                statement.setTimestamp(9, testState.updatedAt);
                if (statement.executeUpdate() == 0) {
                    System.err.println("WARNING: leaving externally changed landmark untouched: " + landmarkId);
                }
            }
        }
    }

    private static void deleteRowsByIds(Connection connection, String table, String column,
                                        Set<String> ids) throws SQLException {
        if (ids.isEmpty()) return;
        String placeholders = String.join(", ", java.util.Collections.nCopies(ids.size(), "?"));
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM " + table + " WHERE " + column + " IN (" + placeholders + ")")) {
            int parameter = 1;
            for (String id : ids) statement.setString(parameter++, id);
            statement.executeUpdate();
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
        private final BigDecimal xCoordinate;
        private final BigDecimal yCoordinate;
        private final double x;
        private final double y;
        private final Timestamp updatedAt;
        private final String updatedBy;

        private LandmarkRow(BigDecimal x, BigDecimal y, Timestamp updatedAt, String updatedBy) {
            this.xCoordinate = x;
            this.yCoordinate = y;
            this.x = x.doubleValue();
            this.y = y.doubleValue();
            this.updatedAt = updatedAt;
            this.updatedBy = updatedBy;
        }

        private boolean isOwnedTestValue(double expectedX, double expectedY, String expectedUpdater) {
            return xCoordinate.compareTo(BigDecimal.valueOf(expectedX).setScale(4)) == 0
                    && yCoordinate.compareTo(BigDecimal.valueOf(expectedY).setScale(4)) == 0
                    && expectedUpdater.equals(updatedBy);
        }
    }
}
