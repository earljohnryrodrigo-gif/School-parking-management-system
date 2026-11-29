package database;

import model.Vehicle;
import model.VehicleApplication;
import model.UserType;
import security.PasswordHasher;
import service.ParkingService;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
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
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Opt-in MySQL vehicle persistence tests; every database operation is restricted to parking_kaboss_test. */
public final class VehiclePersistenceIntegrationTest {
    private static final String TEST_DATABASE = "parking_kaboss_test";
    private static final String TEST_PASSWORD = "ParkingTest!Pass1";
    private static final AccountRepository REPOSITORY = new AccountRepository();

    private VehiclePersistenceIntegrationTest() { }

    public static void main(String[] args) throws Exception {
        if (args.length == 5 && "--restart-check".equals(args[0])) {
            runRestartCheck(args);
            return;
        }
        requireTestDatabaseUrl();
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

    private static void testStudentInitialAndPaidRegistration(Fixture administrator) throws Exception {
        String username = unique("student");
        String studentNumber = unique("SN");
        ParkingService signup = new ParkingService();
        require("OK".equals(signup.submitStudentRegistration("Integration Student", studentNumber,
                        "Test Program", username, TEST_PASSWORD, "Car", uniquePlate())),
                "The existing Student initial-registration flow changed.");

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
        int pendingPaymentsBefore = adminBeforePayment.getPendingPaymentVerificationCount();

        byte[] firstProof = receiptImage(1);
        require("OK".equals(restartedOwner.submitVehiclePayment(application.getApplicationId(),
                        "GCash", "FIRST-" + unique("REF"), firstProof)),
                "Initial payment proof submission failed.");
        ParkingService adminForRejection = administratorService(administrator);
        adminForRejection.getVehicles();
        require(adminForRejection.getPendingPaymentVerificationCount() == pendingPaymentsBefore + 1,
                "Pending payment-verification count did not include the new payment.");
        require("OK".equals(adminForRejection.rejectVehiclePayment(application.getApplicationId(),
                        "Receipt reference is unreadable.")),
                "Payment rejection failed.");
        require(adminForRejection.getPendingPaymentVerificationCount() == pendingPaymentsBefore,
                "Rejected payment remained in the pending-verification count.");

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
        require(adminForApproval.getPendingPaymentVerificationCount() == pendingPaymentsBefore + 1,
                "Resubmitted payment was not included in the pending-verification count.");
        require("OK".equals(adminForApproval.verifyVehiclePayment(application.getApplicationId())),
                "Payment verification failed.");
        require(adminForApproval.getPendingPaymentVerificationCount() == pendingPaymentsBefore,
                "Verified payment remained in the pending-verification count.");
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
        }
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
