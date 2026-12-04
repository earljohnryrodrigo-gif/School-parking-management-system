package database;

import model.Vehicle;
import model.VehicleApplication;
import model.UserType;
import security.PasswordHasher;
import service.ParkingService;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/** Opt-in MySQL vehicle persistence tests; every database operation is restricted to parking_kaboss_test. */
public final class VehiclePersistenceIntegrationTest {
    private static final String TEST_DATABASE = "parking_kaboss_test";
    private static final String TEST_LOCK_NAME = "parking_kaboss_test_integration_suite";
    private static final int TEST_LOCK_TIMEOUT_SECONDS = 30;
    private static final String TEST_PASSWORD = "ParkingTest!Pass1";
    private static final AccountRepository REPOSITORY = new AccountRepository();
    private static final Set<String> GENERATED_USER_IDS = new LinkedHashSet<>();
    private static final Set<String> GENERATED_USERNAMES = new LinkedHashSet<>();
    private static final Set<String> APPROVED_JDBC_OPTIONS = Set.of();
    private static final Set<String> TEST_SCHEMA_TABLES = Set.of(
            "user_accounts", "student_profiles", "personnel_profiles", "parking_slots", "vehicles",
            "vehicle_applications", "vehicle_application_payments", "reservations", "parking_records",
            "vehicle_reminders", "campus_map_landmarks", "admin_activity_log");

    private VehiclePersistenceIntegrationTest() { }

    public static void main(String[] args) throws Exception {
        if (args.length == 5 && "--restart-check".equals(args[0])) {
            runRestartCheck(args);
            return;
        }
        requireTestDatabaseUrl();
        try (Connection lockConnection = acquireTestLock()) {
            try {
                initializeTestSchema();
                Fixture administrator = createAdministrator();

                testStudentInitialAndPaidRegistration(administrator);
                testPersonnelFirstVehiclePersistence();
                testRegistrationRejectionAndResubmission(administrator);
                testDuplicatePlateDoesNotChangeMemoryState();
                testVehicleEditingAndHistoryDeletionGuard(administrator);
                testExpiredAndEarlyRenewal(administrator);
                testConcurrentRenewalSubmission();
                testReminderPersistence(administrator);

                System.out.println("PASS: isolated MySQL vehicle persistence integration tests.");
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

    private static void testStudentInitialAndPaidRegistration(Fixture administrator) throws Exception {
        String username = unique("student");
        String studentNumber = unique("SN");
        ParkingService signup = new ParkingService();
        require("OK".equals(signup.submitStudentRegistration("Integration Student", studentNumber,
                        "Test Program", username, TEST_PASSWORD, "Car", uniquePlate())),
                "The existing Student initial-registration flow changed.");
        GENERATED_USERNAMES.add(username);
        trackGeneratedUser(username);

        ParkingService admin = administratorService(administrator);
        require("OK".equals(admin.approveInitialAccountRegistration(username)),
                "The existing Student initial approval flow failed.");

        ParkingService owner = new ParkingService();
        require(owner.login(username, TEST_PASSWORD, UserType.STUDENT) != null,
                "Student could not log in after initial approval.");
        List<Vehicle> initialVehicles = owner.getVehicles();
        require(initialVehicles.size() == 1, "The initial Student vehicle was not restored.");
        Vehicle initialVehicle = initialVehicles.get(0);
        VehicleApplication initialApplication = owner.getLatestVehicleApplication(initialVehicle.getVehicleId());
        require(initialApplication != null && initialApplication.getFeeAmount() == 0
                        && "APPROVED".equalsIgnoreCase(initialApplication.getStatus()),
                "The initial Student application did not retain its free, approved state.");

        require(owner.getVehicleRegistrationFee() == 1500,
                "An additional vehicle must cost 1500.");
        String additionalPlate = uniquePlate();
        require("OK".equals(owner.submitVehicleRegistration("Integration Student", studentNumber,
                        "Test Program", "SUV", additionalPlate)),
                "Additional Student vehicle registration was not persisted.");
        Vehicle addedVehicle = owner.getVehicles().stream()
                .filter(vehicle -> additionalPlate.equals(vehicle.getPlateNumber()))
                .findFirst().orElseThrow(() -> new AssertionError("Additional vehicle was not cached after commit."));
        VehicleApplication application = owner.getLatestVehicleApplication(addedVehicle.getVehicleId());
        require(application != null && application.getFeeAmount() == 1500,
                "The additional registration fee was not persisted.");

        ParkingService restartedOwner = new ParkingService();
        require(restartedOwner.login(username, TEST_PASSWORD, UserType.STUDENT) != null,
                "Student could not log in after service restart.");
        VehicleApplication restored = restartedOwner.getLatestVehicleApplication(addedVehicle.getVehicleId());
        require(restored != null && "PENDING".equalsIgnoreCase(restored.getStatus())
                        && restored.getFeeAmount() == 1500,
                "The additional registration was not restored after restart.");
        ParkingService adminBeforePayment = administratorService(administrator);
        require(!"OK".equals(adminBeforePayment.approveVehicleApplication(application.getApplicationId())),
                "A fee-bearing application was approved without verified payment.");
        require(countPendingPayments(application.getApplicationId()) == 0,
                "The test application already has a pending payment before submission.");

        byte[] firstProof = receiptImage(1);
        require("OK".equals(restartedOwner.submitVehiclePayment(application.getApplicationId(),
                        "GCash", "FIRST-" + unique("REF"), firstProof)),
                "Initial payment proof submission failed.");
        ParkingService adminForRejection = administratorService(administrator);
        adminForRejection.getVehicles();
        require(countPendingPayments(application.getApplicationId()) == 1,
                "The test application's pending payment was not persisted.");
        require("OK".equals(adminForRejection.rejectVehiclePayment(application.getApplicationId(),
                        "Receipt reference is unreadable.")),
                "Payment rejection failed.");
        require(countPendingPayments(application.getApplicationId()) == 0,
                "Rejected test payment remained pending.");

        ParkingService ownerAfterRejection = new ParkingService();
        require(ownerAfterRejection.login(username, TEST_PASSWORD, UserType.STUDENT) != null,
                "Student could not log in after payment rejection.");
        VehicleApplication rejectedPayment = ownerAfterRejection.getLatestVehicleApplication(addedVehicle.getVehicleId());
        require("REJECTED".equalsIgnoreCase(rejectedPayment.getPaymentStatus())
                        && "Receipt reference is unreadable.".equals(rejectedPayment.getPaymentRejectionReason()),
                "Payment rejection details were not restored.");
        byte[] secondProof = receiptImage(2);
        require("OK".equals(ownerAfterRejection.submitVehiclePayment(application.getApplicationId(),
                        "Maya", "SECOND-" + unique("REF"), secondProof)),
                "Resubmitted payment proof failed.");
        require(countRows("vehicle_application_payments", "application_id", application.getApplicationId()) == 2,
                "Resubmission overwrote or lost payment history.");

        ParkingService adminForApproval = administratorService(administrator);
        adminForApproval.getVehicles();
        require(countPendingPayments(application.getApplicationId()) == 1,
                "The resubmitted test payment was not pending.");
        require("OK".equals(adminForApproval.verifyVehiclePayment(application.getApplicationId())),
                "Payment verification failed.");
        require(countPendingPayments(application.getApplicationId()) == 0,
                "Verified test payment remained pending.");
        require(Arrays.equals(secondProof, adminForApproval.getVehiclePaymentProof(application.getApplicationId())),
                "The latest submitted proof was not restored for verification.");
        require("OK".equals(adminForApproval.approveVehicleApplication(application.getApplicationId())),
                "Verified registration approval failed.");

        ParkingService ownerAfterApproval = new ParkingService();
        require(ownerAfterApproval.login(username, TEST_PASSWORD, UserType.STUDENT) != null,
                "Student could not log in after vehicle approval.");
        Vehicle approved = findVehicle(ownerAfterApproval.getVehicles(), addedVehicle.getVehicleId());
        require(approved != null && "APPROVED".equalsIgnoreCase(approved.getRegistrationStatus())
                        && LocalDate.now().plusMonths(5).equals(approved.getExpirationDate()),
                "Vehicle approval dates/status were not restored.");
        VehicleApplication approvedApplication =
                ownerAfterApproval.getLatestVehicleApplication(addedVehicle.getVehicleId());
        require("APPROVED".equalsIgnoreCase(approvedApplication.getStatus())
                        && "VERIFIED".equalsIgnoreCase(approvedApplication.getPaymentStatus()),
                "Approved application/payment state was not restored.");
        verifyFreshProcessRestoration(username, addedVehicle.getVehicleId(),
                approvedApplication.getApplicationId());
        require(paymentStatus(application.getApplicationId(), 1).equals("REJECTED")
                        && paymentStatus(application.getApplicationId(), 2).equals("VERIFIED"),
                "Rejected and resubmitted payment records were not retained.");
        require(Arrays.equals(firstProof, paymentProof(application.getApplicationId(), 1))
                        && Arrays.equals(secondProof, paymentProof(application.getApplicationId(), 2))
                        && "Receipt reference is unreadable.".equals(
                        paymentRejectionReason(application.getApplicationId(), 1)),
                "Payment proofs or prior rejection details were lost from history.");
    }

    private static void verifyFreshProcessRestoration(String username, String vehicleId,
                                                      String applicationId) throws Exception {
        String javaName = System.getProperty("os.name").toLowerCase().contains("win")
                ? "java.exe" : "java";
        String javaCommand = Path.of(System.getProperty("java.home"), "bin", javaName).toString();
        Process process = new ProcessBuilder(javaCommand, "-cp", System.getProperty("java.class.path"),
                VehiclePersistenceIntegrationTest.class.getName(), "--restart-check", username,
                UserType.STUDENT.name(), vehicleId, applicationId)
                .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exitCode = process.waitFor();
        require(exitCode == 0, "Fresh JVM could not restore persisted vehicle state: " + output);
    }

    private static void runRestartCheck(String[] args) {
        try {
            requireTestDatabaseUrl();
            ParkingService service = new ParkingService();
            require(service.login(args[1], TEST_PASSWORD, UserType.valueOf(args[2])) != null,
                    "Owner could not log in in a fresh JVM.");
            Vehicle vehicle = findVehicle(service.getVehicles(), args[3]);
            VehicleApplication application = service.getLatestVehicleApplication(args[3]);
            require(vehicle != null && "APPROVED".equalsIgnoreCase(vehicle.getRegistrationStatus()),
                    "Approved vehicle was not restored in a fresh JVM.");
            require(application != null && args[4].equals(application.getApplicationId())
                            && "APPROVED".equalsIgnoreCase(application.getStatus())
                            && "VERIFIED".equalsIgnoreCase(application.getPaymentStatus()),
                    "Approved application/payment was not restored in a fresh JVM.");
        } catch (Exception ex) {
            throw new IllegalStateException("Fresh-process persistence check failed.", ex);
        }
    }

    private static void testPersonnelFirstVehiclePersistence() throws Exception {
        Fixture personnel = createOwner(UserType.SCHOOL_PERSONNEL, LocalDate.now().plusMonths(2), false);
        ParkingService owner = ownerService(personnel);
        require(owner.getVehicleRegistrationFee() == 0,
                "A first Personnel vehicle must be free.");
        require("OK".equals(owner.submitVehicleRegistration(personnel.fullName, personnel.identificationNumber,
                        personnel.program, "Motorcycle", uniquePlate())),
                "Personnel first vehicle registration failed.");
        Vehicle added = owner.getVehicles().stream()
                .filter(vehicle -> !vehicle.getVehicleId().equals(personnel.vehicleId))
                .findFirst().orElseThrow(() -> new AssertionError("Personnel vehicle was not cached after commit."));
        ParkingService restarted = ownerService(personnel);
        VehicleApplication application = restarted.getLatestVehicleApplication(added.getVehicleId());
        require(application != null && application.getFeeAmount() == 0,
                "The first Personnel vehicle must remain free.");
    }

    private static void testRegistrationRejectionAndResubmission(Fixture administrator) throws Exception {
        Fixture ownerFixture = createOwner(UserType.STUDENT, LocalDate.now().plusMonths(2), true);
        ParkingService owner = ownerService(ownerFixture);
        String plate = uniquePlate();
        require("OK".equals(owner.submitVehicleRegistration(ownerFixture.fullName,
                        ownerFixture.identificationNumber, ownerFixture.program, "Sedan", plate)),
                "Registration application for rejection test failed.");
        Vehicle rejectedVehicle = owner.getVehicles().stream()
                .filter(vehicle -> plate.equals(vehicle.getPlateNumber()))
                .findFirst().orElseThrow(() -> new AssertionError("Rejected-test vehicle was not stored."));
        String rejectedApplicationId =
                owner.getLatestVehicleApplication(rejectedVehicle.getVehicleId()).getApplicationId();
        ParkingService admin = administratorService(administrator);
        require("OK".equals(admin.rejectVehicleApplication(rejectedApplicationId, "Test rejection reason.")),
                "Vehicle application rejection failed.");

        ParkingService afterRejection = ownerService(ownerFixture);
        VehicleApplication rejected =
                afterRejection.getLatestVehicleApplication(rejectedVehicle.getVehicleId());
        require("REJECTED".equalsIgnoreCase(rejected.getStatus())
                        && "Test rejection reason.".equals(rejected.getRejectionReason()),
                "Application rejection and its reason were not restored.");
        require("REJECTED".equalsIgnoreCase(
                        findVehicle(afterRejection.getVehicles(), rejectedVehicle.getVehicleId()).getRegistrationStatus()),
                "Rejected registration status was not restored.");
        require("OK".equals(afterRejection.submitVehicleRegistration(ownerFixture.fullName,
                        ownerFixture.identificationNumber, ownerFixture.program, "SUV", plate)),
                "Rejected registration could not be resubmitted.");
        VehicleApplication resubmitted =
                afterRejection.getLatestVehicleApplication(rejectedVehicle.getVehicleId());
        require(resubmitted != null && !resubmitted.getApplicationId().equals(rejectedApplicationId)
                        && "PENDING".equalsIgnoreCase(resubmitted.getStatus()),
                "Resubmission did not create a new application record.");
    }

    private static void testVehicleEditingAndHistoryDeletionGuard(Fixture administrator) throws Exception {
        Fixture ownerFixture = createOwner(UserType.STUDENT, LocalDate.now().plusMonths(2), true);
        ParkingService owner = ownerService(ownerFixture);
        Vehicle vehicle = findVehicle(owner.getVehicles(), ownerFixture.vehicleId);
        String updatedPlate = uniquePlate();
        ParkingService admin = administratorService(administrator);
        require("OK".equals(admin.updateVehicle(vehicle.getVehicleId(), updatedPlate,
                        vehicle.getVehicleType(), vehicle.getExpirationDate())),
                "Vehicle edit was not persisted.");
        Vehicle restarted = findVehicle(ownerService(ownerFixture).getVehicles(), vehicle.getVehicleId());
        require(updatedPlate.equals(restarted.getPlateNumber()), "Vehicle edit was not restored after restart.");
        require(!"OK".equals(admin.deleteVehicle(vehicle.getVehicleId())),
                "A vehicle with application history was physically deleted.");
        require(REPOSITORY.findVehiclesForOwner(ownerFixture.userId).stream()
                        .anyMatch(row -> row.getVehicleId().equals(vehicle.getVehicleId())),
                "A vehicle with application history disappeared from MySQL.");
    }

    private static void testDuplicatePlateDoesNotChangeMemoryState() throws Exception {
        Fixture ownerFixture = createOwner(UserType.STUDENT, LocalDate.now().plusMonths(2), true);
        Fixture otherOwner = createOwner(UserType.STUDENT, LocalDate.now().plusMonths(2), true);
        ParkingService owner = ownerService(ownerFixture);
        int vehicleCount = owner.getVehicles().size();
        int persistedCount = countVehicles(ownerFixture.userId);
        Vehicle otherVehicle = findVehicle(ownerService(otherOwner).getVehicles(), otherOwner.vehicleId);
        String result = owner.submitVehicleRegistration(ownerFixture.fullName,
                ownerFixture.identificationNumber, ownerFixture.program, "SUV", otherVehicle.getPlateNumber());
        require(!"OK".equals(result), "A duplicate plate was accepted.");
        require(owner.getVehicles().size() == vehicleCount && countVehicles(ownerFixture.userId) == persistedCount,
                "A failed duplicate registration changed memory or database state.");
    }

    private static void testExpiredAndEarlyRenewal(Fixture administrator) throws Exception {
        Fixture expiredOwner = createOwner(UserType.STUDENT, LocalDate.now().minusDays(2), true);
        ParkingService expiredService = ownerService(expiredOwner);
        require(expiredService.getVehicleRenewalFee(expiredOwner.vehicleId) == 1000,
                "Expired renewal must cost 1000.");
        require("OK".equals(expiredService.submitVehicleRenewal(expiredOwner.vehicleId,
                        expiredOwner.fullName, expiredOwner.identificationNumber, expiredOwner.program,
                        "SUV", findVehicle(expiredService.getVehicles(), expiredOwner.vehicleId).getPlateNumber())),
                "Expired renewal submission failed.");
        VehicleApplication expiredRenewal = expiredService.getLatestVehicleApplication(expiredOwner.vehicleId);
        require(expiredRenewal.getFeeAmount() == 1000, "Expired renewal fee was not saved.");
        ParkingService adminBeforePayment = administratorService(administrator);
        require(!"OK".equals(adminBeforePayment.approveVehicleApplication(expiredRenewal.getApplicationId())),
                "Expired renewal was approved before its fee was verified.");
        byte[] proof = receiptImage(3);
        require("OK".equals(expiredService.submitVehiclePayment(expiredRenewal.getApplicationId(),
                        "Bank Transfer", unique("OR"), proof)),
                "Expired renewal payment submission failed.");
        ParkingService admin = administratorService(administrator);
        admin.getVehicles();
        require("OK".equals(admin.verifyVehiclePayment(expiredRenewal.getApplicationId())),
                "Expired renewal payment verification failed.");
        require("OK".equals(admin.approveVehicleApplication(expiredRenewal.getApplicationId())),
                "Verified expired renewal approval failed.");
        Vehicle renewed = findVehicle(ownerService(expiredOwner).getVehicles(), expiredOwner.vehicleId);
        require(LocalDate.now().plusMonths(5).equals(renewed.getExpirationDate()),
                "Renewed expiration date was not restored.");

        Fixture earlyOwner = createOwner(UserType.STUDENT, LocalDate.now().plusDays(20), true);
        ParkingService earlyService = ownerService(earlyOwner);
        require(earlyService.getVehicleRenewalFee(earlyOwner.vehicleId) == 0,
                "Early renewal must be free.");
        require("OK".equals(earlyService.submitVehicleRenewal(earlyOwner.vehicleId,
                        earlyOwner.fullName, earlyOwner.identificationNumber, earlyOwner.program,
                        "Sedan", findVehicle(earlyService.getVehicles(), earlyOwner.vehicleId).getPlateNumber())),
                "Early renewal submission failed.");
        VehicleApplication earlyRenewal = earlyService.getLatestVehicleApplication(earlyOwner.vehicleId);
        require(earlyRenewal.getFeeAmount() == 0, "Early renewal fee was not saved as free.");
        ParkingService earlyAdmin = administratorService(administrator);
        require("OK".equals(earlyAdmin.approveVehicleApplication(earlyRenewal.getApplicationId())),
                "Free early renewal approval failed.");
        Vehicle earlyRenewed = findVehicle(ownerService(earlyOwner).getVehicles(), earlyOwner.vehicleId);
        require(LocalDate.now().plusMonths(5).equals(earlyRenewed.getExpirationDate()),
                "Early renewal dates were not restored.");
    }

    private static void testConcurrentRenewalSubmission() throws Exception {
        Fixture ownerFixture = createOwner(UserType.STUDENT, LocalDate.now().plusDays(30), true);
        ParkingService first = ownerService(ownerFixture);
        ParkingService second = ownerService(ownerFixture);
        String plate = findVehicle(first.getVehicles(), ownerFixture.vehicleId).getPlateNumber();
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Future<String> firstResult = executor.submit(() -> {
                start.await();
                return first.submitVehicleRenewal(ownerFixture.vehicleId, ownerFixture.fullName,
                        ownerFixture.identificationNumber, ownerFixture.program, "Sedan", plate);
            });
            java.util.concurrent.Future<String> secondResult = executor.submit(() -> {
                start.await();
                return second.submitVehicleRenewal(ownerFixture.vehicleId, ownerFixture.fullName,
                        ownerFixture.identificationNumber, ownerFixture.program, "Sedan", plate);
            });
            start.countDown();
            String resultOne = firstResult.get();
            String resultTwo = secondResult.get();
            require(("OK".equals(resultOne) ^ "OK".equals(resultTwo)),
                    "Concurrent renewal requests did not serialize to one successful application.");
            require(countApplications(ownerFixture.vehicleId, "RENEWAL", "PENDING") == 1,
                    "Concurrent renewal requests created duplicate pending applications.");
        } finally {
            executor.shutdownNow();
        }
    }

    private static void testReminderPersistence(Fixture administrator) throws Exception {
        Fixture manualOwner = createOwner(UserType.STUDENT, LocalDate.now().plusDays(3), true);
        ParkingService admin = administratorService(administrator);
        Vehicle manualVehicle = findVehicle(admin.getVehicles(), manualOwner.vehicleId);
        require("OK".equals(admin.remindVehicleExpiry(manualVehicle.getVehicleId())),
                "Manual expiration reminder failed.");
        require(!"OK".equals(admin.remindVehicleExpiry(manualVehicle.getVehicleId())),
                "A second manual reminder was allowed on the same day.");
        ParkingService restartedOwner = ownerService(manualOwner);
        String manualMessage = restartedOwner.getVehicleReminderMessage();
        require(manualMessage != null && manualMessage.contains(manualVehicle.getPlateNumber()),
                "Manual reminder was not restored after restart.");
        require(countReminders(manualVehicle.getVehicleId(), true) == 1,
                "Manual reminder was not persisted exactly once.");
        ParkingService renewingOwner = ownerService(manualOwner);
        require("OK".equals(renewingOwner.submitVehicleRenewal(manualOwner.vehicleId,
                        manualOwner.fullName, manualOwner.identificationNumber, manualOwner.program,
                        "Sedan", manualVehicle.getPlateNumber())),
                "Free early renewal after a reminder failed.");
        VehicleApplication renewal = renewingOwner.getLatestVehicleApplication(manualOwner.vehicleId);
        ParkingService renewalAdministrator = administratorService(administrator);
        renewalAdministrator.getVehicles();
        require("OK".equals(renewalAdministrator.approveVehicleApplication(renewal.getApplicationId())),
                "Approval after a persisted reminder failed.");
        require(countReminders(manualVehicle.getVehicleId(), true) == 1,
                "Approval deleted reminder history.");
        require(ownerService(manualOwner).getVehicleReminderMessage() == null,
                "A reminder dismissed by a later approval was shown again after restart.");

        Fixture automaticOwner = createOwner(UserType.STUDENT, LocalDate.now().plusDays(2), true);
        ParkingService automaticService = ownerService(automaticOwner);
        String automaticMessage = automaticService.getVehicleReminderMessage();
        require(automaticMessage != null && automaticMessage.contains("expires in"),
                "Automatic expiration reminder was not created.");
        ParkingService restartedAutomaticOwner = ownerService(automaticOwner);
        require(automaticMessage.equals(restartedAutomaticOwner.getVehicleReminderMessage()),
                "Automatic reminder was not restored consistently.");
        require(countReminders(automaticOwner.vehicleId, false) == 1,
                "Automatic reminder was duplicated or not persisted.");
    }

    private static Fixture createAdministrator() throws Exception {
        return createAccount(UserType.PARKING_ADMINISTRATOR, null, false);
    }

    private static Fixture createOwner(UserType role, LocalDate expirationDate,
                                       boolean withVehicle) throws Exception {
        return createAccount(role, expirationDate, withVehicle);
    }

    private static Fixture createAccount(UserType role, LocalDate expirationDate,
                                         boolean withVehicle) throws Exception {
        String userId = AccountRepository.newId("IT-");
        String username = unique("user");
        String fullName = "Persistence Test " + role.getLabel();
        String identity = unique(role == UserType.STUDENT ? "SN" : "PN");
        String program = "Integration Test";
        String vehicleId = withVehicle ? AccountRepository.newId("VEH-") : null;
        String plate = withVehicle ? uniquePlate() : null;
        try (Connection connection = DatabaseConnection.getConnection()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement account = connection.prepareStatement(
                        "INSERT INTO user_accounts (user_id, username, password_hash, user_role, full_name, "
                                + "profile_info, registration_status) VALUES (?, ?, ?, ?, ?, '', 'APPROVED')")) {
                    account.setString(1, userId);
                    account.setString(2, username);
                    account.setString(3, PasswordHasher.hash(TEST_PASSWORD));
                    account.setString(4, role.name());
                    account.setString(5, fullName);
                    account.executeUpdate();
                }
                if (role == UserType.STUDENT) {
                    try (PreparedStatement profile = connection.prepareStatement(
                            "INSERT INTO student_profiles (user_id, student_number, course_year) VALUES (?, ?, ?)")) {
                        profile.setString(1, userId);
                        profile.setString(2, identity);
                        profile.setString(3, program);
                        profile.executeUpdate();
                    }
                } else if (role == UserType.SCHOOL_PERSONNEL) {
                    try (PreparedStatement profile = connection.prepareStatement(
                            "INSERT INTO personnel_profiles (user_id, personnel_number, department) VALUES (?, ?, ?)")) {
                        profile.setString(1, userId);
                        profile.setString(2, identity);
                        profile.setString(3, program);
                        profile.executeUpdate();
                    }
                }
                if (withVehicle) {
                    try (PreparedStatement vehicle = connection.prepareStatement(
                            "INSERT INTO vehicles (vehicle_id, owner_id, plate_number, vehicle_type, sticker_category, "
                                    + "registration_status, approval_date, expiration_date, payment_status) "
                                    + "VALUES (?, ?, ?, 'Sedan', ?, 'APPROVED', ?, ?, 'NOT_REQUIRED')")) {
                        vehicle.setString(1, vehicleId);
                        vehicle.setString(2, userId);
                        vehicle.setString(3, plate);
                        vehicle.setString(4, role.getLabel());
                        vehicle.setDate(5, Date.valueOf(LocalDate.now().minusMonths(5)));
                        vehicle.setDate(6, Date.valueOf(expirationDate));
                        vehicle.executeUpdate();
                    }
                    try (PreparedStatement application = connection.prepareStatement(
                            "INSERT INTO vehicle_applications (application_id, vehicle_id, owner_id, application_type, "
                                    + "fee_amount, applicant_name, identification_number, program_or_department, "
                                    + "vehicle_type, plate_number, application_status) "
                                    + "VALUES (?, ?, ?, ?, 0, ?, ?, ?, 'Sedan', ?, 'APPROVED')")) {
                        application.setString(1, AccountRepository.newId("APP-"));
                        application.setString(2, vehicleId);
                        application.setString(3, userId);
                        application.setString(4, role == UserType.STUDENT
                                ? "STUDENT_INITIAL_REGISTRATION" : "PERSONNEL_INITIAL_REGISTRATION");
                        application.setString(5, fullName);
                        application.setString(6, identity);
                        application.setString(7, program);
                        application.setString(8, plate);
                        application.executeUpdate();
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
        return new Fixture(userId, username, fullName, identity, program, vehicleId, role);
    }

    private static ParkingService ownerService(Fixture owner) {
        ParkingService service = new ParkingService();
        if (service.login(owner.username, TEST_PASSWORD, owner.role) == null) {
            throw new AssertionError("Test owner could not log in: " + owner.username);
        }
        return service;
    }

    private static ParkingService administratorService(Fixture administrator) {
        ParkingService service = new ParkingService();
        require(service.login(administrator.username, TEST_PASSWORD, UserType.PARKING_ADMINISTRATOR) != null,
                "Test Administrator could not log in.");
        return service;
    }

    private static Vehicle findVehicle(List<Vehicle> vehicles, String vehicleId) {
        for (Vehicle vehicle : vehicles) if (vehicleId.equals(vehicle.getVehicleId())) return vehicle;
        return null;
    }

    private static String unique(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static String uniquePlate() {
        return "IT" + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase();
    }

    private static byte[] receiptImage(int color) throws Exception {
        BufferedImage image = new BufferedImage(3, 3, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) image.setRGB(x, y, (color * 0x223344) ^ (x * 0x010101));
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        require(ImageIO.write(image, "png", output), "Could not generate test receipt image.");
        return output.toByteArray();
    }

    private static int countRows(String table, String column, String value) throws SQLException {
        if (!List.of("vehicle_application_payments").contains(table)
                || !List.of("application_id").contains(column)) {
            throw new IllegalArgumentException("Unsupported test count query.");
        }
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM " + table + " WHERE " + column + " = ?")) {
            statement.setString(1, value);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private static int countPendingPayments(String applicationId) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM vehicle_application_payments "
                             + "WHERE application_id = ? AND payment_status = 'PENDING_VERIFICATION'")) {
            statement.setString(1, applicationId);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private static void trackGeneratedUser(String username) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT user_id FROM user_accounts WHERE username = ?")) {
            statement.setString(1, username);
            try (ResultSet rows = statement.executeQuery()) {
                require(rows.next(), "Could not identify the generated Student account.");
                GENERATED_USER_IDS.add(rows.getString("user_id"));
            }
        }
    }

    private static void cleanupTestData() throws SQLException {
        if (GENERATED_USER_IDS.isEmpty() && GENERATED_USERNAMES.isEmpty()) return;
        try (Connection connection = DatabaseConnection.getConnection()) {
            connection.setAutoCommit(false);
            try {
                Set<String> userIds = new LinkedHashSet<>(GENERATED_USER_IDS);
                for (String username : GENERATED_USERNAMES) {
                    try (PreparedStatement statement = connection.prepareStatement(
                            "SELECT user_id FROM user_accounts WHERE username = ?")) {
                        statement.setString(1, username);
                        try (ResultSet rows = statement.executeQuery()) {
                            if (rows.next()) userIds.add(rows.getString("user_id"));
                        }
                    }
                }
                if (userIds.isEmpty()) {
                    connection.commit();
                    return;
                }

                deleteRowsByIds(connection, "admin_activity_log", "admin_id", userIds);
                deletePaymentsForGeneratedOwners(connection, userIds);
                deleteRowsByIds(connection, "vehicle_reminders", "owner_id", userIds);
                deleteRowsByIds(connection, "parking_records", "user_id", userIds);
                deleteRowsByIds(connection, "reservations", "requester_id", userIds);
                deleteRowsByIds(connection, "vehicle_applications", "owner_id", userIds);
                deleteRowsByIds(connection, "vehicles", "owner_id", userIds);
                deleteRowsByIds(connection, "student_profiles", "user_id", userIds);
                deleteRowsByIds(connection, "personnel_profiles", "user_id", userIds);
                deleteRowsByIds(connection, "user_accounts", "user_id", userIds);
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

private static void deletePaymentsForGeneratedOwners(Connection connection, Set<String> userIds)
            throws SQLException {
        if (userIds.isEmpty()) return;
        String placeholders = String.join(", ", java.util.Collections.nCopies(userIds.size(), "?"));
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM vehicle_application_payments WHERE application_id IN "
                        + "(SELECT application_id FROM vehicle_applications WHERE owner_id IN ("
                        + placeholders + "))")) {
            int parameter = 1;
            for (String userId : userIds) statement.setString(parameter++, userId);
            statement.executeUpdate();
        }
    }

    private static String paymentStatus(String applicationId, int ordinal) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT payment_status FROM vehicle_application_payments "
                             + "WHERE application_id = ? ORDER BY payment_id LIMIT 1 OFFSET ?")) {
            statement.setString(1, applicationId);
            statement.setInt(2, ordinal - 1);
            try (ResultSet rows = statement.executeQuery()) {
                require(rows.next(), "Expected payment-history row was missing.");
                return rows.getString(1);
            }
        }
    }

    private static byte[] paymentProof(String applicationId, int ordinal) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT receipt_image FROM vehicle_application_payments "
                             + "WHERE application_id = ? ORDER BY payment_id LIMIT 1 OFFSET ?")) {
            statement.setString(1, applicationId);
            statement.setInt(2, ordinal - 1);
            try (ResultSet rows = statement.executeQuery()) {
                require(rows.next(), "Expected payment proof was missing.");
                return rows.getBytes(1);
            }
        }
    }

    private static String paymentRejectionReason(String applicationId, int ordinal) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT payment_rejection_reason FROM vehicle_application_payments "
                             + "WHERE application_id = ? ORDER BY payment_id LIMIT 1 OFFSET ?")) {
            statement.setString(1, applicationId);
            statement.setInt(2, ordinal - 1);
            try (ResultSet rows = statement.executeQuery()) {
                require(rows.next(), "Expected payment review record was missing.");
                return rows.getString(1);
            }
        }
    }

    private static int countApplications(String vehicleId, String applicationType, String status)
            throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM vehicle_applications WHERE vehicle_id = ? "
                             + "AND application_type = ? AND application_status = ?")) {
            statement.setString(1, vehicleId);
            statement.setString(2, applicationType);
            statement.setString(3, status);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private static int countVehicles(String ownerId) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM vehicles WHERE owner_id = ?")) {
            statement.setString(1, ownerId);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private static int countReminders(String vehicleId, boolean manual) throws SQLException {
        try (Connection connection = DatabaseConnection.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM vehicle_reminders WHERE vehicle_id = ? AND is_manual = ?")) {
            statement.setString(1, vehicleId);
            statement.setBoolean(2, manual);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class Fixture {
        private final String userId;
        private final String username;
        private final String fullName;
        private final String identificationNumber;
        private final String program;
        private final String vehicleId;
        private final UserType role;

        private Fixture(String userId, String username, String fullName, String identificationNumber,
                        String program, String vehicleId, UserType role) {
            this.userId = userId;
            this.username = username;
            this.fullName = fullName;
            this.identificationNumber = identificationNumber;
            this.program = program;
            this.vehicleId = vehicleId;
            this.role = role;
        }
    }
}
