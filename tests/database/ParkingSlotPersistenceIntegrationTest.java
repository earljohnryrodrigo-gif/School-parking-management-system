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
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/** Opt-in MySQL slot-management tests; all setup and writes are restricted to parking_kaboss_test. */
public final class ParkingSlotPersistenceIntegrationTest {
    private static final String TEST_DATABASE = "parking_kaboss_test";
    private static final String TEST_LOCK_NAME = "parking_kaboss_test_integration_suite";
    private static final int TEST_LOCK_TIMEOUT_SECONDS = 30;
    private static final String TEST_PASSWORD = "ParkingTest!Pass1";
    private static final AccountRepository REPOSITORY = new AccountRepository();
    private static final Set<String> GENERATED_USER_IDS = new LinkedHashSet<>();
    private static final Set<String> GENERATED_SLOT_NUMBERS = new LinkedHashSet<>();
    private static final Set<String> GENERATED_RESERVATION_IDS = new LinkedHashSet<>();
    private static final Set<String> GENERATED_PARKING_RECORD_IDS = new LinkedHashSet<>();
    private static final Set<String> APPROVED_JDBC_OPTIONS = Set.of();
    private static final Set<String> TEST_SCHEMA_TABLES = Set.of(
            "user_accounts", "student_profiles", "personnel_profiles", "parking_slots", "vehicles",
            "vehicle_applications", "vehicle_application_payments", "reservations", "parking_records",
            "vehicle_reminders", "campus_map_landmarks", "admin_activity_log");

    private ParkingSlotPersistenceIntegrationTest() { }

    public static void main(String[] args) throws Exception {
        requireTestDatabaseUrl();
        try (Connection lockConnection = acquireTestLock()) {
            try {
                initializeTestSchema();
                Fixture administrator = createFixture(UserType.PARKING_ADMINISTRATOR);
                Fixture visitor = createFixture(UserType.VISITOR);

                testSlotLifecycleAndRestart(administrator);
                testReservationDeletionProtection(administrator, visitor);
                testParkingRecordDeletionProtection(administrator, visitor);
                testAuthorization(administrator, visitor);
                System.out.println("PASS: isolated MySQL parking slot persistence integration tests.");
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
            throw new IllegalStateException("PARKING_DB_URL must target the isolated "
                    + TEST_DATABASE + " database.");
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

    private static void testSlotLifecycleAndRestart(Fixture administrator) throws Exception {
        ParkingService service = administratorService(administrator);
        String slotNumber = createStudentSlot(service, "Standard");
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
        ParkingService service = administratorService(administrator);
        String slotNumber = createStudentSlot(service, "Standard");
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

        ParkingService historicalService = administratorService(administrator);
        String historicalSlot = createStudentSlot(historicalService, "Standard");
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
        ParkingService service = administratorService(administrator);
        String slotNumber = createStudentSlot(service, "Standard");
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
        String slotNumber = createStudentSlot(administratorService(administrator), "Standard");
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
        GENERATED_USER_IDS.add(userId);
        return new Fixture(userId, username, fullName);
    }

    private static String createStudentSlot(ParkingService service, String slotType) throws SQLException {
        for (int attempt = 0; attempt < 200; attempt++) {
            String slotNumber = unusedStudentSlot();
            String result = service.addSlot(slotNumber, slotType, "Student");
            if ("OK".equals(result)) {
                GENERATED_SLOT_NUMBERS.add(slotNumber);
                return slotNumber;
            }
            if (!("Slot " + slotNumber + " already exists.").equals(result)) {
                throw new AssertionError("Could not create test parking slot: " + result);
            }
        }
        throw new IllegalStateException("Could not allocate a unique Student slot after repeated collisions.");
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
        GENERATED_RESERVATION_IDS.add(reservationId);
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
        GENERATED_PARKING_RECORD_IDS.add(recordId);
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

    private static void cleanupTestData() throws SQLException {
        if (GENERATED_USER_IDS.isEmpty() && GENERATED_SLOT_NUMBERS.isEmpty()
                && GENERATED_RESERVATION_IDS.isEmpty() && GENERATED_PARKING_RECORD_IDS.isEmpty()) return;

        try (Connection connection = DatabaseConnection.getConnection()) {
            connection.setAutoCommit(false);
            try {
                deleteRowsByIds(connection, "admin_activity_log", "admin_id", GENERATED_USER_IDS);
                deleteRowsByIds(connection, "parking_records", "record_id", GENERATED_PARKING_RECORD_IDS);
                deleteRowsByIds(connection, "parking_records", "user_id", GENERATED_USER_IDS);
                deleteRowsByIds(connection, "reservations", "reservation_id", GENERATED_RESERVATION_IDS);
                deleteRowsByIds(connection, "reservations", "requester_id", GENERATED_USER_IDS);
                deleteRowsByIds(connection, "student_profiles", "user_id", GENERATED_USER_IDS);
                deleteRowsByIds(connection, "personnel_profiles", "user_id", GENERATED_USER_IDS);
                for (String slotNumber : GENERATED_SLOT_NUMBERS) {
                    try (PreparedStatement statement = connection.prepareStatement(
                            "DELETE FROM parking_slots WHERE slot_number = ? "
                                    + "AND NOT EXISTS (SELECT 1 FROM reservations WHERE slot_number = ?) "
                                    + "AND NOT EXISTS (SELECT 1 FROM parking_records WHERE slot_number = ?)")) {
                        statement.setString(1, slotNumber);
                        statement.setString(2, slotNumber);
                        statement.setString(3, slotNumber);
                        statement.executeUpdate();
                    }
                }
                deleteRowsByIds(connection, "user_accounts", "user_id", GENERATED_USER_IDS);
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
