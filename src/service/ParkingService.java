package service;

import model.AdminActivityLog;
import model.ParkingRecord;
import model.ParkingSlot;
import model.Reservation;
import model.CampusMapLayout;
import model.SchoolPersonnel;
import model.Student;
import model.UserType;
import model.Vehicle;
import model.VehicleApplication;
import model.VehicleReminder;
import model.Visitor;
import database.AccountRepository;
import database.DatabaseException;
import security.PasswordHasher;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class ParkingService {

    private static final DateTimeFormatter RESERVATION_FORMAT =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(ResolverStyle.STRICT);

    public static class UserAccount {
        private final String userId;
        private final String name;
        private final String passwordHash;
        private final UserType userType;
        private final String profileInfo;
        private final String fullName;
        private final String studentId;
        private final String courseYear;
        private final String personnelId;
        private final String department;
        private final LocalDateTime registeredAt;
        private String registrationStatus = "APPROVED";
        private String registrationRejectionReason = "";

        public UserAccount(String userId, String name, String password, UserType userType) {
            this(userId, name, password, userType, "");
        }

        public UserAccount(String userId, String name, String password, UserType userType, String profileInfo) {
            this(userId, name, password, userType, profileInfo, name, "", "", "", "");
        }

        public UserAccount(String userId, String name, String password, UserType userType, String profileInfo,
                           String fullName, String studentId, String courseYear) {
            this(userId, name, password, userType, profileInfo, fullName, studentId, courseYear, "", "");
        }

        public UserAccount(String userId, String name, String password, UserType userType, String profileInfo,
                           String fullName, String studentId, String courseYear, String personnelId, String department) {
            this.userId = userId;
            this.name = name;
            this.passwordHash = PasswordHasher.hash(password);
            this.userType = userType;
            this.profileInfo = profileInfo == null ? "" : profileInfo;
            this.fullName = fullName == null ? name : fullName;
            this.studentId = studentId == null ? "" : studentId;
            this.courseYear = courseYear == null ? "" : courseYear;
            this.personnelId = personnelId == null ? "" : personnelId;
            this.department = department == null ? "" : department;
            this.registeredAt = LocalDateTime.now();
        }

        private UserAccount(String userId, String name, String passwordHash, UserType userType,
                            String profileInfo, String fullName, String studentId, String courseYear,
                            String personnelId, String department, LocalDateTime registeredAt,
                            String registrationStatus, String registrationRejectionReason) {
            this.userId = userId;
            this.name = name;
            this.passwordHash = passwordHash;
            this.userType = userType;
            this.profileInfo = profileInfo == null ? "" : profileInfo;
            this.fullName = fullName == null ? name : fullName;
            this.studentId = studentId == null ? "" : studentId;
            this.courseYear = courseYear == null ? "" : courseYear;
            this.personnelId = personnelId == null ? "" : personnelId;
            this.department = department == null ? "" : department;
            this.registeredAt = registeredAt;
            this.registrationStatus = registrationStatus == null ? "APPROVED" : registrationStatus;
            this.registrationRejectionReason = registrationRejectionReason == null ? "" : registrationRejectionReason;
        }

        public static UserAccount fromDatabase(database.AccountRepository.AccountRecord record) {
            return new UserAccount(record.getUserId(), record.getUsername(), record.getPasswordHash(),
                    record.getUserType(), record.getProfileInfo(), record.getFullName(),
                    record.getStudentNumber(), record.getCourseYear(), record.getPersonnelNumber(),
                    record.getDepartment(), record.getRegisteredAt(), record.getRegistrationStatus(),
                    record.getRegistrationRejectionReason());
        }

        public String getUserId() {
            return userId;
        }

        public String getName() {
            return name;
        }

        public String getPassword() {
            return passwordHash;
        }

        public boolean verifyPassword(String candidate) { return PasswordHasher.matches(candidate, passwordHash); }

        public UserType getUserType() {
            return userType;
        }

        public String getProfileInfo() { return profileInfo; }

        public String getFullName() { return fullName; }

        public String getStudentId() { return studentId; }

        public String getCourseYear() { return courseYear; }
        public String getPersonnelId() { return personnelId; }
        public String getDepartment() { return department; }
        public LocalDateTime getRegisteredAt() { return registeredAt; }

        public String getRegistrationStatus() { return registrationStatus; }

        public void setRegistrationStatus(String status) {
            registrationStatus = status == null ? "APPROVED" : status;
        }

        public String getRegistrationRejectionReason() { return registrationRejectionReason; }

        public void setRegistrationRejectionReason(String reason) {
            registrationRejectionReason = reason == null ? "" : reason;
        }
    }

    private final Map<String, UserAccount> accounts = new HashMap<>();
    private final AccountRepository accountRepository = new AccountRepository();
    private final Map<String, Student> students = new HashMap<>();
    private final Map<String, SchoolPersonnel> personnelMap = new HashMap<>();
    private final Map<String, Visitor> visitors = new HashMap<>();
    private final Map<String, String> resolvedNameCache = new HashMap<>();

    static final class ParkingState {
        final List<ParkingSlot> slots;
        final List<Reservation> reservations;
        final List<ParkingRecord> records;

        ParkingState() {
            this(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        }

        ParkingState(List<ParkingSlot> slots, List<Reservation> reservations,
                     List<ParkingRecord> records) {
            this.slots = new ArrayList<>(slots);
            this.reservations = new ArrayList<>(reservations);
            this.records = new ArrayList<>(records);
        }
    }

    private ParkingState parkingState = new ParkingState();
    private final ParkingStateSnapshotLoader parkingStateSnapshotLoader;
    private final List<Vehicle> vehicles = new ArrayList<>();
    private final List<VehicleApplication> vehicleApplications = new ArrayList<>();
    private final List<VehicleReminder> vehicleReminders = new ArrayList<>();
    private CampusMapLayout campusMapLayout = new CampusMapLayout();

    interface ParkingStateSnapshotLoader {
        AccountRepository.ParkingStateSnapshot load() throws SQLException;
    }

    private UserAccount currentUser;
    private String lastLoginMessage = "";
    private long stateVersion = 0;

    public ParkingService() {
        this.parkingStateSnapshotLoader = accountRepository::findParkingStateSnapshot;
        seedInitialSlots();
    }

    ParkingService(ParkingStateSnapshotLoader snapshotLoader, ParkingState initialState) {
        if (snapshotLoader == null || initialState == null) {
            throw new IllegalArgumentException("A parking state loader and initial state are required.");
        }
        this.parkingStateSnapshotLoader = snapshotLoader;
        this.parkingState = initialState;
    }

    private void seedInitialSlots() {
        List<ParkingSlot> defaults = List.of(
                new ParkingSlot("S-01", "Standard", "Student", true),
                new ParkingSlot("S-02", "Standard", "Student", true),
                new ParkingSlot("S-03", "Standard", "Student", true),
                new ParkingSlot("S-04", "Motorcycle", "Student", true),
                new ParkingSlot("P-01", "Standard", "School Personnel", true),
                new ParkingSlot("P-02", "Standard", "School Personnel", true),
                new ParkingSlot("P-03", "Standard", "School Personnel", true),
                new ParkingSlot("P-04", "Standard", "School Personnel", true),
                new ParkingSlot("P-05", "Standard", "School Personnel", true),
                new ParkingSlot("V-01", "Standard", "Visitor", true),
                new ParkingSlot("V-02", "Standard", "Visitor", true));
        try {
            accountRepository.ensureParkingSlots(defaults);
            campusMapLayout = loadCampusMapLayout();
            parkingState = buildParkingState(accountRepository.findParkingStateSnapshot());
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to load persisted parking state.", ex);
        }
    }

    private CampusMapLayout loadCampusMapLayout() throws SQLException {
        CampusMapLayout restored = new CampusMapLayout();
        for (Map.Entry<String, CampusMapLayout.Point> entry
                : accountRepository.findCampusMapLandmarks().entrySet()) {
            CampusMapLayout.Point point = entry.getValue();
            restored.setLocation(entry.getKey(), point.getX(), point.getY());
        }
        return restored;
    }

    private static void restorePersistedSlotState(List<ParkingSlot> targetSlots,
                                                  List<Reservation> targetReservations,
                                                  List<ParkingRecord> targetRecords) {
        for (ParkingSlot slot : targetSlots) {
            slot.clearAssignments();
            slot.updateAvailability(slot.isActive());
        }
        LocalDateTime now = LocalDateTime.now();
        for (Reservation reservation : targetReservations) {
            if ((reservation.getRequesterRole() != UserType.VISITOR
                    && reservation.getRequesterRole() != UserType.SCHOOL_PERSONNEL)
                    || !"Approved".equalsIgnoreCase(reservation.getStatus())
                    || !isActiveReservation(reservation, now)) continue;
            ParkingSlot slot = findStoredSlot(targetSlots, reservation.getSlotNumber());
            if (slot == null) continue;
            if (reservation.getRequesterRole() == UserType.VISITOR) {
                slot.setAssignedVisitorId(reservation.getRequesterId());
            } else {
                slot.setAssignedPersonnelId(reservation.getRequesterId());
            }
            slot.setAssignedReservationId(reservation.getReservationId());
            slot.updateAvailability(false);
        }
        for (ParkingRecord record : targetRecords) {
            if (record.getExitTime() != null) continue;
            ParkingSlot slot = findStoredSlot(targetSlots, record.getSlotNumber());
            if (slot == null) continue;
            if (record.getUserType() == UserType.STUDENT) {
                slot.setAssignedStudentId(record.getHolderId());
            } else if (record.getUserType() == UserType.SCHOOL_PERSONNEL) {
                slot.setAssignedPersonnelId(record.getHolderId());
            } else if (record.getUserType() == UserType.VISITOR) {
                slot.setAssignedVisitorId(record.getVisitorId());
                slot.setAssignedReservationId(record.getReservationId());
            }
            slot.updateAvailability(false);
        }
    }

    private void restoreCurrentUserParkingState(AccountRepository.AccountRecord account) {
        for (ParkingRecord record : parkingState.records) {
            if (record.getExitTime() != null || !account.getUserId().equals(record.getVisitorId())) continue;
            if (account.getUserType() == UserType.STUDENT) {
                Student student = students.get(account.getUsername().toLowerCase(Locale.ROOT));
                if (student != null) student.setAssignedSlotNumber(record.getSlotNumber());
            } else if (account.getUserType() == UserType.SCHOOL_PERSONNEL) {
                SchoolPersonnel personnel = personnelMap.get(account.getUsername().toLowerCase(Locale.ROOT));
                if (personnel != null) personnel.setAssignedSlotNumber(record.getSlotNumber());
            }
        }
    }

    public synchronized UserAccount login(String name, String password, UserType expectedType) {
        return authenticate(name, password, expectedType);
    }

    /**
     * Logs in a user and automatically identifies their role from the registered account.
     * No user-type selection is required -- the account already carries the UserType.
     */
    public synchronized UserAccount login(String name, String password) {
        return authenticate(name, password, null);
    }

    private UserAccount authenticate(String name, String password, UserType expectedType) {
        lastLoginMessage = "";
        currentUser = null;
        if (isBlank(name) || isBlank(password)) return null;
        UserAccount account;
        try {
            AccountRepository.AccountRecord record = accountRepository.findAccountByUsername(name.trim());
            if (record == null || !PasswordHasher.matches(password, record.getPasswordHash())
                    || (expectedType != null && record.getUserType() != expectedType)) return null;
            account = UserAccount.fromDatabase(record);
            accounts.put(record.getUsername().trim().toLowerCase(Locale.ROOT), account);
            cacheAuthenticatedAccountData(record, password);
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to authenticate against the Parking-ka-BOSS database.", ex);
        }
        if (account.getUserType() == UserType.STUDENT || account.getUserType() == UserType.SCHOOL_PERSONNEL) {
            if ("PENDING".equalsIgnoreCase(account.getRegistrationStatus())) {
                lastLoginMessage = "Your " + account.getUserType().getLabel()
                        + " account is pending Parking Administrator approval. You cannot log in until it is approved.";
                return null;
            }
            if ("REJECTED".equalsIgnoreCase(account.getRegistrationStatus())) {
                lastLoginMessage = "Your " + account.getUserType().getLabel()
                        + " account was rejected. Administrator reason: "
                        + account.getRegistrationRejectionReason();
                return null;
            }
        }
        currentUser = account;
        return account;
    }

    private void cacheAuthenticatedAccountData(AccountRepository.AccountRecord record, String password) throws SQLException {
        String key = record.getUsername().trim().toLowerCase(Locale.ROOT);
        if (record.getUserType() == UserType.STUDENT) {
            students.put(key, new Student(record.getStudentNumber(), record.getFullName(), password));
        } else if (record.getUserType() == UserType.SCHOOL_PERSONNEL) {
            personnelMap.put(key, new SchoolPersonnel(record.getPersonnelNumber(), record.getFullName(), password));
        } else if (record.getUserType() == UserType.VISITOR) {
            visitors.put(key, new Visitor(record.getUserId(), record.getFullName(), password));
        }

        if (record.getUserType() == UserType.STUDENT || record.getUserType() == UserType.SCHOOL_PERSONNEL) {
            replaceVehiclesForOwner(record.getUserId(), accountRepository.findVehiclesForOwner(record.getUserId()));
            replaceApplicationsForOwner(record.getUserId(),
                    accountRepository.findApplicationsForOwner(record.getUserId()));
            replaceRemindersForOwner(record.getUserId(),
                    accountRepository.findRemindersForOwner(record.getUserId()));
            replaceReservationsForRequester(record.getUserId(),
                    accountRepository.findReservationsForRequester(record.getUserId()));
        } else if (record.getUserType() == UserType.PARKING_ADMINISTRATOR) {
            vehicles.clear();
            vehicles.addAll(accountRepository.findAllVehicles());
            vehicleApplications.clear();
            vehicleApplications.addAll(accountRepository.findAllApplications());
            vehicleReminders.clear();
            vehicleReminders.addAll(accountRepository.findAllVehicleReminders());
        } else if (record.getUserType() == UserType.VISITOR) {
            parkingState.reservations.removeIf(
                    reservation -> record.getUserId().equals(reservation.getRequesterId()));
            parkingState.reservations.addAll(
                    accountRepository.findReservationsForRequester(record.getUserId()));
        }
        restoreCurrentUserParkingState(record);
        restoreCurrentUserReservationState(record);
    }

    private void replaceReservationsForRequester(String requesterId, List<Reservation> persistedReservations) {
        parkingState.reservations.removeIf(reservation -> requesterId.equals(reservation.getRequesterId()));
        parkingState.reservations.addAll(persistedReservations);
    }

    private void restoreCurrentUserReservationState(AccountRepository.AccountRecord account) {
        if (account.getUserType() != UserType.SCHOOL_PERSONNEL) return;
        SchoolPersonnel personnel = personnelMap.get(account.getUsername().toLowerCase(Locale.ROOT));
        if (personnel == null) return;
        personnel.clearReservedSlot();
        LocalDateTime now = LocalDateTime.now();
        for (Reservation reservation : parkingState.reservations) {
            if (account.getUserId().equals(reservation.getRequesterId())
                    && reservation.getRequesterRole() == UserType.SCHOOL_PERSONNEL
                    && "Approved".equalsIgnoreCase(reservation.getStatus())
                    && isActiveReservation(reservation, now)) {
                personnel.reservedSlot(reservation.getSlotNumber());
                return;
            }
        }
    }

    private void replaceVehiclesForOwner(String ownerId, List<Vehicle> persistedVehicles) {
        vehicles.removeIf(vehicle -> ownerId.equals(vehicle.getOwnerId()));
        vehicles.addAll(persistedVehicles);
    }

    private void replaceApplicationsForOwner(String ownerId, List<VehicleApplication> persistedApplications) {
        vehicleApplications.removeIf(application -> ownerId.equals(application.getOwnerId()));
        vehicleApplications.addAll(persistedApplications);
    }

    private void replaceRemindersForOwner(String ownerId, List<VehicleReminder> persistedReminders) {
        vehicleReminders.removeIf(reminder -> ownerId.equals(reminder.getOwnerId()));
        vehicleReminders.addAll(persistedReminders);
    }

    public String getLastLoginMessage() {
        return lastLoginMessage;
    }

    /** Public combined signup: the Student account and its initial vehicle both wait for review. */
    public String submitStudentRegistration(String fullName, String studentId, String courseYear,
                                            String username, String password, String vehicleType,
                                            String plateNumber) {
        if (currentUser != null) return "Log out before submitting a public Student registration.";
        if (isBlank(fullName) || isBlank(studentId) || isBlank(courseYear) || isBlank(username)
                || isBlank(password) || isBlank(vehicleType) || isBlank(plateNumber)) {
            return "Complete all Student, account, and vehicle fields.";
        }
        String normalizedUsername = username.trim().toLowerCase(Locale.ROOT);
        String normalizedStudentId = studentId.trim();
        String normalizedPlate = plateNumber.trim().toUpperCase(Locale.ROOT);
        String normalizedVehicleType = vehicleType.trim();
        if (!normalizedVehicleType.equalsIgnoreCase("Motorcycle")
                && !normalizedVehicleType.equalsIgnoreCase("Car")) {
            return "Choose Motorcycle or Car as the vehicle type.";
        }

        String cleanFullName = fullName.trim();
        String cleanCourseYear = courseYear.trim();
        String cleanUsername = username.trim();
        String accountId = AccountRepository.newId("ST-");
        String vehicleId = AccountRepository.newId("VEH-");
        String applicationId = AccountRepository.newId("APP-");
        try {
            if (accountRepository.usernameExists(cleanUsername)) return "That username already exists.";
            if (accountRepository.studentNumberExists(normalizedStudentId)) return "That Student ID is already registered.";
            if (accountRepository.plateNumberExists(normalizedPlate)) return "That plate number is already registered.";
            accountRepository.createStudentRegistration(accountId, cleanUsername, PasswordHasher.hash(password),
                    cleanFullName, normalizedStudentId, cleanCourseYear, vehicleId,
                    normalizedVehicleType.equalsIgnoreCase("Motorcycle") ? "Motorcycle" : "Car",
                    normalizedPlate, applicationId);
        } catch (SQLException ex) {
            DatabaseException databaseError = new DatabaseException("Unable to save the Student registration.", ex);
            if (databaseError.isDuplicateKey()) {
                return "The username, Student ID, or plate number is already registered.";
            }
            throw databaseError;
        }
        UserAccount account = new UserAccount(accountId, cleanUsername, password, UserType.STUDENT,
                "Student ID: " + normalizedStudentId + " | Course & Year: " + cleanCourseYear,
                cleanFullName, normalizedStudentId, cleanCourseYear);
        account.setRegistrationStatus("PENDING");
        accounts.put(normalizedUsername, account);
        students.put(normalizedUsername, new Student(normalizedStudentId, cleanFullName, password));

        String normalizedType = normalizedVehicleType.equalsIgnoreCase("Motorcycle") ? "Motorcycle" : "Car";
        Vehicle vehicle = new Vehicle(vehicleId, normalizedPlate, normalizedType, "Student", accountId,
                null, "PENDING", null, "", "NOT_REQUIRED");
        vehicles.add(vehicle);
        vehicleApplications.add(new VehicleApplication(applicationId, vehicleId, accountId,
                "STUDENT_INITIAL_REGISTRATION", cleanFullName, normalizedStudentId, cleanCourseYear,
                normalizedType, normalizedPlate, 0));
        return "OK";
    }

    /** Public Personnel signup is disabled; only an Administrator can create these accounts. */
    public String submitPersonnelRegistration(String fullName, String personnelId, String department,
                                              String username, String password, String vehicleType, String plateNumber) {
        return "Only an authenticated Parking Administrator can create School Personnel accounts.";
    }

    public String createPersonnelAccount(String fullName, String personnelId, String department,
                                         String username, String password) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR))
            return "Only Parking Administrators can create School Personnel accounts.";
        if (isBlank(fullName) || isBlank(personnelId) || isBlank(department)
                || isBlank(username) || isBlank(password)) return "Complete all required fields.";
        String cleanName = fullName.trim();
        String cleanId = personnelId.trim();
        String cleanDepartment = department.trim();
        String cleanUsername = username.trim();
        String key = cleanUsername.toLowerCase(Locale.ROOT);
        String accountId = AccountRepository.newId("SP-");
        try {
            if (accountRepository.usernameExists(cleanUsername)) return "That username already exists.";
            if (accountRepository.personnelNumberExists(cleanId)) return "That Personnel ID is already registered.";
            accountRepository.createPersonnelAccount(accountId, cleanUsername, PasswordHasher.hash(password),
                    cleanName, cleanId, cleanDepartment);
        } catch (SQLException ex) {
            DatabaseException databaseError = new DatabaseException("Unable to create the School Personnel account.", ex);
            if (databaseError.isDuplicateKey()) return "That username or Personnel ID is already registered.";
            throw databaseError;
        }
        UserAccount account = new UserAccount(accountId, cleanUsername, password, UserType.SCHOOL_PERSONNEL,
                "Personnel ID: " + cleanId + " | Department: " + cleanDepartment,
                cleanName, "", "", cleanId, cleanDepartment);
        accounts.put(key, account);
        personnelMap.put(key, new SchoolPersonnel(cleanId, cleanName, password));
        return "OK";
    }

    /** Public Visitor signup creates an account; reservation requests remain a separate workflow. */
    public String submitVisitorRegistration(String fullName, String contactInformation,
                                            String username, String password) {
        if (currentUser != null) return "Log out before creating a public Visitor account.";
        if (isBlank(fullName) || isBlank(contactInformation) || isBlank(username) || isBlank(password)) {
            return "Complete all required Visitor account fields.";
        }
        String name = fullName.trim();
        String cleanContactInformation = contactInformation.trim();
        if (cleanContactInformation.length() > 500) {
            return "Contact information must be 500 characters or fewer.";
        }
        String cleanUsername = username.trim();
        String accountId = AccountRepository.newId("VIS-");
        try {
            if (accountRepository.usernameExists(cleanUsername)) return "That username already exists.";
            accountRepository.createVisitorRegistration(accountId, cleanUsername, PasswordHasher.hash(password),
                    name, cleanContactInformation);
        } catch (SQLException ex) {
            DatabaseException databaseError = new DatabaseException("Unable to save the Visitor registration.", ex);
            if (databaseError.isDuplicateKey()) return "That username already exists.";
            throw databaseError;
        }
        String key = cleanUsername.toLowerCase(Locale.ROOT);
        accounts.put(key, new UserAccount(accountId, cleanUsername, password, UserType.VISITOR,
                cleanContactInformation, name, "", ""));
        visitors.put(key, new Visitor(accountId, name, password));
        return "OK";
    }

    /** Admin-only pending initial Student applications for the Registered Users review view. */
    public List<VehicleApplication> getPendingStudentRegistrations() {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return Collections.emptyList();
        try {
            return Collections.unmodifiableList(accountRepository.findPendingInitialRegistrations());
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to load pending account registrations.", ex);
        }
    }

    public VehicleApplication getInitialRegistrationApplication(String username) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return null;
        try {
            VehicleApplication application = accountRepository.findInitialRegistrationApplication(username);
            return application == null ? null : application.copy();
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to load the initial registration application.", ex);
        }
    }

    public String approveStudentRegistration(String username) { return approveInitialAccountRegistration(username); }

    public String approveInitialAccountRegistration(String username) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return "Only Parking Administrators can approve registrations.";
        try {
            String result = translateInitialRegistrationReview(
                    accountRepository.approveInitialRegistration(username, currentUser.getUserId(), LocalDate.now()));
            if ("OK".equals(result)) {
                logAdminActivity("APPROVE_VEHICLE", "Account " + username,
                        "Approved initial account and vehicle registration for " + username, "SUCCESS");
            }
            return result;
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to approve the initial account registration.", ex);
        }
    }

    public String rejectStudentRegistration(String username, String reason) { return rejectInitialAccountRegistration(username, reason); }

    public String rejectInitialAccountRegistration(String username, String reason) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return "Only Administrators can reject registrations.";
        if (isBlank(reason)) return "A rejection reason is required.";
        try {
            String cleanReason = reason.trim();
            String result = translateInitialRegistrationReview(
                    accountRepository.rejectInitialRegistration(username, currentUser.getUserId(), cleanReason));
            if ("OK".equals(result)) {
                logAdminActivity("REJECT_VEHICLE", "Account " + username,
                        "Rejected initial account and vehicle registration for " + username + ": " + cleanReason, "SUCCESS");
            }
            return result;
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to reject the initial account registration.", ex);
        }
    }

    private String translateInitialRegistrationReview(String result) {
        return switch (result) {
            case "OK" -> "OK";
            case "NOT_FOUND" -> "Registration account not found.";
            case "NOT_PENDING" -> "Registration is no longer pending.";
            case "MISSING_APPLICATION" -> "Pending initial vehicle application not found.";
            case "MISSING_VEHICLE" -> "Pending initial vehicle record not found.";
            default -> "Unable to update the initial registration.";
        };
    }

    private UserAccount findAccount(String username) {
        return isBlank(username) ? null : accounts.get(username.trim().toLowerCase(Locale.ROOT));
    }

    private boolean isInitialRegistration(VehicleApplication application) {
        return "STUDENT_INITIAL_REGISTRATION".equals(application.getApplicationType())
                || "PERSONNEL_INITIAL_REGISTRATION".equals(application.getApplicationType());
    }

    public int getPendingAccountRegistrationCount() {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return 0;
        try {
            return accountRepository.countPendingAccountRegistrations();
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to count pending account registrations.", ex);
        }
    }

    public int getNewVisitorRegistrationCount() {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return 0;
        try {
            return accountRepository.countNewVisitorRegistrations();
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to count new visitor registrations.", ex);
        }
    }

    public int getPendingPaymentVerificationCount() {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return 0;
        try {
            return accountRepository.countPendingVehiclePayments();
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to count pending vehicle payments.", ex);
        }
    }

    public int getPendingVehicleApplicationCount() {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return 0;
        try {
            return accountRepository.countPendingVehicleApplications();
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to count pending vehicle applications.", ex);
        }
    }

    public synchronized void logout() {
        this.currentUser = null;
        this.stateVersion++;
    }

    public synchronized UserAccount getCurrentUser() {
        return currentUser;
    }

    /** Campus map is a location guide only and contains no parking availability data. */
    public synchronized CampusMapLayout getCampusMapLayout() {
        if (currentUser == null) return null;
        return campusMapLayout.copy();
    }

    /** Only an Administrator can persist and adjust the campus guide layout. */
    public synchronized boolean moveCampusMapLandmark(String landmarkId, double x, double y) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return false;
        String administratorId = currentUser.getUserId();
        if (!Double.isFinite(x) || !Double.isFinite(y)) return false;
        CampusMapLayout updatedLayout = campusMapLayout.copy();
        if (!updatedLayout.setLocation(landmarkId, x, y)) return false;
        CampusMapLayout.Point requested = updatedLayout.getLocation(landmarkId);
        try {
            CampusMapLayout.Point persisted = accountRepository.saveCampusMapLandmark(
                    landmarkId, requested.getX(), requested.getY(), administratorId);
            campusMapLayout.setLocation(landmarkId, persisted.getX(), persisted.getY());
            return true;
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to save the campus map landmark position.", ex);
        }
    }

    public synchronized boolean resetCampusMapLayout() {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return false;
        String administratorId = currentUser.getUserId();
        CampusMapLayout defaults = new CampusMapLayout();
        try {
            accountRepository.resetCampusMapLandmarks(defaults, administratorId);
            campusMapLayout = defaults;
            return true;
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to reset the campus map landmark positions.", ex);
        }
    }

    public List<UserAccount> getAccounts() {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return Collections.emptyList();
        try {
            Map<String, UserAccount> visible = new HashMap<>();
            for (AccountRepository.AccountRecord record : accountRepository.findAccounts()) {
                UserAccount account = UserAccount.fromDatabase(record);
                visible.put(account.getUserId(), account);
            }
            for (UserAccount account : accounts.values()) visible.putIfAbsent(account.getUserId(), account);
            return Collections.unmodifiableList(new ArrayList<>(visible.values()));
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to load registered accounts.", ex);
        }
    }

    public synchronized List<ParkingSlot> getAllSlots() {
        if (currentUser == null) return Collections.emptyList();
        return getSlotsForUser(currentUser.getUserType());
    }

    /**
     * Returns parking slots filtered by the user's role.
     * - Students: only Student zone slots (S-01 to S-04)
     * - School Personnel: only School Personnel zone slots (P-01 to P-05)
     * - Visitors: only Visitor zone slots (V-01)
     * - Parking Administrators: all parking slots
     */
    public synchronized List<ParkingSlot> getSlotsForUser(UserType role) {
        processVisitorNoShows();
        if (role == null || currentUser == null) {
            return Collections.emptyList();
        }
        if (currentUser.getUserType() == UserType.PARKING_ADMINISTRATOR) {
            if (role == UserType.PARKING_ADMINISTRATOR) return copySlots(parkingState.slots);
        } else if (role != currentUser.getUserType()) {
            return Collections.emptyList();
        }
        if (currentUser.getUserType() == role
                && (role == UserType.STUDENT || role == UserType.SCHOOL_PERSONNEL)
                && !canAccessParkingSlotsForCurrentUser()) return Collections.emptyList();

        String zone;
        switch (role) {
            case STUDENT -> zone = "Student";
            case SCHOOL_PERSONNEL -> zone = "School Personnel";
            case VISITOR -> zone = "Visitor";
            default -> zone = null;
        }

        List<ParkingSlot> filtered = new ArrayList<>();
        for (ParkingSlot s : parkingState.slots) {
            if (zone != null && zone.equalsIgnoreCase(s.getZoneType())) {
                filtered.add(s);
            }
        }
        return copySlots(filtered);
    }

    /** Administrator-only view of a single parking zone. */
    public synchronized List<ParkingSlot> getSlotsForAdministratorZone(String zoneType) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return Collections.emptyList();
        String normalizedZone = normalizeZoneType(zoneType);
        if (normalizedZone == null) return Collections.emptyList();
        List<ParkingSlot> filtered = new ArrayList<>();
        for (ParkingSlot slot : parkingState.slots) {
            if (normalizedZone.equalsIgnoreCase(slot.getZoneType())) filtered.add(slot);
        }
        return copySlots(filtered);
    }

    /**
     * Classifies a parking slot's status:
     * - AVAILABLE if the slot is available
     * - RESERVED if the slot is unavailable but has an active reservation
     * - OCCUPIED if the slot is unavailable with no active reservation
     */
    public enum SlotStatus {
        AVAILABLE, OCCUPIED, RESERVED
    }

    public static final class SlotSummary {
        private final int total, available, occupied, reserved;
        private SlotSummary(int total, int available, int occupied, int reserved) {
            this.total = total; this.available = available; this.occupied = occupied; this.reserved = reserved;
        }
        public int getTotal() { return total; }
        public int getAvailable() { return available; }
        public int getOccupied() { return occupied; }
        public int getReserved() { return reserved; }
    }

    /** Aggregate-only capacity data for dashboard cards. */
    public synchronized SlotSummary getSlotSummary(UserType role) {
        processVisitorNoShows();
        if (role == null || currentUser == null
                || (currentUser.getUserType() != UserType.PARKING_ADMINISTRATOR && role != currentUser.getUserType())) {
            return new SlotSummary(0, 0, 0, 0);
        }
        int total = 0, available = 0, occupied = 0, reserved = 0;
        for (ParkingSlot slot : parkingState.slots) {
            String zone = zoneForRole(role);
            if (zone != null && !zone.equalsIgnoreCase(slot.getZoneType())) continue;
            total++;
            SlotStatus status = classifyStoredSlot(slot);
            if (status == SlotStatus.AVAILABLE) available++;
            else if (status == SlotStatus.RESERVED) reserved++;
            else occupied++;
        }
        return new SlotSummary(total, available, occupied, reserved);
    }

    private SlotStatus classifyStoredSlot(ParkingSlot slot) {
        if (!slot.isActive()) return SlotStatus.OCCUPIED;
        LocalDateTime now = LocalDateTime.now();
        if (hasActiveParkingRecordForSlot(slot.getSlotNumber())) return SlotStatus.OCCUPIED;
        for (Reservation reservation : parkingState.reservations) {
            if (reservation.getSlotNumber() != null
                    && reservation.getSlotNumber().equalsIgnoreCase(slot.getSlotNumber())
                    && isActiveReservation(reservation, now)) {
                if ("Arrived".equalsIgnoreCase(reservation.getStatus())) return SlotStatus.OCCUPIED;
                if ("Approved".equalsIgnoreCase(reservation.getStatus())) return SlotStatus.RESERVED;
            }
        }
        if (slot.getAssignedStudentId() != null || slot.getAssignedPersonnelId() != null
                || slot.getAssignedVisitorId() != null || slot.getAssignedReservationId() != null
                || !slot.checkAvailability()) return SlotStatus.OCCUPIED;
        return SlotStatus.AVAILABLE;
    }

    public synchronized SlotStatus classifySlot(ParkingSlot slot) {
        if (slot == null) {
            return SlotStatus.OCCUPIED;
        }
        ParkingSlot storedSlot = findStoredSlot(slot.getSlotNumber());
        if (!canAccessSlot(storedSlot)) return SlotStatus.OCCUPIED;
        return classifyStoredSlot(storedSlot);
    }

    /** Current capacity warnings by role zone and compatible vehicle class. */
    public synchronized List<String> getZoneAvailabilityWarnings() {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return Collections.emptyList();
        processVisitorNoShows();
        List<String> warnings = new ArrayList<>();
        String[][] zones = {{"Student", "Student"}, {"School Personnel", "School Personnel"}, {"Visitor", "Visitor"}};
        String[][] categories = {{"TWO_WHEELER", "2-Wheeler"}, {"FOUR_WHEELER", "4-Wheeler"}};
        for (String[] zone : zones) {
            for (String[] category : categories) {
                boolean available = false;
                for (ParkingSlot slot : parkingState.slots) {
                    if (zone[0].equalsIgnoreCase(slot.getZoneType())
                            && category[0].equals(slotCategory(slot))
                            && classifyStoredSlot(slot) == SlotStatus.AVAILABLE) {
                        available = true;
                        break;
                    }
                }
                if (!available) warnings.add(zone[1] + " Zone has no available " + category[1] + " parking slots.");
            }
        }
        return Collections.unmodifiableList(warnings);
    }

    /** Names are reported for review only; this method never renames or removes a slot. */
    public synchronized List<String> getSlotNamingIssues() {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return Collections.emptyList();
        List<String> issues = new ArrayList<>();
        for (ParkingSlot slot : parkingState.slots) {
            String issue = slotNameValidationError(slot.getSlotNumber(), slot.getZoneType());
            if (issue != null) issues.add(slot.getSlotNumber() + " in " + slot.getZoneType() + " Zone: " + issue);
        }
        return Collections.unmodifiableList(issues);
    }

    private int statusOrder(SlotStatus status) {
        return switch (status) {
            case AVAILABLE -> 0;
            case OCCUPIED -> 1;
            case RESERVED -> 2;
        };
    }

    /**
     * Returns parking slots filtered by the user's role, sorted by status:
     * Available first, then Occupied, then Reserved. Within each status
     * group, slots are arranged in ascending slot number order.
     */
    public synchronized List<ParkingSlot> getSlotsSortedByStatus(UserType role) {
        List<ParkingSlot> filtered = new ArrayList<>(getSlotsForUser(role));
        filtered.sort((a, b) -> {
            int orderA = statusOrder(classifySlot(a));
            int orderB = statusOrder(classifySlot(b));
            if (orderA != orderB) {
                return Integer.compare(orderA, orderB);
            }
            return a.getSlotNumber().compareToIgnoreCase(b.getSlotNumber());
        });
        return filtered;
    }

    public synchronized ParkingSlot findSlot(String slotNumber) {
        if (isBlank(slotNumber) || currentUser == null) return null;
        ParkingSlot slot = findStoredSlot(slotNumber);
        return canAccessSlot(slot) ? slot.copy() : null;
    }

    private static ParkingSlot findStoredSlot(List<ParkingSlot> source, String slotNumber) {
        if (slotNumber == null || slotNumber.trim().isEmpty()) return null;
        for (ParkingSlot slot : source) {
            if (slot.getSlotNumber().equalsIgnoreCase(slotNumber.trim())) {
                return slot;
            }
        }
        return null;
    }

    private ParkingSlot findStoredSlot(String slotNumber) {
        if (isBlank(slotNumber)) return null;
        for (ParkingSlot s : parkingState.slots) {
            if (s.getSlotNumber().equalsIgnoreCase(slotNumber.trim())) {
                return s;
            }
        }
        return null;
    }

    private List<ParkingSlot> copySlots(List<ParkingSlot> source) {
        List<ParkingSlot> copies = new ArrayList<>();
        for (ParkingSlot slot : source) copies.add(slot.copy());
        return Collections.unmodifiableList(copies);
    }

    private boolean canAccessSlot(ParkingSlot slot) {
        if (!canAccessZone(slot)) return false;
        UserType role = currentUser.getUserType();
        return (role != UserType.STUDENT && role != UserType.SCHOOL_PERSONNEL) || canAccessParkingSlotsForCurrentUser();
    }

    private boolean canAccessZone(ParkingSlot slot) {
        if (slot == null || currentUser == null) return false;
        if (currentUser.getUserType() == UserType.PARKING_ADMINISTRATOR) return true;
        String zone = zoneForRole(currentUser.getUserType());
        return zone != null && zone.equalsIgnoreCase(slot.getZoneType());
    }

    private String zoneForRole(UserType role) {
        return switch (role) {
            case STUDENT -> "Student";
            case SCHOOL_PERSONNEL -> "School Personnel";
            case VISITOR -> "Visitor";
            case PARKING_ADMINISTRATOR -> null;
        };
    }

    private boolean isCurrentUser(UserType role) {
        return currentUser != null && currentUser.getUserType() == role;
    }

    public synchronized String getAssignedSlotForCurrentUser() {
        if (currentUser == null) return null;
        String key = currentUser.getName().toLowerCase();
        if (currentUser.getUserType() == UserType.STUDENT) {
            Student st = students.get(key);
            return st != null ? st.viewAssignedSlot() : null;
        }
        if (currentUser.getUserType() == UserType.SCHOOL_PERSONNEL) {
            SchoolPersonnel sp = personnelMap.get(key);
            if (sp == null) return null;
            return sp.viewAssignedSlot() != null ? sp.viewAssignedSlot() : sp.viewReservedSlot();
        }
        return null;
    }

    /** Compatibility overload retained for callers that have not yet supplied a vehicle. */
    public synchronized String selectSlotForStudent(String slotNumber) {
        return selectSlotForStudent(slotNumber, null);
    }

    public synchronized String selectSlotForStudent(String slotNumber, String vehicleId) {
        if (currentUser == null || currentUser.getUserType() != UserType.STUDENT) {
            return "Only Students can select slots for immediate use.";
        }
        Student st = students.get(currentUser.getName().toLowerCase());
        if (st == null) return "Student profile not found.";
        if (st.viewAssignedSlot() != null || hasActiveParkingRecordForUser(currentUser.getUserId())) {
            return "You already have an active parking session. Please release your current parking slot before parking another vehicle.";
        }
        ParkingSlot slot = findStoredSlot(slotNumber);
        if (!canAccessZone(slot)) return "Slot not found.";
        if (slot == null) return "Slot not found.";
        if (!"Student".equalsIgnoreCase(slot.getZoneType())) {
            return "Students can only select Student zone slots.";
        }
        Vehicle vehicle = validateSelectedVehicleForParking(vehicleId, slot);
        if (vehicle == null) return selectedVehicleValidationMessage(vehicleId, slot);
        if (classifyStoredSlot(slot) != SlotStatus.AVAILABLE) {
            return "Slot " + slot.getSlotNumber() + " is not available.";
        }

        ParkingRecord record = newParkingRecord(vehicle, slot, st.getStudentId(), null, false);
        persistParkingRecord(record);
        st.setAssignedSlotNumber(slot.getSlotNumber());
        slot.updateAvailability(false);
        slot.setAssignedStudentId(st.getStudentId());
        parkingState.records.add(record);
        stateVersion++;
        return "OK";
    }

    /** Compatibility overload retained for callers that have not yet supplied a vehicle. */
    public synchronized String selectSlotForPersonnel(String slotNumber) {
        return selectSlotForPersonnel(slotNumber, null);
    }

    public synchronized String selectSlotForPersonnel(String slotNumber, String vehicleId) {
        if (currentUser == null || currentUser.getUserType() != UserType.SCHOOL_PERSONNEL) {
            return "Only School Personnel can select slots for immediate use.";
        }
        SchoolPersonnel sp = personnelMap.get(currentUser.getName().toLowerCase());
        if (sp == null) return "Personnel profile not found.";
        if (sp.viewAssignedSlot() != null || hasActiveParkingRecordForUser(currentUser.getUserId())) {
            return "You already have an active parking session. Please release your current parking slot before parking another vehicle.";
        }
        ParkingSlot slot = findStoredSlot(slotNumber);
        if (!canAccessZone(slot)) return "Slot not found.";
        if (slot == null) return "Slot not found.";
        if (!"School Personnel".equalsIgnoreCase(slot.getZoneType())) {
            return "School Personnel can only select School Personnel zone slots.";
        }
        Vehicle vehicle = validateSelectedVehicleForParking(vehicleId, slot);
        if (vehicle == null) return selectedVehicleValidationMessage(vehicleId, slot);
        if (classifyStoredSlot(slot) != SlotStatus.AVAILABLE) {
            return "Slot " + slot.getSlotNumber() + " is not available.";
        }

        ParkingRecord record = newParkingRecord(vehicle, slot, sp.getPersonnelId(), null, false);
        persistParkingRecord(record);
        sp.setAssignedSlotNumber(slot.getSlotNumber());
        slot.updateAvailability(false);
        slot.setAssignedPersonnelId(sp.getPersonnelId());
        parkingState.records.add(record);
        stateVersion++;
        return "OK";
    }

    private ParkingRecord newParkingRecord(Vehicle vehicle, ParkingSlot slot, String holderId,
                                           String reservationId, boolean surrenderedVisitorId) {
        return new ParkingRecord(AccountRepository.newId("REC-"), currentUser.getUserId(), holderId,
                vehicle == null ? null : vehicle.getVehicleId(), reservationId, slot.getSlotNumber(),
                vehicle == null ? null : vehicle.getPlateNumber(), LocalDateTime.now(), null,
                surrenderedVisitorId, currentUser.getUserType());
    }

    private void persistParkingRecord(ParkingRecord record) {
        try {
            accountRepository.createParkingRecord(record);
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to record parking entry.", ex);
        }
    }

    /** Returns this account's approved, unexpired vehicles that may be selected for a new session. */
    public List<Vehicle> getApprovedVehiclesForParking() {
        if (!isVehicleOwnerRole()) return Collections.emptyList();
        if (isCurrentUser(UserType.STUDENT) || isCurrentUser(UserType.SCHOOL_PERSONNEL)) {
            UserAccount account = findAccount(currentUser.getName());
            if (account == null || !"APPROVED".equalsIgnoreCase(account.getRegistrationStatus())) return Collections.emptyList();
        }
        List<Vehicle> eligible = new ArrayList<>();
        for (Vehicle vehicle : vehicles) {
            if (currentUser.getUserId().equals(vehicle.getOwnerId()) && vehicle.isApprovedAndValid()) {
                eligible.add(vehicle.copy());
            }
        }
        return Collections.unmodifiableList(eligible);
    }

    private Vehicle validateSelectedVehicleForParking(String vehicleId, ParkingSlot slot) {
        if (isBlank(vehicleId) || !isVehicleOwnerRole()) return null;
        if (isCurrentUser(UserType.STUDENT) || isCurrentUser(UserType.SCHOOL_PERSONNEL)) {
            UserAccount account = findAccount(currentUser.getName());
            if (account == null || !"APPROVED".equalsIgnoreCase(account.getRegistrationStatus())) return null;
        }
        Vehicle vehicle = findStoredVehicle(vehicleId);
        if (vehicle == null || !currentUser.getUserId().equals(vehicle.getOwnerId())) return null;
        if (!vehicle.isApprovedAndValid() || !isVehicleCompatibleWithSlot(vehicle, slot)) return null;
        return vehicle;
    }

    private String selectedVehicleValidationMessage(String vehicleId, ParkingSlot slot) {
        if (isBlank(vehicleId)) return "Select one of your approved vehicles before choosing a parking slot.";
        Vehicle vehicle = findStoredVehicle(vehicleId);
        if (vehicle == null || currentUser == null || !currentUser.getUserId().equals(vehicle.getOwnerId())) {
            return "That vehicle is not registered to the signed-in account.";
        }
        if (vehicle.isExpired() || "EXPIRED".equalsIgnoreCase(vehicle.getRegistrationStatus())) {
            return "The selected vehicle registration has expired. Renew it and wait for approval before parking.";
        }
        if (!"APPROVED".equalsIgnoreCase(vehicle.getRegistrationStatus())) {
            return "The selected vehicle is not approved. Wait for Administrator approval before parking.";
        }
        if (vehicle.getExpirationDate() == null) {
            return "The selected vehicle has no valid approval period. Contact the Administrator before parking.";
        }
        if (!isVehicleCompatibleWithSlot(vehicle, slot)) {
            String vehicleCategory = vehicleCategory(vehicle);
            String requiredCategory = "TWO_WHEELER".equals(vehicleCategory) ? "Motorcycle / 2-Wheeler" : "Car / 4-Wheeler";
            return "This vehicle is not compatible with the selected slot. Choose a " + requiredCategory + " slot.";
        }
        return "An approved, unexpired, compatible vehicle is required.";
    }

    private boolean isVehicleCompatibleWithSlot(Vehicle vehicle, ParkingSlot slot) {
        if (vehicle == null || slot == null) return false;
        return isVehicleTypeCompatibleWithSlot(vehicle.getVehicleType(), slot);
    }

    private boolean isVehicleTypeCompatibleWithSlot(String vehicleType, ParkingSlot slot) {
        if (slot == null) return false;
        String vehicleCategory = vehicleCategory(vehicleType);
        String slotCategory = slotCategory(slot);
        return vehicleCategory != null && vehicleCategory.equals(slotCategory);
    }

    private String vehicleCategory(Vehicle vehicle) {
        return vehicle == null ? null : vehicleCategory(vehicle.getVehicleType());
    }

    private String vehicleCategory(String vehicleType) {
        String type = vehicleType == null ? "" : vehicleType.trim().toLowerCase();
        if (type.equals("motorcycle") || type.equals("motorbike")) return "TWO_WHEELER";
        if (type.equals("car") || type.equals("sedan") || type.equals("suv") || type.equals("van")) return "FOUR_WHEELER";
        return null;
    }

    /** Existing slotType values represent the physical size within each role-specific zone. */
    private String slotCategory(ParkingSlot slot) {
        String type = slot.getSlotType() == null ? "" : slot.getSlotType().trim().toLowerCase();
        if (type.equals("motorcycle") || type.equals("2-wheeler") || type.equals("two-wheeler")) return "TWO_WHEELER";
        if (type.equals("standard") || type.equals("pwd") || type.equals("car")
                || type.equals("4-wheeler") || type.equals("four-wheeler")) return "FOUR_WHEELER";
        return null;
    }

    /** Legacy entry point retained; Personnel must also identify the registered vehicle being reserved. */
    public synchronized String requestReservation(String slotNumber, String startDateTime, String endDateTime) {
        return requestReservation(slotNumber, startDateTime, endDateTime, null);
    }

    public synchronized String requestReservation(String slotNumber, String startDateTime,
                                                  String endDateTime, String vehicleId) {
        if (currentUser == null) return "Not logged in.";
        UserType role = currentUser.getUserType();
        if (role == UserType.VISITOR) {
            return "Visitors must submit the Visitor reservation form; the Administrator assigns the slot and time.";
        }
        if (role != UserType.SCHOOL_PERSONNEL) {
            return "Only School Personnel can use this reservation request.";
        }
        ParkingSlot slot = findStoredSlot(slotNumber);
        if (!canAccessZone(slot)) return "Slot not found.";
        if (slot == null) return "Slot not found.";
        if (role == UserType.SCHOOL_PERSONNEL && !"School Personnel".equalsIgnoreCase(slot.getZoneType())) {
            return "School Personnel can only request School Personnel zone slots.";
        }
        Vehicle personnelVehicle = null;
        if (role == UserType.SCHOOL_PERSONNEL) {
            personnelVehicle = validateSelectedVehicleForParking(vehicleId, slot);
            if (personnelVehicle == null) return selectedVehicleValidationMessage(vehicleId, slot);
            SchoolPersonnel holder = personnelMap.get(currentUser.getName().toLowerCase());
            if (holder != null && holder.viewAssignedSlot() != null) {
                return "You already have an assigned slot (" + holder.viewAssignedSlot()
                        + "). Release it before requesting a reservation.";
            }
        }
        if (classifyStoredSlot(slot) != SlotStatus.AVAILABLE) {
            return "Slot " + slot.getSlotNumber() + " is currently not available.";
        }

        String dateError = validateReservationWindow(startDateTime, endDateTime);
        if (dateError != null) {
            return dateError;
        }

        String conflictError = validateReservationConflicts(slot, startDateTime, endDateTime);
        if (conflictError != null) {
            return conflictError;
        }

        Reservation res = new Reservation(
                AccountRepository.newId("RES-"),
                currentUser.getUserId(),
                currentUser.getName(),
                role,
                slot.getSlotNumber(),
                startDateTime.trim(),
                endDateTime.trim(),
                "Pending",
                personnelVehicle == null ? null : personnelVehicle.getVehicleId(),
                null,
                null,
                null,
                null
        );
        try {
            accountRepository.createPersonnelReservation(res);
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to save the School Personnel reservation.", ex);
        }
        parkingState.reservations.add(res);
        stateVersion++;
        return "OK";
    }

    /** Visitor requests contain no chosen slot or arrival/departure time; the Administrator assigns both later. */
    public synchronized String submitVisitorReservation(String fullName, String plateNumber, String vehicleType,
                                                        String visitPurpose, String requestedDateText) {
        if (!isCurrentUser(UserType.VISITOR)) return currentUser == null
                ? "Not logged in." : "Only Visitors can submit Visitor reservation requests.";
        if (isBlank(fullName) || isBlank(plateNumber) || isBlank(vehicleType)
                || isBlank(visitPurpose) || isBlank(requestedDateText)) {
            return "Complete your name, plate number, vehicle type, visit purpose, and reservation date.";
        }
        String normalizedType = vehicleType.trim();
        if (!List.of("Car", "Sedan", "SUV", "Van", "Motorcycle").contains(normalizedType)) {
            return "Choose Car, Sedan, SUV, Van, or Motorcycle as the vehicle type.";
        }
        LocalDate requestedDate;
        try {
            requestedDate = LocalDate.parse(requestedDateText.trim());
        } catch (java.time.DateTimeException ex) {
            return "Enter the reservation date as yyyy-MM-dd.";
        }
        if (requestedDate.isBefore(LocalDate.now())) return "The reservation date must be today or a future date.";

        try {
            reloadPersistedVisitorReservations(currentUser.getUserId());
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to check existing Visitor reservations.", ex);
        }
        processVisitorNoShows();
        String cleanPlate = plateNumber.trim().toUpperCase();
        Reservation activeReservation = findActiveVisitorReservationInMemory(currentUser.getUserId());
        if (activeReservation != null) return activeVisitorReservationMessage(activeReservation);
        String reservationId = AccountRepository.newId("RES-");
        boolean created;
        try {
            activeReservation = accountRepository.findActiveVisitorReservation(currentUser.getUserId());
            if (activeReservation != null) return activeVisitorReservationMessage(activeReservation);
            created = accountRepository.createVisitorReservationIfNoneActive(reservationId,
                    currentUser.getUserId(), fullName.trim(), cleanPlate, normalizedType,
                    visitPurpose.trim(), requestedDate);
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to save the Visitor reservation.", ex);
        }
        if (!created) {
            return "You already have an active Visitor reservation. Wait until it is completed, cancelled, rejected, or marked no-show before submitting another request.";
        }
        Reservation reservation = new Reservation(reservationId, currentUser.getUserId(),
                fullName.trim(), UserType.VISITOR, null, null, null, "Pending", null,
                cleanPlate, normalizedType, visitPurpose.trim(), requestedDate);
        parkingState.reservations.add(reservation);
        stateVersion++;
        return "OK";
    }

    private Reservation findActiveVisitorReservationInMemory(String requesterId) {
        for (Reservation reservation : parkingState.reservations) {
            if (requesterId.equals(reservation.getRequesterId())
                    && reservation.getRequesterRole() == UserType.VISITOR
                    && isActiveVisitorReservation(reservation)) return reservation;
        }
        return null;
    }

    private List<Reservation> reloadPersistedVisitorReservations(String requesterId) throws SQLException {
        List<Reservation> persisted = accountRepository.findReservationsForRequester(requesterId);
        parkingState.reservations.removeIf(
                reservation -> requesterId.equals(reservation.getRequesterId()));
        parkingState.reservations.addAll(persisted);
        return persisted;
    }

    private boolean isActiveVisitorReservation(Reservation reservation) {
        return "Pending".equalsIgnoreCase(reservation.getStatus())
                || "Approved".equalsIgnoreCase(reservation.getStatus())
                || "Arrived".equalsIgnoreCase(reservation.getStatus());
    }

    private String activeVisitorReservationMessage(Reservation reservation) {
        String slotDetails = reservation.getSlotNumber() == null
                ? "" : " Assigned slot: " + reservation.getSlotNumber() + ".";
        return "You already have an active Visitor reservation."
                + slotDetails
                + " Wait until it is completed, cancelled, rejected, or marked no-show before submitting another request.";
    }

    /** Administrator-only list of currently available Visitor-zone slots for assignment. */
    public synchronized List<ParkingSlot> getAvailableVisitorSlots() {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return Collections.emptyList();
        processVisitorNoShows();
        List<ParkingSlot> available = new ArrayList<>();
        for (ParkingSlot slot : parkingState.slots) {
            if ("Visitor".equalsIgnoreCase(slot.getZoneType())
                    && classifyStoredSlot(slot) == SlotStatus.AVAILABLE) {
                available.add(slot.copy());
            }
        }
        return Collections.unmodifiableList(available);
    }

    public synchronized int getPendingVisitorReservationCount() {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return 0;
        reloadPersistedReservationsForAdministrator();
        processVisitorNoShows();
        int count = 0;
        for (Reservation reservation : parkingState.reservations) {
            if (reservation.getRequesterRole() == UserType.VISITOR
                    && "Pending".equalsIgnoreCase(reservation.getStatus())) count++;
        }
        return count;
    }

    public synchronized int getPendingReservationCount() {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return 0;
        reloadPersistedReservationsForAdministrator();
        processVisitorNoShows();
        int count = 0;
        for (Reservation reservation : parkingState.reservations) {
            if (!"Pending".equalsIgnoreCase(reservation.getStatus())) continue;
            if (reservation.getRequesterRole() == UserType.VISITOR
                    || reservation.getRequesterRole() == UserType.SCHOOL_PERSONNEL) count++;
        }
        return count;
    }

    /** Assigns an available Visitor slot and Administrator-selected times before approving the request. */
    public synchronized String assignAndApproveVisitorReservation(String reservationId, String slotNumber,
                                                                  String startTime, String endTime) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return "Only Administrators can assign and approve Visitor reservations.";
        Reservation reservation = findReservation(reservationId);
        if (reservation == null) return "Reservation not found.";
        if (reservation.getRequesterRole() != UserType.VISITOR) return "This action is only for Visitor reservations.";
        if (!"Pending".equalsIgnoreCase(reservation.getStatus())) return "Reservation is already " + reservation.getStatus() + ".";
        ParkingSlot slot = findStoredSlot(slotNumber);
        if (slot == null || !"Visitor".equalsIgnoreCase(slot.getZoneType())) return "Choose a Visitor-zone slot.";
        if (classifyStoredSlot(slot) != SlotStatus.AVAILABLE) return "That slot is occupied or already reserved.";
        if (reservation.getRequestedDate() == null) return "This Visitor request has no valid reservation date.";
        if (!isVehicleTypeCompatibleWithSlot(reservation.getVehicleType(), slot)) {
            return "The selected Visitor slot is not compatible with this vehicle type.";
        }

        String startDateTime = combineReservationDateAndTime(reservation.getRequestedDate(), startTime);
        String endDateTime = combineReservationDateAndTime(reservation.getRequestedDate(), endTime);
        if (startDateTime == null || endDateTime == null) return "Enter start and end times as HH:mm.";
        String windowError = validateReservationWindow(startDateTime, endDateTime);
        if (windowError != null) return windowError;
        String conflict = reservationWindowConflict(slot.getSlotNumber(), startDateTime, endDateTime, reservationId);
        if (conflict != null) return conflict;

        Reservation approvedReservation = reservation.copy();
        approvedReservation.assignSlotAndTime(slot.getSlotNumber(), startDateTime, endDateTime);
        approvedReservation.approve();
        try {
            if (!accountRepository.updateVisitorReservation(approvedReservation, slot)) {
                refreshVisitorReservationState(reservation.getRequesterId());
                return "Reservation changed before approval; its current state was refreshed.";
            }
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to approve the Visitor reservation.", ex);
        }
        reservation.assignSlotAndTime(slot.getSlotNumber(), startDateTime, endDateTime);
        reservation.approve();
        slot.updateAvailability(false);
        slot.setAssignedVisitorId(reservation.getRequesterId());
        slot.setAssignedReservationId(reservation.getReservationId());
        stateVersion++;
        logAdminActivity("APPROVE_RESERVATION", "Reservation " + reservation.getReservationId(),
                "Assigned slot " + slot.getSlotNumber() + " and approved Visitor reservation for "
                        + reservation.getRequesterName(),
                "SUCCESS");
        return "OK";
    }

    private String combineReservationDateAndTime(LocalDate date, String timeText) {
        if (date == null || isBlank(timeText)) return null;
        try {
            LocalTime time = LocalTime.parse(timeText.trim(), DateTimeFormatter.ofPattern("HH:mm").withResolverStyle(ResolverStyle.STRICT));
            return date + " " + time.format(DateTimeFormatter.ofPattern("HH:mm"));
        } catch (java.time.DateTimeException ex) {
            return null;
        }
    }

    private String reservationWindowConflict(String slotNumber, String startDateTime,
                                            String endDateTime, String exceptReservationId) {
        LocalDateTime start = parseReservationDateTime(startDateTime);
        LocalDateTime end = parseReservationDateTime(endDateTime);
        if (start == null || end == null) return "Invalid reservation date or time.";
        Reservation candidate = findReservation(exceptReservationId);
        for (Reservation existing : parkingState.reservations) {
            if (existing.getReservationId().equalsIgnoreCase(exceptReservationId)
                    || !isActiveReservation(existing, LocalDateTime.now())) continue;
            LocalDateTime existingStart = parseReservationDateTime(existing.getStartDateTime());
            LocalDateTime existingEnd = parseReservationDateTime(existing.getEndDateTime());
            if (existingStart == null || existingEnd == null || !windowsOverlap(start, end, existingStart, existingEnd)) continue;
            if (existing.getSlotNumber() != null && slotNumber.equalsIgnoreCase(existing.getSlotNumber())) {
                return "That slot already has an overlapping reservation.";
            }
            if (candidate != null && candidate.getRequesterId().equals(existing.getRequesterId())) {
                return "This Visitor already has an overlapping reservation.";
            }
        }
        return null;
    }

    private Reservation findReservation(String reservationId) {
        if (isBlank(reservationId)) return null;
        for (Reservation reservation : parkingState.reservations) {
            if (reservation.getReservationId().equalsIgnoreCase(reservationId.trim())) return reservation;
        }
        return null;
    }

    public String validateReservationWindow(String startDateTime, String endDateTime) {
        if (isBlank(startDateTime) || isBlank(endDateTime)) {
            return "Start and end date/time are required.";
        }
        LocalDateTime start = parseReservationDateTime(startDateTime);
        LocalDateTime end = parseReservationDateTime(endDateTime);
        if (start == null || end == null) {
            return "Invalid date/time format. Use yyyy-MM-dd HH:mm (e.g., 2026-11-27 08:00).";
        }
        if (!start.isAfter(LocalDateTime.now())) {
            return "Start time must be in the future.";
        }
        if (!end.isAfter(start)) {
            return "End time must be after the start time.";
        }
        return null;
    }

    private String validateReservationConflicts(ParkingSlot slot, String startDateTime, String endDateTime) {
        if (slot == null) return "Choose a valid parking slot.";
        LocalDateTime newStart = parseReservationDateTime(startDateTime);
        LocalDateTime newEnd = parseReservationDateTime(endDateTime);
        if (newStart == null || newEnd == null) {
            return "Invalid date/time format. Use yyyy-MM-dd HH:mm (e.g., 2026-11-27 08:00).";
        }

        String requesterId = currentUser.getUserId();
        LocalDateTime now = LocalDateTime.now();

        for (Reservation existing : parkingState.reservations) {
            if (!isActiveReservation(existing, now)) continue;
            if (existing.getSlotNumber() == null) continue;

            LocalDateTime exStart = parseReservationDateTime(existing.getStartDateTime());
            LocalDateTime exEnd = parseReservationDateTime(existing.getEndDateTime());
            if (exStart == null || exEnd == null) continue;
            if (!windowsOverlap(newStart, newEnd, exStart, exEnd)) continue;

            boolean sameRequester = requesterId.equals(existing.getRequesterId());
            boolean sameSlot = existing.getSlotNumber().equalsIgnoreCase(slot.getSlotNumber());

            if (sameRequester && sameSlot && exStart.equals(newStart) && exEnd.equals(newEnd)) {
                return "Duplicate reservation: you already requested slot " + slot.getSlotNumber()
                        + " for this time (" + existing.getReservationId() + ").";
            }
            if (sameSlot) {
                return "Slot " + slot.getSlotNumber() + " is already reserved for an overlapping time.";
            }
            if (sameRequester) {
                return "You already have a reservation (" + existing.getReservationId()
                        + ") for slot " + existing.getSlotNumber() + " that overlaps this time.";
            }
        }

        if (currentUser.getUserType() == UserType.SCHOOL_PERSONNEL) {
            for (Reservation existing : parkingState.reservations) {
                if (isActiveReservation(existing, now) && requesterId.equals(existing.getRequesterId())) {
                    return "You already have an active reservation (" + existing.getReservationId()
                            + ") for slot " + existing.getSlotNumber()
                            + ". School Personnel can hold only one active reservation at a time.";
                }
            }
        }
        return null;
    }

    private String validateApprovalConflicts(Reservation target) {
        LocalDateTime tStart = parseReservationDateTime(target.getStartDateTime());
        LocalDateTime tEnd = parseReservationDateTime(target.getEndDateTime());
        if (tStart == null || tEnd == null) {
            return "Reservation has an invalid date/time. Reject it instead.";
        }
        for (Reservation other : parkingState.reservations) {
            if (other == target || !"Approved".equalsIgnoreCase(other.getStatus())) continue;
            if (other.getSlotNumber() == null) continue;

            LocalDateTime oStart = parseReservationDateTime(other.getStartDateTime());
            LocalDateTime oEnd = parseReservationDateTime(other.getEndDateTime());
            if (oStart == null || oEnd == null) continue;
            if (!windowsOverlap(tStart, tEnd, oStart, oEnd)) continue;

            if (other.getSlotNumber().equalsIgnoreCase(target.getSlotNumber())) {
                return "Slot " + target.getSlotNumber() + " is already approved for an overlapping time ("
                        + other.getReservationId() + ").";
            }
            if (other.getRequesterId().equals(target.getRequesterId())) {
                return "The requester already has an approved reservation (" + other.getReservationId()
                        + ") that overlaps this time.";
            }
        }
        return null;
    }

    private String validatePersonnelApprovalLimit(Reservation target) {
        if (target.getRequesterRole() != UserType.SCHOOL_PERSONNEL) return null;
        LocalDateTime now = LocalDateTime.now();
        for (Reservation other : parkingState.reservations) {
            if (other == target) continue;
            if (isActiveReservation(other, now) && target.getRequesterId().equals(other.getRequesterId())) {
                return "You already have an active reservation (" + other.getReservationId()
                        + ") for slot " + other.getSlotNumber()
                        + ". School Personnel can hold only one active reservation at a time.";
            }
        }
        return null;
    }

    private static boolean isActiveReservation(Reservation r, LocalDateTime now) {
        if ("Arrived".equalsIgnoreCase(r.getStatus())) return true;
        boolean active = "Pending".equalsIgnoreCase(r.getStatus()) || "Approved".equalsIgnoreCase(r.getStatus());
        if (!active) return false;
        LocalDateTime end = parseReservationDateTime(r.getEndDateTime());
        return end == null || end.isAfter(now);
    }

    private boolean windowsOverlap(LocalDateTime aStart, LocalDateTime aEnd, LocalDateTime bStart, LocalDateTime bEnd) {
        return aStart.isBefore(bEnd) && bStart.isBefore(aEnd);
    }

    private static LocalDateTime parseReservationDateTime(String text) {
        if (isBlank(text)) return null;
        try {
            return LocalDateTime.parse(text.trim(), RESERVATION_FORMAT);
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    public synchronized List<Reservation> getReservations() {
        processVisitorNoShows();
        if (currentUser == null) return Collections.emptyList();
        if (currentUser.getUserType() == UserType.VISITOR) {
            try {
                List<Reservation> persisted = reloadPersistedVisitorReservations(currentUser.getUserId());
                List<Reservation> copies = new ArrayList<>();
                for (Reservation reservation : persisted) copies.add(reservation.copy());
                return Collections.unmodifiableList(copies);
            } catch (SQLException ex) {
                throw new DatabaseException("Unable to load Visitor reservations.", ex);
            }
        }
        if (currentUser.getUserType() == UserType.PARKING_ADMINISTRATOR) {
            reloadPersistedReservationsForAdministrator();
        } else if (currentUser.getUserType() == UserType.STUDENT
                || currentUser.getUserType() == UserType.SCHOOL_PERSONNEL) {
            try {
                replaceReservationsForRequester(currentUser.getUserId(),
                        accountRepository.findReservationsForRequester(currentUser.getUserId()));
            } catch (SQLException ex) {
                throw new DatabaseException("Unable to load your reservations.", ex);
            }
            if (currentUser.getUserType() == UserType.SCHOOL_PERSONNEL) {
                SchoolPersonnel personnel = personnelMap.get(currentUser.getName().toLowerCase(Locale.ROOT));
                if (personnel != null) {
                    personnel.clearReservedSlot();
                    LocalDateTime now = LocalDateTime.now();
                    for (Reservation reservation : parkingState.reservations) {
                        if (currentUser.getUserId().equals(reservation.getRequesterId())
                                && "Approved".equalsIgnoreCase(reservation.getStatus())
                                && isActiveReservation(reservation, now)) {
                            personnel.reservedSlot(reservation.getSlotNumber());
                            break;
                        }
                    }
                }
            }
        }
        List<Reservation> visible = new ArrayList<>();
        for (Reservation reservation : parkingState.reservations) {
            if (currentUser.getUserType() == UserType.PARKING_ADMINISTRATOR
                    || currentUser.getUserId().equals(reservation.getRequesterId())) {
                visible.add(reservation.copy());
            }
        }
        return Collections.unmodifiableList(visible);
    }

    private void reloadPersistedReservationsForAdministrator() {
        try {
            for (Reservation reservation : accountRepository.findAllReservations()) {
                parkingState.reservations.removeIf(existing ->
                        existing.getReservationId().equals(reservation.getReservationId()));
                parkingState.reservations.add(reservation);
            }
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to load reservations from the Parking-ka-BOSS database.", ex);
        }
    }

    synchronized void refreshVisitorReservationState(String requesterId) {
        try {
            AccountRepository.ParkingStateSnapshot snapshot = parkingStateSnapshotLoader.load();
            ParkingState refreshedState = buildParkingState(snapshot);
            reconcileCachedUserParkingState(refreshedState);
            parkingState = refreshedState;
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to refresh the Visitor reservation state.", ex);
        }
    }

    static ParkingState buildParkingState(AccountRepository.ParkingStateSnapshot snapshot) {
        List<ParkingSlot> refreshedSlots = snapshot.getSlots();
        List<Reservation> refreshedReservations = snapshot.getReservations();
        List<ParkingRecord> refreshedRecords = snapshot.getRecords();
        restorePersistedSlotState(refreshedSlots, refreshedReservations, refreshedRecords);
        return new ParkingState(refreshedSlots, refreshedReservations, refreshedRecords);
    }

    synchronized ParkingState copyParkingState() {
        List<ParkingSlot> slots = new ArrayList<>();
        for (ParkingSlot slot : parkingState.slots) slots.add(slot.copy());
        List<Reservation> reservations = new ArrayList<>();
        for (Reservation reservation : parkingState.reservations) reservations.add(reservation.copy());
        List<ParkingRecord> records = new ArrayList<>();
        for (ParkingRecord record : parkingState.records) records.add(record.copy());
        return new ParkingState(slots, reservations, records);
    }

    private void reconcileCachedUserParkingState(ParkingState refreshedState) {
        if (currentUser == null) return;
        String username = currentUser.getName().toLowerCase(Locale.ROOT);
        if (currentUser.getUserType() == UserType.STUDENT) {
            Student student = students.get(username);
            if (student == null) return;
            String assignedSlot = null;
            for (ParkingRecord record : refreshedState.records) {
                if (record.getExitTime() == null && currentUser.getUserId().equals(record.getVisitorId())) {
                    assignedSlot = record.getSlotNumber();
                }
            }
            student.setAssignedSlotNumber(assignedSlot);
        } else if (currentUser.getUserType() == UserType.SCHOOL_PERSONNEL) {
            SchoolPersonnel personnel = personnelMap.get(username);
            if (personnel == null) return;
            String assignedSlot = null;
            String reservedSlot = null;
            LocalDateTime now = LocalDateTime.now();
            for (ParkingRecord record : refreshedState.records) {
                if (record.getExitTime() == null && currentUser.getUserId().equals(record.getVisitorId())) {
                    assignedSlot = record.getSlotNumber();
                }
            }
            for (Reservation reservation : refreshedState.reservations) {
                if (currentUser.getUserId().equals(reservation.getRequesterId())
                        && reservation.getRequesterRole() == UserType.SCHOOL_PERSONNEL
                        && "Approved".equalsIgnoreCase(reservation.getStatus())
                        && isActiveReservation(reservation, now)) {
                    reservedSlot = reservation.getSlotNumber();
                    break;
                }
            }
            personnel.setAssignedSlotNumber(assignedSlot);
            personnel.clearReservedSlot();
            if (reservedSlot != null) personnel.reservedSlot(reservedSlot);
        }
    }

    public synchronized String approveReservation(String reservationId) {
        if (currentUser == null || currentUser.getUserType() != UserType.PARKING_ADMINISTRATOR) {
            return "Only Parking Administrators can approve reservations.";
        }
        for (Reservation r : parkingState.reservations) {
            if (r.getReservationId().equalsIgnoreCase(reservationId)) {
                if (!"Pending".equalsIgnoreCase(r.getStatus())) {
                    return "Reservation is already " + r.getStatus() + ".";
                }
                if (r.getRequesterRole() == UserType.VISITOR) {
                    return "Assign an available Visitor slot and time before approving this request.";
                }
                if (r.getRequesterRole() != UserType.SCHOOL_PERSONNEL) {
                    return "Only School Personnel reservations can be approved with this action.";
                }
                ParkingSlot slot = findStoredSlot(r.getSlotNumber());
                if (slot == null || classifyStoredSlot(slot) != SlotStatus.AVAILABLE) {
                    return "Target slot is no longer available.";
                }
                if (!"School Personnel".equalsIgnoreCase(slot.getZoneType())) {
                    return "Slot " + slot.getSlotNumber() + " is not in the requester's zone.";
                }
                String windowError = validateReservationWindow(r.getStartDateTime(), r.getEndDateTime());
                if (windowError != null) {
                    return "Cannot approve: " + windowError + " Reject this reservation instead.";
                }
                String approvalConflict = validateApprovalConflicts(r);
                if (approvalConflict != null) {
                    return approvalConflict;
                }
                String personnelLimit = validatePersonnelApprovalLimit(r);
                if (personnelLimit != null) {
                    return personnelLimit;
                }
                try {
                    replaceVehiclesForOwner(r.getRequesterId(),
                            accountRepository.findVehiclesForOwner(r.getRequesterId()));
                } catch (SQLException ex) {
                    throw new DatabaseException("Unable to verify the reserved Personnel vehicle.", ex);
                }
                Vehicle reservedVehicle = findStoredVehicle(r.getVehicleId());
                if (reservedVehicle == null || !r.getRequesterId().equals(reservedVehicle.getOwnerId())) {
                    return "The reservation's vehicle is missing or is not owned by the requester.";
                }
                if (!reservedVehicle.isApprovedAndValid()) {
                    return "The reservation's vehicle is pending approval or expired.";
                }
                if (!isVehicleCompatibleWithSlot(reservedVehicle, slot)) {
                    return "The reserved vehicle is not compatible with this slot.";
                }
                try {
                    accountRepository.approvePersonnelReservation(r, currentUser.getUserId());
                } catch (SQLException ex) {
                    throw new DatabaseException("Unable to approve the School Personnel reservation.", ex);
                }
                r.approve();
                slot.updateAvailability(false);
                slot.setAssignedPersonnelId(r.getRequesterId());
                slot.setAssignedReservationId(r.getReservationId());
                SchoolPersonnel sp = personnelMap.get(r.getRequesterName().toLowerCase());
                if (sp != null) sp.reservedSlot(slot.getSlotNumber());
                stateVersion++;
                logAdminActivity("APPROVE_RESERVATION", "Reservation " + r.getReservationId(),
                        "Approved School Personnel reservation for " + r.getRequesterName()
                                + " on slot " + r.getSlotNumber(),
                        "SUCCESS");
                return "OK";
            }
        }
        return "Reservation ID not found.";
    }

    public synchronized String rejectReservation(String reservationId) {
        return rejectReservation(reservationId, "");
    }

    public synchronized String rejectReservation(String reservationId, String reason) {
        if (currentUser == null || currentUser.getUserType() != UserType.PARKING_ADMINISTRATOR) {
            return "Only Parking Administrators can reject reservations.";
        }
        if (isBlank(reason)) return "A rejection reason is required.";
        for (Reservation r : parkingState.reservations) {
            if (r.getReservationId().equalsIgnoreCase(reservationId)) {
                if (!"Pending".equalsIgnoreCase(r.getStatus())) {
                    return "Reservation is already " + r.getStatus() + ".";
                }
                if (r.getRequesterRole() == UserType.VISITOR) {
                    Reservation rejectedReservation = r.copy();
                    rejectedReservation.reject(reason);
                    try {
                        if (!accountRepository.updateVisitorReservation(rejectedReservation, "Pending")) {
                            refreshVisitorReservationState(r.getRequesterId());
                            return "Reservation changed before rejection; its current state was refreshed.";
                        }
                    } catch (SQLException ex) {
                        throw new DatabaseException("Unable to reject the Visitor reservation.", ex);
                    }
                } else if (r.getRequesterRole() == UserType.SCHOOL_PERSONNEL) {
                    Reservation rejectedReservation = r.copy();
                    rejectedReservation.reject(reason);
                    try {
                        accountRepository.rejectPersonnelReservation(rejectedReservation);
                    } catch (SQLException ex) {
                        throw new DatabaseException("Unable to reject the School Personnel reservation.", ex);
                    }
                } else {
                    return "This reservation type cannot be rejected with this action.";
                }
                r.reject(reason);
                stateVersion++;
                logAdminActivity("REJECT_RESERVATION", "Reservation " + r.getReservationId(),
                        "Rejected " + r.getRequesterRole().getLabel() + " reservation for "
                                + r.getRequesterName() + ": " + reason.trim(),
                        "SUCCESS");
                return "OK";
            }
        }
        return "Reservation ID not found.";
    }

    public synchronized String markVisitorArrived(String reservationId) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return "Only Administrators can mark a Visitor as arrived.";
        reloadPersistedReservationsForAdministrator();
        Reservation reservation = findReservation(reservationId);
        if (reservation == null) return "Reservation not found.";
        if (reservation.getRequesterRole() != UserType.VISITOR) return "Arrival processing is only for Visitor reservations.";
        if (!"Approved".equalsIgnoreCase(reservation.getStatus())) return "Only an approved Visitor reservation can be marked arrived.";
        ParkingSlot slot = findStoredSlot(reservation.getSlotNumber());
        if (slot == null) return "The assigned Visitor slot is no longer available.";
        if (hasActiveParkingRecordForSlot(slot.getSlotNumber())) {
            return "The assigned slot already has an active parking record.";
        }
        if (!isSlotHeldByReservation(slot, reservation) || slot.checkAvailability()) {
            return "The assigned slot is no longer reserved by this reservation.";
        }
        if (hasActiveParkingRecordForUser(reservation.getRequesterId())) {
            return "This account already has an active parking session.";
        }
        LocalDateTime now = LocalDateTime.now();
        Reservation arrivedReservation = reservation.copy();
        arrivedReservation.markArrived(now);
        ParkingRecord record = new ParkingRecord(AccountRepository.newId("REC-"),
                reservation.getRequesterId(), reservation.getRequesterId(), null,
                reservation.getReservationId(), slot.getSlotNumber(), reservation.getPlateNumber(),
                now, null, true, UserType.VISITOR);
        try {
            if (!accountRepository.recordVisitorArrival(arrivedReservation, record)) {
                refreshVisitorReservationState(reservation.getRequesterId());
                return "Reservation changed before arrival; its current state was refreshed.";
            }
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to record the Visitor arrival.", ex);
        }
        reservation.markArrived(now);
        parkingState.records.add(record);
        stateVersion++;
        logAdminActivity("VEHICLE_ENTRY", "Slot " + slot.getSlotNumber(),
                "Recorded Visitor arrival (" + reservation.getPlateNumber() + ") for "
                        + reservation.getRequesterName(),
                "SUCCESS");
        return "OK";
    }

    public synchronized String markVisitorDeparted(String reservationId) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return "Only Administrators can mark a Visitor as departed.";
        Reservation reservation = findReservation(reservationId);
        if (reservation == null) return "Reservation not found.";
        if (reservation.getRequesterRole() != UserType.VISITOR) return "Departure processing is only for Visitor reservations.";
        if ("Approved".equalsIgnoreCase(reservation.getStatus())) {
            ParkingSlot approvedSlot = findStoredSlot(reservation.getSlotNumber());
            if (approvedSlot == null || !isSlotHeldByReservation(approvedSlot, reservation)) {
                return "The assigned slot is no longer reserved by this reservation.";
            }
            LocalDateTime releaseTime = LocalDateTime.now();
            Reservation releasedReservation = reservation.copy();
            releasedReservation.markDeparted(releaseTime);
            try {
                if (!accountRepository.releaseReservationWithoutArrival(releasedReservation, releaseTime)) {
                    refreshVisitorReservationState(reservation.getRequesterId());
                    return "Reservation changed before release; its current state was refreshed.";
                }
            } catch (SQLException ex) {
                throw new DatabaseException("Unable to release the Visitor reservation.", ex);
            }
            reservation.markDeparted(releaseTime);
            approvedSlot.clearAssignments();
            approvedSlot.updateAvailability(true);
            stateVersion++;
            logAdminActivity("VEHICLE_EXIT", "Slot " + approvedSlot.getSlotNumber(),
                    "Released approved Visitor reservation (" + reservation.getPlateNumber()
                            + ") for " + reservation.getRequesterName(),
                    "SUCCESS");
            return "OK";
        }
        if (!"Arrived".equalsIgnoreCase(reservation.getStatus())) {
            refreshVisitorReservationState(reservation.getRequesterId());
            return "Only an approved or arrived Visitor reservation can be marked departed.";
        }
        ParkingSlot slot = findStoredSlot(reservation.getSlotNumber());
        if (!isSlotHeldByReservation(slot, reservation) || slot.checkAvailability()) {
            return "The assigned slot is no longer occupied by this reservation.";
        }
        ParkingRecord activeRecord = findActiveVisitorRecord(reservation);
        if (activeRecord == null || hasOtherActiveParkingRecordForSlot(slot.getSlotNumber(), activeRecord)) {
            return "The active parking record does not match this reservation; the slot was not released.";
        }

        LocalDateTime now = LocalDateTime.now();
        Reservation departedReservation = reservation.copy();
        departedReservation.markDeparted(now);
        try {
            if (!accountRepository.recordVisitorDeparture(departedReservation, activeRecord.getRecordId(), now)) {
                refreshVisitorReservationState(reservation.getRequesterId());
                return "Reservation changed before departure; its current state was refreshed.";
            }
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to record the Visitor departure.", ex);
        }
        reservation.markDeparted(now);
        activeRecord.recordExit(now);
        slot.clearAssignments();
        slot.updateAvailability(true);
        stateVersion++;
        logAdminActivity("VEHICLE_EXIT", "Slot " + slot.getSlotNumber(),
                "Recorded Visitor departure (" + reservation.getPlateNumber() + ") for "
                        + reservation.getRequesterName(),
                "SUCCESS");
        return "OK";
    }

    public synchronized String markPersonnelArrived(String reservationId) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return "Only Administrators can mark a School Personnel member as arrived.";
        reloadPersistedReservationsForAdministrator();
        Reservation reservation = findReservation(reservationId);
        if (reservation == null) return "Reservation not found.";
        if (reservation.getRequesterRole() != UserType.SCHOOL_PERSONNEL) return "Arrival processing is only for School Personnel reservations.";
        if (!"Approved".equalsIgnoreCase(reservation.getStatus())) return "Only an approved School Personnel reservation can be marked arrived.";
        ParkingSlot slot = findStoredSlot(reservation.getSlotNumber());
        if (slot == null) return "The assigned slot is no longer available.";
        if (hasActiveParkingRecordForSlot(slot.getSlotNumber())) {
            return "The assigned slot already has an active parking record.";
        }
        if (hasActiveParkingRecordForUser(reservation.getRequesterId())) {
            return "This account already has an active parking session.";
        }
        if (!isSlotHeldByReservation(slot, reservation) || slot.checkAvailability()) {
            return "The assigned slot is no longer reserved by this reservation.";
        }
        try {
            replaceVehiclesForOwner(reservation.getRequesterId(),
                    accountRepository.findVehiclesForOwner(reservation.getRequesterId()));
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to verify the reserved Personnel vehicle.", ex);
        }
        Vehicle reservedVehicle = findStoredVehicle(reservation.getVehicleId());
        if (reservedVehicle == null || !reservedVehicle.isApprovedAndValid()) {
            return "The reservation's vehicle registration is no longer approved or has expired.";
        }
        String plateNumber = reservedVehicle.getPlateNumber();
        SchoolPersonnel personnel = personnelMap.get(reservation.getRequesterName().toLowerCase(Locale.ROOT));
        String holderId = personnel != null ? personnel.getPersonnelId() : reservation.getRequesterId();

        LocalDateTime now = LocalDateTime.now();
        Reservation arrivedReservation = reservation.copy();
        arrivedReservation.markArrived(now);
        ParkingRecord record = new ParkingRecord(AccountRepository.newId("REC-"),
                reservation.getRequesterId(), holderId, reservation.getVehicleId(),
                reservation.getReservationId(), slot.getSlotNumber(), plateNumber,
                now, null, false, UserType.SCHOOL_PERSONNEL);
        try {
            if (!accountRepository.recordPersonnelArrival(arrivedReservation, record)) {
                refreshVisitorReservationState(reservation.getRequesterId());
                return "Reservation changed before arrival; its current state was refreshed.";
            }
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to record the School Personnel arrival.", ex);
        }
        reservation.markArrived(now);
        parkingState.records.add(record);
        slot.updateAvailability(false);
        if (personnel != null) {
            personnel.clearReservedSlot();
            personnel.setAssignedSlotNumber(slot.getSlotNumber());
        }
        stateVersion++;
        logAdminActivity("VEHICLE_ENTRY", "Slot " + slot.getSlotNumber(),
                "Recorded School Personnel arrival (" + plateNumber + ") for "
                        + reservation.getRequesterName(),
                "SUCCESS");
        return "OK";
    }

    public synchronized String markPersonnelDeparted(String reservationId) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return "Only Administrators can mark a School Personnel member as departed.";
        reloadPersistedReservationsForAdministrator();
        Reservation reservation = findReservation(reservationId);
        if (reservation == null) return "Reservation not found.";
        if (reservation.getRequesterRole() != UserType.SCHOOL_PERSONNEL) return "Departure processing is only for School Personnel reservations.";
        if ("Approved".equalsIgnoreCase(reservation.getStatus())) {
            ParkingSlot approvedSlot = findStoredSlot(reservation.getSlotNumber());
            if (approvedSlot == null || !isSlotHeldByReservation(approvedSlot, reservation)) {
                return "The assigned slot is no longer reserved by this reservation.";
            }
            LocalDateTime releaseTime = LocalDateTime.now();
            Reservation releasedReservation = reservation.copy();
            releasedReservation.markDeparted(releaseTime);
            try {
                if (!accountRepository.releaseReservationWithoutArrival(releasedReservation, releaseTime)) {
                    refreshVisitorReservationState(reservation.getRequesterId());
                    return "Reservation changed before release; its current state was refreshed.";
                }
            } catch (SQLException ex) {
                throw new DatabaseException("Unable to release the School Personnel reservation.", ex);
            }
            reservation.markDeparted(releaseTime);
            approvedSlot.clearAssignments();
            approvedSlot.updateAvailability(true);
            SchoolPersonnel personnel = personnelMap.get(reservation.getRequesterName().toLowerCase(Locale.ROOT));
            if (personnel != null) personnel.clearReservedSlot();
            stateVersion++;
            logAdminActivity("VEHICLE_EXIT", "Slot " + approvedSlot.getSlotNumber(),
                    "Released approved School Personnel reservation for " + reservation.getRequesterName(),
                    "SUCCESS");
            return "OK";
        }
        if (!"Arrived".equalsIgnoreCase(reservation.getStatus())) {
            refreshVisitorReservationState(reservation.getRequesterId());
            return "Only an approved or arrived School Personnel reservation can be marked departed.";
        }
        ParkingSlot slot = findStoredSlot(reservation.getSlotNumber());
        if (!isSlotHeldByReservation(slot, reservation) || slot.checkAvailability()) {
            return "The assigned slot is no longer occupied by this reservation.";
        }
        ParkingRecord activeRecord = findActiveVisitorRecord(reservation);
        if (activeRecord == null || hasOtherActiveParkingRecordForSlot(slot.getSlotNumber(), activeRecord)) {
            return "The active parking record does not match this reservation; the slot was not released.";
        }

        LocalDateTime now = LocalDateTime.now();
        Reservation departedReservation = reservation.copy();
        departedReservation.markDeparted(now);
        try {
            if (!accountRepository.recordPersonnelDeparture(departedReservation, activeRecord.getRecordId(), now)) {
                refreshVisitorReservationState(reservation.getRequesterId());
                return "Reservation changed before departure; its current state was refreshed.";
            }
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to record the School Personnel departure.", ex);
        }
        reservation.markDeparted(now);
        activeRecord.recordExit(now);
        slot.clearAssignments();
        slot.updateAvailability(true);
        SchoolPersonnel personnel = personnelMap.get(reservation.getRequesterName().toLowerCase(Locale.ROOT));
        if (personnel != null) {
            personnel.clearReservedSlot();
            personnel.setAssignedSlotNumber(null);
        }
        stateVersion++;
        logAdminActivity("VEHICLE_EXIT", "Slot " + slot.getSlotNumber(),
                "Recorded School Personnel departure for " + reservation.getRequesterName(),
                "SUCCESS");
        return "OK";
    }

    /** System maintenance operation, called by the dashboard timer and reservation reads. */
    public synchronized int processVisitorNoShows() {
        return processVisitorNoShowsAt(LocalDateTime.now());
    }

    private int processVisitorNoShowsAt(LocalDateTime now) {
        int processed = 0;
        for (Reservation reservation : new ArrayList<>(parkingState.reservations)) {
            if (reservation.getRequesterRole() != UserType.VISITOR
                    || !"Approved".equalsIgnoreCase(reservation.getStatus())) continue;
            LocalDateTime start = parseReservationDateTime(reservation.getStartDateTime());
            if (start == null || now.isBefore(start.plusMinutes(30))) continue;

            ParkingSlot slot = findStoredSlot(reservation.getSlotNumber());
            boolean safeToRelease = isSlotHeldByReservation(slot, reservation)
                    && !slot.checkAvailability()
                    && !hasActiveParkingRecordForSlot(slot.getSlotNumber())
                    && !hasOtherOverlappingActiveReservation(reservation, now);
            Reservation noShowReservation = reservation.copy();
            noShowReservation.markNoShow(now);
            try {
                if (!accountRepository.updateVisitorReservation(noShowReservation, "Approved")) {
                    refreshVisitorReservationState(reservation.getRequesterId());
                    break;
                }
            } catch (SQLException ex) {
                throw new DatabaseException("Unable to record the Visitor no-show.", ex);
            }
            if (safeToRelease) {
                slot.clearAssignments();
                slot.updateAvailability(true);
            }
            reservation.markNoShow(now);
            processed++;
            stateVersion++;
        }
        return processed;
    }

    private boolean isSlotHeldByReservation(ParkingSlot slot, Reservation reservation) {
        if (slot == null || reservation == null
                || !reservation.getReservationId().equals(slot.getAssignedReservationId())) {
            return false;
        }
        if (reservation.getRequesterRole() == UserType.VISITOR) {
            return reservation.getRequesterId().equals(slot.getAssignedVisitorId());
        }
        if (reservation.getRequesterRole() == UserType.SCHOOL_PERSONNEL) {
            return reservation.getRequesterId().equals(slot.getAssignedPersonnelId());
        }
        return false;
    }

    private boolean hasActiveParkingRecordForUser(String userId) {
        if (isBlank(userId)) return false;
        for (ParkingRecord record : parkingState.records) {
            if (record.getExitTime() == null && userId.equals(record.getVisitorId())) return true;
        }
        return false;
    }

    private boolean hasOtherOverlappingActiveReservation(Reservation reservation, LocalDateTime now) {
        LocalDateTime start = parseReservationDateTime(reservation.getStartDateTime());
        LocalDateTime end = parseReservationDateTime(reservation.getEndDateTime());
        if (start == null || end == null) return true;
        for (Reservation other : parkingState.reservations) {
            if (other == reservation || other.getSlotNumber() == null
                    || !other.getSlotNumber().equalsIgnoreCase(reservation.getSlotNumber())
                    || !isActiveReservation(other, now)) continue;
            LocalDateTime otherStart = parseReservationDateTime(other.getStartDateTime());
            LocalDateTime otherEnd = parseReservationDateTime(other.getEndDateTime());
            if (otherStart != null && otherEnd != null && windowsOverlap(start, end, otherStart, otherEnd)) return true;
        }
        return false;
    }

    private boolean hasActiveParkingRecordForSlot(String slotNumber) {
        for (ParkingRecord record : parkingState.records) {
            if (record.getSlotNumber().equalsIgnoreCase(slotNumber) && record.getExitTime() == null) return true;
        }
        return false;
    }

    private boolean hasOtherActiveParkingRecordForSlot(String slotNumber, ParkingRecord exceptRecord) {
        for (ParkingRecord record : parkingState.records) {
            if (record != exceptRecord && record.getSlotNumber().equalsIgnoreCase(slotNumber)
                    && record.getExitTime() == null) return true;
        }
        return false;
    }

    private ParkingRecord findActiveVisitorRecord(Reservation reservation) {
        for (int i = parkingState.records.size() - 1; i >= 0; i--) {
            ParkingRecord record = parkingState.records.get(i);
            if (record.getSlotNumber().equalsIgnoreCase(reservation.getSlotNumber())
                    && reservation.getRequesterId().equals(record.getVisitorId())
                    && reservation.getReservationId().equals(record.getReservationId())
                    && record.getExitTime() == null) return record;
        }
        return null;
    }

    public synchronized String releaseSlot(String slotNumber) {
        if (currentUser == null) return "Not logged in.";
        UserType role = currentUser.getUserType();
        if (role == UserType.VISITOR) {
            return "Visitors are not allowed to release slots.";
        }

        ParkingSlot slot = findStoredSlot(slotNumber);
        if (!canAccessZone(slot) && role != UserType.PARKING_ADMINISTRATOR) return "Slot not found.";
        if (slot == null) return "Slot not found.";

        if (slot.getAssignedVisitorId() != null) {
            return "Visitor reservations must be completed with the Administrator's departure action.";
        }

        boolean isAdmin = role == UserType.PARKING_ADMINISTRATOR;
        if (!isAdmin && !isHolder(slot, currentUser.getUserId())) {
            return "You can only release your own slot.";
        }

        LocalDateTime now = LocalDateTime.now();
        ParkingRecord activeRecord = findActiveParkingRecordForRelease(slot, isAdmin);
        String holderId = holderIdOf(slot);
        List<Reservation> endedPersonnelReservations = holderId == null
                ? Collections.emptyList() : personnelReservationsToEnd(slot, holderId, now);
        if (!endedPersonnelReservations.isEmpty()) {
            String requesterId = endedPersonnelReservations.get(0).getRequesterId();
            try {
                accountRepository.releasePersonnelReservation(
                        activeRecord == null ? null : activeRecord.getRecordId(),
                        slot.getSlotNumber(), requesterId, now, endedPersonnelReservations);
            } catch (SQLException ex) {
                throw new DatabaseException("Unable to finish the School Personnel reservation.", ex);
            }
            for (Reservation ended : endedPersonnelReservations) {
                Reservation stored = findReservation(ended.getReservationId());
                if (stored != null) {
                    if ("Completed".equalsIgnoreCase(ended.getStatus())) stored.complete();
                    else stored.cancel();
                }
            }
        } else {
            if (activeRecord != null) {
                try {
                    accountRepository.recordParkingExit(activeRecord.getRecordId(), slot.getSlotNumber(),
                            activeRecord.getVisitorId(), now);
                } catch (SQLException ex) {
                    throw new DatabaseException("Unable to record the parking exit.", ex);
                }
            }
            if (holderId != null) {
                endApprovedReservations(slot, holderId, now);
            }
        }

        if (slot.getAssignedStudentId() != null) {
            Student st = findStudentById(slot.getAssignedStudentId());
            if (st != null) st.clearAssignedSlot();
        }
        for (SchoolPersonnel sp : personnelMap.values()) {
            if (slot.getSlotNumber().equalsIgnoreCase(sp.viewAssignedSlot())) {
                sp.setAssignedSlotNumber(null);
            }
            if (slot.getSlotNumber().equalsIgnoreCase(sp.viewReservedSlot())) {
                sp.clearReservedSlot();
            }
        }

        slot.clearAssignments();
        slot.updateAvailability(true);

        if (activeRecord != null) activeRecord.recordExit(now);
        stateVersion++;
        if (isAdmin) {
            String plateDetail = activeRecord != null && activeRecord.getPlateNumberSnapshot() != null
                    ? " (" + activeRecord.getPlateNumberSnapshot() + ")" : "";
            logAdminActivity("VEHICLE_EXIT", "Slot " + slot.getSlotNumber(),
                    "Administrator recorded exit / released slot " + slot.getSlotNumber() + plateDetail,
                    "SUCCESS");
        }
        return "OK";
    }

    private ParkingRecord findActiveParkingRecordForRelease(ParkingSlot slot, boolean isAdmin) {
        for (int i = parkingState.records.size() - 1; i >= 0; i--) {
            ParkingRecord record = parkingState.records.get(i);
            if (!record.getSlotNumber().equalsIgnoreCase(slot.getSlotNumber())
                    || record.getExitTime() != null) continue;
            if (isAdmin || currentUser.getUserId().equals(record.getVisitorId())) return record;
        }
        return null;
    }

    private List<Reservation> personnelReservationsToEnd(ParkingSlot slot, String requesterId,
                                                         LocalDateTime now) {
        List<Reservation> ended = new ArrayList<>();
        for (Reservation reservation : parkingState.reservations) {
            if (reservation.getRequesterRole() != UserType.SCHOOL_PERSONNEL
                    || !"Approved".equalsIgnoreCase(reservation.getStatus())
                    || reservation.getSlotNumber() == null
                    || !reservation.getSlotNumber().equalsIgnoreCase(slot.getSlotNumber())
                    || !requesterId.equals(reservation.getRequesterId())) continue;

            Reservation endedReservation = reservation.copy();
            LocalDateTime start = parseReservationDateTime(reservation.getStartDateTime());
            if (start != null && !start.isAfter(now)) endedReservation.complete();
            else endedReservation.cancel();
            ended.add(endedReservation);
        }
        return ended;
    }

    private String holderIdOf(ParkingSlot slot) {
        if (slot.getAssignedVisitorId() != null) return slot.getAssignedVisitorId();
        if (slot.getAssignedPersonnelId() != null) return slot.getAssignedPersonnelId();
        return slot.getAssignedStudentId();
    }

    private void endApprovedReservations(ParkingSlot slot, String holderId, LocalDateTime now) {
        for (Reservation r : new ArrayList<>(parkingState.reservations)) {
            if (r.getRequesterRole() == UserType.VISITOR) continue;
            if (!"Approved".equalsIgnoreCase(r.getStatus())) continue;
            if (!r.getSlotNumber().equalsIgnoreCase(slot.getSlotNumber())) continue;
            if (!holderId.equals(r.getRequesterId())) continue;

            LocalDateTime start = parseReservationDateTime(r.getStartDateTime());
            if (start != null && !start.isAfter(now)) r.complete();
            else r.cancel();
        }
    }

    private boolean isHolder(ParkingSlot slot, String userId) {
        if (userId == null) return false;
        if (userId.equals(slot.getAssignedStudentId()) || userId.equals(slot.getAssignedPersonnelId())
                || userId.equals(slot.getAssignedVisitorId())) return true;
        if (currentUser != null && userId.equals(currentUser.getUserId())) {
            if (currentUser.getUserType() == UserType.STUDENT)
                return currentUser.getStudentId().equals(slot.getAssignedStudentId());
            if (currentUser.getUserType() == UserType.SCHOOL_PERSONNEL)
                return currentUser.getPersonnelId().equals(slot.getAssignedPersonnelId());
        }
        return false;
    }

    private Student findStudentById(String studentId) {
        for (Student st : students.values()) {
            if (st.getStudentId().equals(studentId)) return st;
        }
        return null;
    }

    private SchoolPersonnel findPersonnelById(String personnelId) {
        for (SchoolPersonnel sp : personnelMap.values()) {
            if (sp.getPersonnelId().equals(personnelId)) return sp;
        }
        return null;
    }

    private Visitor findVisitorById(String visitorId) {
            for (Visitor v : visitors.values()) {
            if (v.getVisitorId().equals(visitorId)) return v;
        }
        return null;
    }

    public synchronized String getSlotHolderDisplay(ParkingSlot slot) {
        if (slot == null || !canAccessZone(slot)) return "-";
        if (slot.getAssignedStudentId() != null) {
            Student st = findStudentById(slot.getAssignedStudentId());
            String name = st != null ? st.getName() : cachedName("student:" + slot.getAssignedStudentId(),
                    () -> accountRepository.findStudentFullNameByNumber(slot.getAssignedStudentId()));
            return name + " (" + slot.getAssignedStudentId() + ") - Student";
        }
        if (slot.getAssignedPersonnelId() != null) {
            SchoolPersonnel sp = findPersonnelById(slot.getAssignedPersonnelId());
            String name = sp != null ? sp.getName() : cachedName("personnel:" + slot.getAssignedPersonnelId(),
                    () -> accountRepository.findPersonnelFullNameByNumber(slot.getAssignedPersonnelId()));
            return name + " (" + slot.getAssignedPersonnelId() + ") - School Personnel";
        }
        if (slot.getAssignedVisitorId() != null) {
            Visitor v = findVisitorById(slot.getAssignedVisitorId());
            String name = v != null ? v.getName() : cachedName("visitor:" + slot.getAssignedVisitorId(),
                    () -> accountRepository.findFullNameByUserId(slot.getAssignedVisitorId()));
            return name + " (" + slot.getAssignedVisitorId() + ") - Visitor";
        }
        return "-";
    }

    private String cachedName(String key, java.util.concurrent.Callable<String> resolver) {
        String cached = resolvedNameCache.get(key);
        if (cached != null) return cached;
        try {
            String name = resolver.call();
            if (name == null || name.isBlank()) return "Unknown";
            resolvedNameCache.put(key, name);
            return name;
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to resolve a stored name.", ex);
        } catch (Exception ex) {
            throw new DatabaseException("Unable to resolve a stored name.", ex);
        }
    }

    public synchronized String addSlot(String slotNumber, String slotType, String zoneType) {
        if (currentUser == null || currentUser.getUserType() != UserType.PARKING_ADMINISTRATOR) {
            return "Only Parking Administrators can add slots.";
        }
        if (isBlank(slotNumber)) {
            return "Slot number cannot be empty.";
        }
        if (isBlank(slotType)) {
            return "Slot type cannot be empty.";
        }
        if (isBlank(zoneType)) {
            return "Zone type cannot be empty.";
        }
        String normalizedZone = normalizeZoneType(zoneType);
        if (normalizedZone == null) {
            return "Invalid zone type. Allowed zones: Student, School Personnel, Visitor.";
        }
        String normalizedSlotNumber = slotNumber.trim().toUpperCase(Locale.ROOT);
        String namingError = slotNameValidationError(normalizedSlotNumber, normalizedZone);
        if (namingError != null) return namingError;
        String normalizedSlotType = slotType.trim();
        if (normalizedSlotType.length() > 50) return "Slot type cannot exceed 50 characters.";
        if (findStoredSlot(normalizedSlotNumber) != null) {
            return "Slot " + normalizedSlotNumber + " already exists.";
        }
        ParkingSlot slot = new ParkingSlot(normalizedSlotNumber, normalizedSlotType, normalizedZone, true);
        try {
            accountRepository.createParkingSlot(slot, currentUser.getUserId());
        } catch (AccountRepository.SlotManagementException ex) {
            return ex.getMessage();
        } catch (java.sql.SQLException ex) {
            DatabaseException databaseError = new DatabaseException("Unable to add the parking slot.", ex);
            if (databaseError.isDuplicateKey()) return "Slot " + normalizedSlotNumber + " already exists.";
            throw databaseError;
        }
        parkingState.slots.add(slot);
        stateVersion++;
        return "OK";
    }

    public synchronized String updateSlot(String slotNumber, String slotType, String zoneType) {
        if (currentUser == null || currentUser.getUserType() != UserType.PARKING_ADMINISTRATOR) return "Only Parking Administrators can edit slots.";
        ParkingSlot slot = findStoredSlot(slotNumber);
        if (slot == null) return "Slot not found.";
        if (isSlotProtected(slot)) return "This slot is occupied, assigned, or involved in an active reservation and cannot be edited.";
        if (isBlank(slotType)) return "Slot type cannot be empty.";
        String normalizedSlotType = slotType.trim();
        if (normalizedSlotType.length() > 50) return "Slot type cannot exceed 50 characters.";
        String normalizedZone = normalizeZoneType(zoneType);
        if (normalizedZone == null) return "Choose Student, School Personnel, or Visitor for the zone.";
        if (!normalizedZone.equalsIgnoreCase(slot.getZoneType())
                && slotNameValidationError(slot.getSlotNumber(), normalizedZone) != null) {
            return "Changing the zone would make the existing slot name inconsistent. Existing slots are not renamed automatically; add a correctly named slot for the new zone.";
        }
        try {
            accountRepository.updateParkingSlot(slot.getSlotNumber(), normalizedSlotType,
                    normalizedZone, currentUser.getUserId());
        } catch (AccountRepository.SlotManagementException ex) {
            return ex.getMessage();
        } catch (java.sql.SQLException ex) {
            throw new DatabaseException("Unable to update the parking slot.", ex);
        }
        slot.setSlotType(normalizedSlotType);
        slot.setZoneType(normalizedZone);
        stateVersion++;
        return "OK";
    }

    public synchronized String deleteSlot(String slotNumber) {
        if (currentUser == null || currentUser.getUserType() != UserType.PARKING_ADMINISTRATOR) return "Only Parking Administrators can delete slots.";
        ParkingSlot slot = findStoredSlot(slotNumber);
        if (slot == null) return "Slot not found.";
        if (isSlotProtected(slot)) return "This slot is occupied, assigned, or involved in an active reservation and cannot be deleted.";
        try {
            accountRepository.deleteParkingSlot(slot.getSlotNumber(), currentUser.getUserId());
        } catch (AccountRepository.SlotManagementException ex) {
            return ex.getMessage();
        } catch (java.sql.SQLException ex) {
            throw new DatabaseException("Unable to delete the parking slot.", ex);
        }
        parkingState.slots.remove(slot);
        stateVersion++;
        return "OK";
    }

    private boolean isSlotProtected(ParkingSlot slot) {
        if (slot == null) return true;
        if (!slot.checkAvailability() || slot.getAssignedStudentId() != null
                || slot.getAssignedPersonnelId() != null || slot.getAssignedVisitorId() != null
                || slot.getAssignedReservationId() != null
                || hasActiveParkingRecordForSlot(slot.getSlotNumber())) return true;
        LocalDateTime now = LocalDateTime.now();
        for (Reservation reservation : parkingState.reservations) {
            if (reservation.getSlotNumber() != null
                    && reservation.getSlotNumber().equalsIgnoreCase(slot.getSlotNumber())
                    && isActiveReservation(reservation, now)) return true;
        }
        return false;
    }

    private String slotNameValidationError(String slotNumber, String zoneType) {
        if (isBlank(slotNumber)) return "Slot name cannot be empty.";
        if (!slotNumber.equals(slotNumber.trim())
                || !slotNumber.equals(slotNumber.toUpperCase(Locale.ROOT))) {
            return "Use the uppercase slot-name format with no extra spaces (for example, S-01).";
        }
        String normalizedZone = normalizeZoneType(zoneType);
        if (normalizedZone == null) return "Choose Student, School Personnel, or Visitor for the zone.";
        String prefix = "Student".equals(normalizedZone) ? "S"
                : "School Personnel".equals(normalizedZone) ? "P" : "V";
        if (!slotNumber.matches(prefix + "-(0[1-9]|[1-9][0-9])")) {
            return "Use the correct zone prefix and a two-digit number: " + prefix + "-01, " + prefix + "-02, and so on.";
        }
        return null;
    }

    private String normalizeZoneType(String zoneType) {
        if (zoneType == null) return null;
        String trimmed = zoneType.trim();
        if ("Student".equalsIgnoreCase(trimmed)) return "Student";
        if ("School Personnel".equalsIgnoreCase(trimmed)) return "School Personnel";
        if ("Visitor".equalsIgnoreCase(trimmed)) return "Visitor";
        return null;
    }

    private static final int ADDITIONAL_VEHICLE_FEE = 1500;
    private static final int EXPIRED_RENEWAL_FEE = 1000;
    private static final int MAX_RECEIPT_BYTES = 10 * 1024 * 1024;

    /** Returns the current account's new-registration fee; -1 when the role cannot register vehicles. */
    public int getVehicleRegistrationFee() {
        if (!isVehicleOwnerRole()) return -1;
        int count = 0;
        for (Vehicle vehicle : vehicles) if (currentUser.getUserId().equals(vehicle.getOwnerId())) count++;
        return count == 0 ? 0 : ADDITIONAL_VEHICLE_FEE;
    }

    public int getVehicleRegistrationFee(String plateNumber) {
        if (!isVehicleOwnerRole()) return -1;
        if (!isBlank(plateNumber)) {
            for (Vehicle vehicle : vehicles) {
                if (currentUser.getUserId().equals(vehicle.getOwnerId())
                        && vehicle.getPlateNumber().equalsIgnoreCase(plateNumber.trim())
                        && "REJECTED".equalsIgnoreCase(vehicle.getRegistrationStatus())) {
                    VehicleApplication previous = latestApplicationForVehicle(vehicle.getVehicleId());
                    if (previous != null && "REGISTRATION".equals(previous.getApplicationType())) return previous.getFeeAmount();
                }
            }
        }
        return getVehicleRegistrationFee();
    }

    /** Returns the renewal fee for a vehicle owned by the signed-in user; -1 when unavailable. */
    public int getVehicleRenewalFee(String vehicleId) {
        Vehicle vehicle = findOwnedVehicle(vehicleId);
        if (vehicle == null || !("APPROVED".equalsIgnoreCase(vehicle.getRegistrationStatus())
                || "EXPIRED".equalsIgnoreCase(vehicle.getRegistrationStatus()))) return -1;
        return vehicle.isExpired() ? EXPIRED_RENEWAL_FEE : 0;
    }

    public String submitVehicleRegistration(String fullName, String identificationNumber,
                                            String programOrDepartment, String vehicleType, String plateNumber) {
        if (!isVehicleOwnerRole()) return currentUser == null ? "Not logged in." : "Only Students and School Personnel can register vehicles.";
        if (isBlank(fullName) || isBlank(identificationNumber) || isBlank(programOrDepartment)
                || isBlank(vehicleType) || isBlank(plateNumber)) {
            return "Complete the owner, identification, program/department, vehicle type, and plate fields.";
        }
        String normalizedPlate = plateNumber.trim().toUpperCase();
        Vehicle existingOwned = null;
        for (Vehicle existing : vehicles) {
            if (!existing.getPlateNumber().equalsIgnoreCase(normalizedPlate)) continue;
            if (!currentUser.getUserId().equals(existing.getOwnerId())) return "That plate number is already registered.";
            if (!"REJECTED".equalsIgnoreCase(existing.getRegistrationStatus())) {
                return "This plate is already registered. Choose the vehicle and submit a renewal if needed.";
            }
            existingOwned = existing;
        }

        int fee = getVehicleRegistrationFee();
        if (existingOwned != null) {
            VehicleApplication previous = latestApplicationForVehicle(existingOwned.getVehicleId());
            if (previous != null && "REGISTRATION".equals(previous.getApplicationType())) fee = previous.getFeeAmount();
        }
        String vehicleId = existingOwned == null ? AccountRepository.newId("VEH-") : existingOwned.getVehicleId();
        String applicationId = AccountRepository.newId("VAPP-");
        String persistenceResult;
        try {
            persistenceResult = accountRepository.createVehicleRegistration(vehicleId, applicationId,
                    currentUser.getUserId(), existingOwned != null, currentUser.getUserType().getLabel(),
                    fullName.trim(), identificationNumber.trim(), programOrDepartment.trim(),
                    vehicleType.trim(), normalizedPlate, fee);
        } catch (SQLException ex) {
            return "Unable to save vehicle registration. Database error: " + ex.getMessage();
        }
        if (!"OK".equals(persistenceResult)) return vehiclePersistenceMessage(persistenceResult);

        Vehicle vehicle = existingOwned;
        if (vehicle == null) {
            vehicle = new Vehicle(vehicleId, normalizedPlate, vehicleType.trim(),
                    currentUser.getUserType().getLabel(), currentUser.getUserId(), null,
                    "PENDING", null, "", fee == 0 ? "NOT_REQUIRED" : "NOT_SUBMITTED");
            vehicles.add(vehicle);
        } else {
            vehicle.setVehicleType(vehicleType.trim());
            vehicle.setRegistrationStatus("PENDING");
            vehicle.setApprovalDate(null);
            vehicle.setExpirationDate(null);
            vehicle.setRejectionReason("");
            vehicle.setPaymentStatus(fee == 0 ? "NOT_REQUIRED" : "NOT_SUBMITTED");
        }
        vehicleApplications.add(new VehicleApplication(applicationId, vehicleId,
                currentUser.getUserId(), "REGISTRATION", fullName.trim(), identificationNumber.trim(),
                programOrDepartment.trim(), vehicleType.trim(), normalizedPlate, fee));
        return "OK";
    }

    /** Legacy signature retained for source compatibility. New submissions must provide all required registration details. */
    public String registerVehicle(String plateNumber, String vehicleType, String stickerCategory, String ownerId, LocalDate expirationDate) {
        if (currentUser == null) return "Not logged in.";
        if (currentUser.getUserType() == UserType.VISITOR) return "Visitors provide vehicle details when requesting a reservation.";
        return "Use the vehicle registration form and complete the required owner and identification fields.";
    }

    public String submitVehicleRenewal(String vehicleId, String fullName, String identificationNumber,
                                       String programOrDepartment, String vehicleType, String plateNumber) {
        if (!isVehicleOwnerRole()) return currentUser == null ? "Not logged in." : "Only Students and School Personnel can renew vehicles.";
        Vehicle vehicle = findOwnedVehicle(vehicleId);
        if (vehicle == null) return "Vehicle not found or it does not belong to your account.";
        String currentStatus = vehicle.getRegistrationStatus();
        if (!"APPROVED".equalsIgnoreCase(currentStatus) && !"EXPIRED".equalsIgnoreCase(currentStatus)) {
            return "Only an approved or expired vehicle can be renewed.";
        }
        if (isBlank(fullName) || isBlank(identificationNumber) || isBlank(programOrDepartment)
                || isBlank(vehicleType) || isBlank(plateNumber)) {
            return "Complete all required renewal form fields.";
        }
        for (VehicleApplication existing : vehicleApplications) {
            if (existing.getVehicleId().equals(vehicleId)
                    && "RENEWAL".equals(existing.getApplicationType())
                    && "PENDING".equalsIgnoreCase(existing.getStatus())) {
                return "A renewal for this vehicle is already awaiting review.";
            }
        }
        String normalizedPlate = plateNumber.trim().toUpperCase();
        for (Vehicle other : vehicles) {
            if (!other.getVehicleId().equals(vehicleId) && other.getPlateNumber().equalsIgnoreCase(normalizedPlate)) {
                return "That plate number is already registered.";
            }
        }
        int fee = vehicle.isExpired() ? EXPIRED_RENEWAL_FEE : 0;
        String applicationId = AccountRepository.newId("VAPP-");
        String persistenceResult;
        try {
            persistenceResult = accountRepository.createVehicleRenewal(applicationId, vehicleId,
                    currentUser.getUserId(), fullName.trim(), identificationNumber.trim(),
                    programOrDepartment.trim(), vehicleType.trim(), normalizedPlate, fee);
        } catch (SQLException ex) {
            return "Unable to save the vehicle renewal. Database error: " + ex.getMessage();
        }
        if (!"OK".equals(persistenceResult)) return vehiclePersistenceMessage(persistenceResult);
        vehicleApplications.add(new VehicleApplication(applicationId, vehicleId,
                currentUser.getUserId(), "RENEWAL", fullName.trim(), identificationNumber.trim(),
                programOrDepartment.trim(), vehicleType.trim(), normalizedPlate, fee));
        return "OK";
    }

    private boolean isVehicleOwnerRole() {
        return currentUser != null && (currentUser.getUserType() == UserType.STUDENT
                || currentUser.getUserType() == UserType.SCHOOL_PERSONNEL);
    }

    private Vehicle findOwnedVehicle(String vehicleId) {
        if (!isVehicleOwnerRole() || isBlank(vehicleId)) return null;
        for (Vehicle vehicle : vehicles) {
            if (vehicle.getVehicleId().equalsIgnoreCase(vehicleId)
                    && currentUser.getUserId().equals(vehicle.getOwnerId())) return vehicle;
        }
        return null;
    }

    private Vehicle findStoredVehicle(String vehicleId) {
        if (isBlank(vehicleId)) return null;
        for (Vehicle vehicle : vehicles) if (vehicle.getVehicleId().equalsIgnoreCase(vehicleId)) return vehicle;
        return null;
    }

    private VehicleApplication findStoredApplication(String applicationId) {
        if (isBlank(applicationId)) return null;
        for (VehicleApplication application : vehicleApplications) {
            if (application.getApplicationId().equalsIgnoreCase(applicationId)) return application;
        }
        return null;
    }

    private VehicleApplication latestApplicationForVehicle(String vehicleId) {
        VehicleApplication latest = null;
        for (VehicleApplication application : vehicleApplications) {
            if (!application.getVehicleId().equals(vehicleId)) continue;
            if (latest == null || application.getSubmittedAt().isAfter(latest.getSubmittedAt())) latest = application;
        }
        return latest;
    }

    private String vehiclePersistenceMessage(String status) {
        return switch (status) {
            case "ACCOUNT_UNAVAILABLE" -> "The approved Student or School Personnel account could not be verified.";
            case "VEHICLE_NOT_FOUND" -> "Vehicle record not found.";
            case "VEHICLE_NOT_REJECTED" -> "Only a rejected vehicle registration can be resubmitted.";
            case "VEHICLE_NOT_RENEWABLE" -> "Only an approved or expired vehicle can be renewed.";
            case "VEHICLE_NOT_PENDING" -> "Vehicle registration is no longer pending.";
            case "APPLICATION_NOT_FOUND" -> "Application not found.";
            case "APPLICATION_NOT_PENDING" -> "This application is no longer pending.";
            case "APPLICATION_NOT_SUPPORTED" -> "This application type cannot be reviewed here.";
            case "APPLICATION_PENDING" -> "An application for this vehicle is already awaiting review.";
            case "PAYMENT_NOT_REQUIRED" -> "This application does not require payment.";
            case "PAYMENT_ALREADY_SUBMITTED" -> "Payment is already awaiting verification or has been verified.";
            case "PAYMENT_NOT_PENDING" -> "No payment is awaiting verification.";
            case "PAYMENT_NOT_VERIFIED" -> "Verify the required payment before approving this application.";
            case "DUPLICATE_PLATE" -> "That plate number is already registered.";
            case "FEE_CHANGED" -> "The fee changed because the vehicle status was updated. Refresh and try again.";
            case "REMINDER_ALREADY_SENT" -> "A reminder was already sent today.";
            // cspell:ignore REMINDABLE
            case "VEHICLE_NOT_REMINDABLE" -> "Only an approved, unexpired vehicle within seven days of expiration can receive a reminder.";
            case "VEHICLE_HAS_HISTORY" -> "This vehicle has application or parking history and cannot be physically deleted.";
            case "VEHICLE_NOT_EDITABLE" -> "Pending, rejected, or expired vehicle details must be handled through registration or renewal.";
            default -> "The vehicle operation could not be completed (database status: " + status + ").";
        };
    }

    private boolean canManageApplication(VehicleApplication application) {
        return application != null && currentUser != null
                && (currentUser.getUserType() == UserType.PARKING_ADMINISTRATOR
                || currentUser.getUserId().equals(application.getOwnerId()));
    }

    public List<VehicleApplication> getVehicleApplications() {
        if (currentUser == null || currentUser.getUserType() == UserType.VISITOR) return Collections.emptyList();
        try {
            List<VehicleApplication> persisted = currentUser.getUserType() == UserType.PARKING_ADMINISTRATOR
                    ? accountRepository.findAllApplications()
                    : accountRepository.findApplicationsForOwner(currentUser.getUserId());
            if (currentUser.getUserType() == UserType.PARKING_ADMINISTRATOR) {
                vehicleApplications.clear();
                vehicleApplications.addAll(persisted);
            } else {
                replaceApplicationsForOwner(currentUser.getUserId(), persisted);
            }
            List<VehicleApplication> visible = new ArrayList<>();
            for (VehicleApplication application : persisted) visible.add(application.copy());
            return Collections.unmodifiableList(visible);
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to load vehicle applications.", ex);
        }
    }

    public VehicleApplication getLatestVehicleApplication(String vehicleId) {
        Vehicle vehicle = findStoredVehicle(vehicleId);
        if (vehicle == null || currentUser == null
                || (currentUser.getUserType() != UserType.PARKING_ADMINISTRATOR
                && !currentUser.getUserId().equals(vehicle.getOwnerId()))) return null;
        VehicleApplication latest = latestApplicationForVehicle(vehicleId);
        return latest == null ? null : latest.copy();
    }

    public String submitVehiclePayment(String applicationId, String paymentMethod,
                                       String referenceNumber, byte[] receiptImage) {
        VehicleApplication application = findStoredApplication(applicationId);
        if (!canManageApplication(application) || currentUser.getUserType() == UserType.PARKING_ADMINISTRATOR) {
            return "Application not found or you do not have permission to submit payment.";
        }
        if (!"PENDING".equalsIgnoreCase(application.getStatus())) return "This application is no longer pending.";
        if (application.getFeeAmount() <= 0) return "This application does not require payment.";
        if (!"NOT_SUBMITTED".equalsIgnoreCase(application.getPaymentStatus())
                && !"REJECTED".equalsIgnoreCase(application.getPaymentStatus())) {
            return "Payment is already awaiting verification or has been verified.";
        }
        if (!List.of("GCash", "Maya", "Bank Transfer", "Cash/Cashier").contains(paymentMethod)) {
            return "Choose GCash, Maya, Bank Transfer, or Cash/Cashier.";
        }
        if (isBlank(referenceNumber)) return "Enter the transaction reference number or OR number.";
        if (receiptImage == null || receiptImage.length == 0) return "A receipt image is required.";
        if (receiptImage.length > MAX_RECEIPT_BYTES) return "The receipt image must be 10 MB or smaller.";
        try {
            if (ImageIO.read(new ByteArrayInputStream(receiptImage)) == null) return "Choose a valid PNG or JPEG receipt image.";
        } catch (IOException ex) {
            return "The receipt image could not be read. Choose another image.";
        }
        try {
            String result = accountRepository.submitVehiclePayment(applicationId, currentUser.getUserId(),
                    paymentMethod, referenceNumber.trim(), receiptImage);
            if (!"OK".equals(result)) return vehiclePersistenceMessage(result);
        } catch (SQLException ex) {
            return "Unable to save the payment proof. Database error: " + ex.getMessage();
        }
        application.setPayment(paymentMethod, referenceNumber.trim(), receiptImage);
        Vehicle vehicle = findStoredVehicle(application.getVehicleId());
        if (vehicle != null) vehicle.setPaymentStatus("PENDING_VERIFICATION");
        return "OK";
    }

    public String verifyVehiclePayment(String applicationId) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return "Only Parking Administrators can verify payments.";
        VehicleApplication application = findStoredApplication(applicationId);
        if (application == null) return "Application not found.";
        if (!"PENDING".equalsIgnoreCase(application.getStatus())) return "This application is no longer pending.";
        if (!"PENDING_VERIFICATION".equalsIgnoreCase(application.getPaymentStatus())) return "No payment is awaiting verification.";
        String result;
        try {
            result = accountRepository.reviewVehiclePayment(applicationId, currentUser.getUserId(), true, "");
        } catch (SQLException ex) {
            return "Unable to verify the payment. Database error: " + ex.getMessage();
        }
        if (!"OK".equals(result)) return vehiclePersistenceMessage(result);
        application.setPaymentStatus("VERIFIED");
        Vehicle vehicle = findStoredVehicle(application.getVehicleId());
        if (vehicle != null) vehicle.setPaymentStatus("VERIFIED");
        return "OK";
    }

    public String rejectVehiclePayment(String applicationId, String reason) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return "Only Parking Administrators can reject payments.";
        VehicleApplication application = findStoredApplication(applicationId);
        if (application == null) return "Application not found.";
        if (!"PENDING_VERIFICATION".equalsIgnoreCase(application.getPaymentStatus())) return "No payment is awaiting verification.";
        if (isBlank(reason)) return "Enter a reason so the owner can correct and resubmit the payment.";
        String result;
        try {
            result = accountRepository.reviewVehiclePayment(applicationId, currentUser.getUserId(),
                    false, reason.trim());
        } catch (SQLException ex) {
            return "Unable to reject the payment. Database error: " + ex.getMessage();
        }
        if (!"OK".equals(result)) return vehiclePersistenceMessage(result);
        application.setPaymentStatus("REJECTED");
        application.setPaymentRejectionReason(reason.trim());
        Vehicle vehicle = findStoredVehicle(application.getVehicleId());
        if (vehicle != null) vehicle.setPaymentStatus("REJECTED");
        return "OK";
    }

    public byte[] getVehiclePaymentProof(String applicationId) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return null;
        VehicleApplication application = findStoredApplication(applicationId);
        return application == null ? null : application.getReceiptImage();
    }

    public String approveVehicleApplication(String applicationId) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return "Only Parking Administrators can approve vehicle applications.";
        VehicleApplication application = findStoredApplication(applicationId);
        if (application == null) return "Application not found.";
        if (isInitialRegistration(application)) {
            return "Approve the account and initial vehicle together from Registered Users.";
        }
        if (!"PENDING".equalsIgnoreCase(application.getStatus())) return "This application is already " + application.getStatus() + ".";
        if (application.getFeeAmount() > 0 && !"VERIFIED".equalsIgnoreCase(application.getPaymentStatus())) {
            return "Verify the required payment before approving this application.";
        }
        Vehicle vehicle = findStoredVehicle(application.getVehicleId());
        if (vehicle == null) return "Vehicle record not found.";
        if ("REGISTRATION".equals(application.getApplicationType())
                && !"PENDING".equalsIgnoreCase(vehicle.getRegistrationStatus())) return "Vehicle registration is not pending.";
        if ("RENEWAL".equals(application.getApplicationType())
                && !"APPROVED".equalsIgnoreCase(vehicle.getRegistrationStatus())
                && !"EXPIRED".equalsIgnoreCase(vehicle.getRegistrationStatus())) return "Only an approved or expired vehicle can be renewed.";

        LocalDate approvalDate = LocalDate.now();
        String result;
        try {
            result = accountRepository.reviewVehicleApplication(applicationId, currentUser.getUserId(),
                    true, "", approvalDate);
        } catch (SQLException ex) {
            return "Unable to approve the vehicle application. Database error: " + ex.getMessage();
        }
        if (!"OK".equals(result)) return vehiclePersistenceMessage(result);
        vehicle.setPlateNumber(application.getPlateNumber());
        vehicle.setVehicleType(application.getVehicleType());
        vehicle.setRegistrationStatus("APPROVED");
        vehicle.setApprovalDate(approvalDate);
        vehicle.setExpirationDate(approvalDate.plusMonths(5));
        vehicle.setRejectionReason("");
        vehicle.setPaymentStatus(application.getFeeAmount() == 0 ? "NOT_REQUIRED" : "VERIFIED");
        application.setStatus("APPROVED");
        vehicleReminders.removeIf(reminder -> reminder.getVehicleId().equals(vehicle.getVehicleId()));
        logAdminActivity("APPROVE_VEHICLE", "Vehicle " + vehicle.getPlateNumber(),
                "Approved " + application.getApplicationType().toLowerCase(Locale.ROOT)
                        + " for " + application.getApplicantName(),
                "SUCCESS");
        return "OK";
    }

    public String rejectVehicleApplication(String applicationId, String reason) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return "Only Parking Administrators can reject vehicle applications.";
        VehicleApplication application = findStoredApplication(applicationId);
        if (application == null) return "Application not found.";
        if (isInitialRegistration(application)) {
            return "Reject the account and initial vehicle together from Registered Users.";
        }
        if (!"PENDING".equalsIgnoreCase(application.getStatus())) return "This application is already " + application.getStatus() + ".";
        if (isBlank(reason)) return "A rejection reason is required.";
        String result;
        try {
            result = accountRepository.reviewVehicleApplication(applicationId, currentUser.getUserId(),
                    false, reason.trim(), LocalDate.now());
        } catch (SQLException ex) {
            return "Unable to reject the vehicle application. Database error: " + ex.getMessage();
        }
        if (!"OK".equals(result)) return vehiclePersistenceMessage(result);
        application.setStatus("REJECTED");
        application.setRejectionReason(reason.trim());
        if ("REGISTRATION".equals(application.getApplicationType())) {
            Vehicle vehicle = findStoredVehicle(application.getVehicleId());
            if (vehicle != null) {
                vehicle.setRegistrationStatus("REJECTED");
                vehicle.setRejectionReason(reason.trim());
            }
        }
        logAdminActivity("REJECT_VEHICLE", "Vehicle " + application.getPlateNumber(),
                "Rejected " + application.getApplicationType().toLowerCase(Locale.ROOT)
                        + " for " + application.getApplicantName() + ": " + reason.trim(),
                "SUCCESS");
        return "OK";
    }

    public String remindVehicleExpiry(String vehicleId) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return "Only Parking Administrators can send expiration reminders.";
        Vehicle vehicle = findStoredVehicle(vehicleId);
        if (vehicle == null || !vehicle.isApprovedAndValid()) return "Only an approved, unexpired vehicle can receive an expiration reminder.";
        long daysUntilExpiry = java.time.temporal.ChronoUnit.DAYS.between(LocalDate.now(), vehicle.getExpirationDate());
        if (daysUntilExpiry < 0 || daysUntilExpiry > 7) return "Reminders can be sent during the seven days before expiration.";
        LocalDate today = LocalDate.now();
        for (VehicleReminder reminder : vehicleReminders) {
            if (reminder.isManual() && reminder.getVehicleId().equals(vehicleId)
                    && reminder.getCreatedAt().toLocalDate().equals(today)) return "A reminder was already sent today.";
        }
        String message = "Registration for " + vehicle.getPlateNumber() + " expires on " + vehicle.getExpirationDate() + ". Please submit a renewal.";
        VehicleReminder reminder = new VehicleReminder(vehicleId, vehicle.getOwnerId(),
                vehicle.getPlateNumber(), message, true);
        String result;
        try {
            result = accountRepository.createManualVehicleReminder(reminder, currentUser.getUserId());
        } catch (SQLException ex) {
            return "Unable to save the expiration reminder. Database error: " + ex.getMessage();
        }
        if (!"OK".equals(result)) return vehiclePersistenceMessage(result);
        vehicleReminders.add(reminder);
        return "OK";
    }

    public String getVehicleReminderMessage() {
        if (currentUser == null || currentUser.getUserType() == UserType.VISITOR) return null;
        try {
            if (currentUser.getUserType() == UserType.PARKING_ADMINISTRATOR) {
                vehicleReminders.clear();
                vehicleReminders.addAll(accountRepository.findAllVehicleReminders());
            } else {
                replaceRemindersForOwner(currentUser.getUserId(),
                        accountRepository.findRemindersForOwner(currentUser.getUserId()));
            }
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to load vehicle expiration reminders.", ex);
        }
        processAutomaticVehicleReminders();
        for (int i = vehicleReminders.size() - 1; i >= 0; i--) {
            VehicleReminder reminder = vehicleReminders.get(i);
            if (currentUser.getUserType() == UserType.PARKING_ADMINISTRATOR
                    || currentUser.getUserId().equals(reminder.getOwnerId())) return reminder.getMessage();
        }
        return null;
    }

    private void processAutomaticVehicleReminders() {
        LocalDate today = LocalDate.now();
        for (Vehicle vehicle : vehicles) {
            if (!vehicle.isApprovedAndValid() || vehicle.getExpirationDate() == null) continue;
            long daysUntilExpiry = java.time.temporal.ChronoUnit.DAYS.between(today, vehicle.getExpirationDate());
            if (daysUntilExpiry < 0 || daysUntilExpiry > 7 || hasReminderForVehicle(vehicle.getVehicleId())) continue;
            String message = "Registration for " + vehicle.getPlateNumber() + " expires in " + daysUntilExpiry
                    + " day" + (daysUntilExpiry == 1 ? "" : "s") + " on " + vehicle.getExpirationDate() + ". Please submit a renewal.";
            VehicleReminder reminder = new VehicleReminder(vehicle.getVehicleId(), vehicle.getOwnerId(),
                    vehicle.getPlateNumber(), message, false);
            try {
                if (accountRepository.createAutomaticVehicleReminder(reminder)) vehicleReminders.add(reminder);
            } catch (SQLException ex) {
                throw new DatabaseException("Unable to save an automatic vehicle expiration reminder.", ex);
            }
        }
    }

    private boolean hasReminderForVehicle(String vehicleId) {
        for (VehicleReminder reminder : vehicleReminders) {
            if (reminder.getVehicleId().equals(vehicleId)) return true;
        }
        return false;
    }

    private String validateVehicleAccessForParking() {
        if (!isVehicleOwnerRole()) return "Only Students and School Personnel can park through this action.";
        if (isCurrentUser(UserType.STUDENT) || isCurrentUser(UserType.SCHOOL_PERSONNEL)) {
            UserAccount account = findAccount(currentUser.getName());
            if (account != null && "PENDING".equalsIgnoreCase(account.getRegistrationStatus())) {
                return "Your " + currentUser.getUserType().getLabel() + " registration is awaiting Parking Administrator approval.";
            }
            if (account != null && "REJECTED".equalsIgnoreCase(account.getRegistrationStatus())) {
                return "Your " + currentUser.getUserType().getLabel() + " registration was rejected. Administrator reason: "
                        + account.getRegistrationRejectionReason();
            }
        }
        boolean hasVehicle = false;
        boolean expired = false;
        boolean pending = false;
        String rejection = null;
        for (Vehicle vehicle : vehicles) {
            if (!currentUser.getUserId().equals(vehicle.getOwnerId())) continue;
            hasVehicle = true;
            if (vehicle.isApprovedAndValid()) return null;
            if (vehicle.isExpired()) expired = true;
            if ("PENDING".equalsIgnoreCase(vehicle.getRegistrationStatus())) pending = true;
            if ("REJECTED".equalsIgnoreCase(vehicle.getRegistrationStatus())) rejection = vehicle.getRejectionReason();
        }
        if (!hasVehicle) return "Register a vehicle and wait for Administrator approval before using parking slots.";
        if (expired) return "Your vehicle registration has expired. Submit a renewal and wait for Administrator approval before parking.";
        if (pending) return "Your vehicle registration is pending Administrator approval. You cannot park until it is approved.";
        if (rejection != null && !rejection.isBlank()) return "Your vehicle registration was rejected: " + rejection;
        return "An approved, unexpired vehicle is required before using parking slots.";
    }

    public boolean hasApprovedVehicleForCurrentUser() {
        if (!isVehicleOwnerRole()) return false;
        if (isCurrentUser(UserType.STUDENT)) {
            UserAccount account = findAccount(currentUser.getName());
            if (account == null || !"APPROVED".equalsIgnoreCase(account.getRegistrationStatus())) return false;
        }
        for (Vehicle vehicle : vehicles) {
            if (currentUser.getUserId().equals(vehicle.getOwnerId()) && vehicle.isApprovedAndValid()) return true;
        }
        return false;
    }

    /** An expired owner with an active session may still view the session to release it. */
    public boolean canAccessParkingSlotsForCurrentUser() {
        if (isCurrentUser(UserType.STUDENT)) {
            UserAccount account = findAccount(currentUser.getName());
            if (account == null || !"APPROVED".equalsIgnoreCase(account.getRegistrationStatus())) return false;
        }
        if (hasApprovedVehicleForCurrentUser()) return true;
        return (isCurrentUser(UserType.STUDENT) || isCurrentUser(UserType.SCHOOL_PERSONNEL))
                && getAssignedSlotForCurrentUser() != null;
    }

    public String getVehicleAccessMessageForCurrentUser() {
        return validateVehicleAccessForParking();
    }

    public List<Vehicle> getVehicles() {
        if (currentUser == null || currentUser.getUserType() == UserType.VISITOR) return Collections.emptyList();
        try {
            boolean administrator = currentUser.getUserType() == UserType.PARKING_ADMINISTRATOR;
            List<Vehicle> persisted = administrator
                    ? accountRepository.findAllVehicles()
                    : accountRepository.findVehiclesForOwner(currentUser.getUserId());
            List<VehicleApplication> persistedApplications = administrator
                    ? accountRepository.findAllApplications()
                    : accountRepository.findApplicationsForOwner(currentUser.getUserId());
            if (administrator) {
                vehicles.clear();
                vehicles.addAll(persisted);
                vehicleApplications.clear();
                vehicleApplications.addAll(persistedApplications);
            } else {
                replaceVehiclesForOwner(currentUser.getUserId(), persisted);
                replaceApplicationsForOwner(currentUser.getUserId(), persistedApplications);
            }
            List<Vehicle> visible = new ArrayList<>();
            for (Vehicle vehicle : persisted) visible.add(vehicle.copy());
            return Collections.unmodifiableList(visible);
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to load registered vehicles.", ex);
        }
    }

    public List<Vehicle> getVehiclesForCurrentUser() {
        return getVehicles();
    }

    public String updateVehicle(String vehicleId, String plate, String type, LocalDate expiry) {
        Vehicle vehicle = findEditableVehicle(vehicleId);
        if (vehicle == null) return "Vehicle not found or you do not have permission to edit it.";
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return "Vehicle details can be changed only by the Parking Administrator.";
        if (!"APPROVED".equalsIgnoreCase(vehicle.getRegistrationStatus()) || hasPendingVehicleApplication(vehicleId)) {
            return "Pending, rejected, or expiring vehicle details must be corrected through registration or renewal review.";
        }
        if (isBlank(plate) || isBlank(type) || expiry == null || !expiry.equals(vehicle.getExpirationDate())) {
            return "Edit the plate or vehicle type only. Expiration dates can change only after an approved renewal.";
        }
        for (Vehicle other : vehicles) if (!other.getVehicleId().equals(vehicleId) && other.getPlateNumber().equalsIgnoreCase(plate.trim())) return "That plate number is already registered.";
        String normalizedPlate = plate.trim().toUpperCase(Locale.ROOT);
        String result;
        try {
            result = accountRepository.updateVehicle(vehicleId, normalizedPlate, type.trim(), expiry);
        } catch (SQLException ex) {
            return "Unable to update the vehicle. Database error: " + ex.getMessage();
        }
        if (!"OK".equals(result)) return vehiclePersistenceMessage(result);
        vehicle.setPlateNumber(normalizedPlate);
        vehicle.setVehicleType(type.trim());
        return "OK";
    }

    public String deleteVehicle(String vehicleId) {
        Vehicle vehicle = findEditableVehicle(vehicleId);
        if (vehicle == null) return "Vehicle not found or you do not have permission to delete it.";
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return "Only the Parking Administrator can remove vehicle records.";
        for (VehicleApplication application : vehicleApplications) {
            if (application.getVehicleId().equals(vehicleId)
                    && ("PENDING".equalsIgnoreCase(application.getStatus())
                    || "PENDING_VERIFICATION".equalsIgnoreCase(application.getPaymentStatus())
                    || "REJECTED".equalsIgnoreCase(application.getPaymentStatus()))) {
                return "This vehicle has an unresolved registration or payment review and cannot be removed.";
            }
        }
        String result;
        try {
            result = accountRepository.deleteVehicle(vehicleId);
        } catch (SQLException ex) {
            return "Unable to remove the vehicle. Database error: " + ex.getMessage();
        }
        if (!"OK".equals(result)) return vehiclePersistenceMessage(result);
        vehicles.remove(vehicle);
        return "OK";
    }

    private boolean hasPendingVehicleApplication(String vehicleId) {
        for (VehicleApplication application : vehicleApplications) {
            if (application.getVehicleId().equals(vehicleId) && "PENDING".equalsIgnoreCase(application.getStatus())) return true;
        }
        return false;
    }

    public String getVehicleOwnerName(String vehicleId) {
        Vehicle vehicle = findStoredVehicle(vehicleId);
        if (vehicle == null || currentUser == null
                || (currentUser.getUserType() != UserType.PARKING_ADMINISTRATOR
                && !currentUser.getUserId().equals(vehicle.getOwnerId()))) return "-";
        for (UserAccount account : accounts.values()) if (account.getUserId().equals(vehicle.getOwnerId())) return account.getFullName();
        return cachedName("owner:" + vehicle.getOwnerId(),
                () -> accountRepository.findFullNameByUserId(vehicle.getOwnerId()));
    }

    private Vehicle findEditableVehicle(String vehicleId) {
        if (currentUser == null || currentUser.getUserType() == UserType.VISITOR || isBlank(vehicleId)) return null;
        for (Vehicle vehicle : vehicles) {
            if (vehicle.getVehicleId().equalsIgnoreCase(vehicleId)
                    && (currentUser.getUserType() == UserType.PARKING_ADMINISTRATOR || currentUser.getUserId().equals(vehicle.getOwnerId()))) return vehicle;
        }
        return null;
    }

    public synchronized List<ParkingRecord> getRecords() {
        if (currentUser == null) return Collections.emptyList();
        List<ParkingRecord> visible = new ArrayList<>();
        for (ParkingRecord record : parkingState.records) {
            if (currentUser.getUserType() == UserType.PARKING_ADMINISTRATOR
                    || currentUser.getUserId().equals(record.getVisitorId())) {
                visible.add(record.copy());
            }
        }
        return Collections.unmodifiableList(visible);
    }

    // Admin Dashboard methods
    public synchronized String adminAssignSlot(String slotNumber, String userId, String vehicleId) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return "Only administrators can assign slots.";
        if (isBlank(slotNumber) || isBlank(userId)) return "Select a slot and user.";
        if (isBlank(vehicleId)) return "Select an approved, unexpired vehicle for this account.";

        ParkingSlot slot = findStoredSlot(slotNumber);
        if (slot == null) return "Slot not found.";
        if (!slot.isActive()) return "Slot is inactive.";
        if (classifyStoredSlot(slot) != SlotStatus.AVAILABLE) return "Slot is not available for assignment.";

        AccountRepository.AccountRecord targetAccount = resolveAssignableAccount(userId);
        if (targetAccount == null) {
            return "Selected account was not found.";
        }
        if (targetAccount.getUserType() == UserType.VISITOR) {
            return "Visitors must use the Visitor reservation workflow rather than direct slot assignment.";
        }
        if (targetAccount.getUserType() != UserType.STUDENT && targetAccount.getUserType() != UserType.SCHOOL_PERSONNEL) {
            return "Only approved Student or School Personnel accounts can be assigned to zone slots.";
        }
        if (!"APPROVED".equalsIgnoreCase(targetAccount.getRegistrationStatus())) {
            return "Selected user account is not approved.";
        }
        String expectedZone = zoneForRole(targetAccount.getUserType());
        if (expectedZone == null || !expectedZone.equalsIgnoreCase(slot.getZoneType())) {
            return "Role and zone mismatch: " + targetAccount.getUserType().getLabel()
                    + " accounts cannot be assigned to " + slot.getZoneType() + " slots.";
        }

        if (hasActiveParkingRecordForUser(targetAccount.getUserId())) {
            return "This account already has an active parking session.";
        }

        List<Vehicle> ownerVehicles;
        try {
            ownerVehicles = accountRepository.findVehiclesForOwner(targetAccount.getUserId());
            replaceVehiclesForOwner(targetAccount.getUserId(), ownerVehicles);
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to verify vehicles for the selected account.", ex);
        }

        Vehicle selectedVehicle = findVehicleByIdOrPlate(ownerVehicles, vehicleId);
        if (selectedVehicle == null) {
            return "Selected vehicle was not found for this account.";
        }
        if (!selectedVehicle.isApprovedAndValid()) {
            return "Vehicle registration is not approved or has expired.";
        }
        if (!isVehicleCompatibleWithSlot(selectedVehicle, slot)) {
            String required = "TWO_WHEELER".equals(vehicleCategory(selectedVehicle))
                    ? "Motorcycle / 2-Wheeler" : "Standard / PWD / 4-Wheeler";
            return "Vehicle type (" + selectedVehicle.getVehicleType()
                    + ") is not compatible with this slot. Choose a " + required + " slot.";
        }

        try {
            String result = accountRepository.assignSlotToUser(
                    slot.getSlotNumber(), targetAccount.getUserId(),
                    selectedVehicle.getVehicleId(), currentUser.getUserId());
            if (!"OK".equals(result)) {
                return result;
            }
            AccountRepository.ParkingStateSnapshot snapshot = parkingStateSnapshotLoader.load();
            parkingState = buildParkingState(snapshot);
            stateVersion++;

            if (targetAccount.getUserType() == UserType.STUDENT) {
                Student student = students.get(targetAccount.getUsername().toLowerCase(Locale.ROOT));
                if (student != null) student.setAssignedSlotNumber(slot.getSlotNumber());
            } else if (targetAccount.getUserType() == UserType.SCHOOL_PERSONNEL) {
                SchoolPersonnel personnel = personnelMap.get(targetAccount.getUsername().toLowerCase(Locale.ROOT));
                if (personnel != null) personnel.setAssignedSlotNumber(slot.getSlotNumber());
            }

            logAdminActivity("ASSIGN_SLOT", "Slot " + slot.getSlotNumber(),
                    "Assigned to " + targetAccount.getFullName() + " (" + selectedVehicle.getPlateNumber()
                            + " - " + selectedVehicle.getVehicleType() + ")",
                    "SUCCESS");
            return "OK";
        } catch (SQLException ex) {
            logAdminActivity("ASSIGN_SLOT", "Slot " + slot.getSlotNumber(),
                    "Failed assignment for " + targetAccount.getFullName(), "FAILED: " + ex.getMessage());
            throw new DatabaseException("Unable to assign slot.", ex);
        }
    }

    private AccountRepository.AccountRecord resolveAssignableAccount(String identifier) {
        String needle = identifier.trim();
        try {
            for (AccountRepository.AccountRecord record : accountRepository.findAccounts()) {
                if (needle.equalsIgnoreCase(record.getUserId())
                        || needle.equalsIgnoreCase(record.getUsername())
                        || (!isBlank(record.getStudentNumber()) && needle.equalsIgnoreCase(record.getStudentNumber()))
                        || (!isBlank(record.getPersonnelNumber()) && needle.equalsIgnoreCase(record.getPersonnelNumber()))) {
                    return record;
                }
            }
            return null;
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to look up account details.", ex);
        }
    }

    private static Vehicle findVehicleByIdOrPlate(List<Vehicle> ownerVehicles, String vehicleIdentifier) {
        String needle = vehicleIdentifier.trim();
        for (Vehicle vehicle : ownerVehicles) {
            if (needle.equalsIgnoreCase(vehicle.getVehicleId())
                    || needle.equalsIgnoreCase(vehicle.getPlateNumber())) {
                return vehicle;
            }
        }
        return null;
    }

    public synchronized String markReservationArrived(String reservationId) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return "Only administrators can mark arrivals.";
        Reservation reservation = findReservation(reservationId);
        if (reservation == null) return "Reservation not found.";
        if (!"Approved".equalsIgnoreCase(reservation.getStatus())) return "Only approved reservations can be marked as arrived.";

        if (reservation.getRequesterRole() == UserType.SCHOOL_PERSONNEL) {
            return markPersonnelArrived(reservationId);
        }
        if (reservation.getRequesterRole() == UserType.VISITOR) {
            return markVisitorArrived(reservationId);
        }
        return "Arrival marking not supported for this reservation type.";
    }

    public synchronized String cancelOrReleaseReservation(String reservationId, String reason) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return "Only administrators can cancel or release reservations.";
        Reservation reservation = findReservation(reservationId);
        if (reservation == null) return "Reservation not found.";
        if ("Pending".equalsIgnoreCase(reservation.getStatus())) {
            return rejectReservation(reservationId, isBlank(reason) ? "Cancelled by administrator" : reason);
        }
        if ("Approved".equalsIgnoreCase(reservation.getStatus())) {
            if (reservation.getRequesterRole() == UserType.VISITOR) {
                return markVisitorDeparted(reservationId);
            }
            if (reservation.getRequesterRole() == UserType.SCHOOL_PERSONNEL) {
                return markPersonnelDeparted(reservationId);
            }
        }
        return "Reservation is currently " + reservation.getStatus() + " and cannot be released here.";
    }

    public synchronized List<UserAccount> getAssignableUsersForZone(String zoneType) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return Collections.emptyList();
        String normalizedZone = normalizeZoneType(zoneType);
        if (!"Student".equals(normalizedZone) && !"School Personnel".equals(normalizedZone)) {
            return Collections.emptyList();
        }
        UserType targetRole = "Student".equals(normalizedZone) ? UserType.STUDENT : UserType.SCHOOL_PERSONNEL;
        try {
            List<UserAccount> eligible = new ArrayList<>();
            for (AccountRepository.AccountRecord record : accountRepository.findAccounts()) {
                if (record.getUserType() == targetRole
                        && "APPROVED".equalsIgnoreCase(record.getRegistrationStatus())
                        && !hasActiveParkingRecordForUser(record.getUserId())) {
                    eligible.add(UserAccount.fromDatabase(record));
                }
            }
            eligible.sort(Comparator.comparing(UserAccount::getFullName, String.CASE_INSENSITIVE_ORDER));
            return Collections.unmodifiableList(eligible);
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to load assignable users.", ex);
        }
    }

    public synchronized List<Vehicle> getApprovedCompatibleVehiclesForUser(String userId, String slotNumber) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR) || isBlank(userId)) return Collections.emptyList();
        ParkingSlot slot = findStoredSlot(slotNumber);
        if (slot == null) return Collections.emptyList();
        try {
            List<Vehicle> ownerVehicles = accountRepository.findVehiclesForOwner(userId.trim());
            replaceVehiclesForOwner(userId.trim(), ownerVehicles);
            List<Vehicle> compatible = new ArrayList<>();
            for (Vehicle vehicle : ownerVehicles) {
                if (vehicle.isApprovedAndValid() && isVehicleCompatibleWithSlot(vehicle, slot)) {
                    compatible.add(vehicle.copy());
                }
            }
            return Collections.unmodifiableList(compatible);
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to load vehicles for the selected user.", ex);
        }
    }

    public synchronized List<Reservation> getPendingVisitorReservationsForSlot(String slotNumber) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return Collections.emptyList();
        ParkingSlot slot = findStoredSlot(slotNumber);
        if (slot == null || !"Visitor".equalsIgnoreCase(slot.getZoneType())) return Collections.emptyList();
        reloadPersistedReservationsForAdministrator();
        List<Reservation> compatible = new ArrayList<>();
        for (Reservation reservation : parkingState.reservations) {
            if (reservation.getRequesterRole() == UserType.VISITOR
                    && "Pending".equalsIgnoreCase(reservation.getStatus())
                    && isVehicleTypeCompatibleWithSlot(reservation.getVehicleType(), slot)) {
                compatible.add(reservation.copy());
            }
        }
        return Collections.unmodifiableList(compatible);
    }

    public synchronized SlotDetailsSnapshot getSlotDetails(String slotNumber) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return null;
        ParkingSlot slot = findStoredSlot(slotNumber);
        if (slot == null) return null;
        Map<String, AccountRepository.AccountRecord> accountsByUserId = new HashMap<>();
        Map<String, AccountRepository.AccountRecord> accountsByStudentNum = new HashMap<>();
        Map<String, AccountRepository.AccountRecord> accountsByPersonnelNum = new HashMap<>();
        Map<String, Vehicle> vehiclesById = new HashMap<>();
        try {
            for (AccountRepository.AccountRecord rec : accountRepository.findAccounts()) {
                accountsByUserId.put(rec.getUserId(), rec);
                if (!isBlank(rec.getStudentNumber())) accountsByStudentNum.put(rec.getStudentNumber(), rec);
                if (!isBlank(rec.getPersonnelNumber())) accountsByPersonnelNum.put(rec.getPersonnelNumber(), rec);
            }
            for (Vehicle v : accountRepository.findAllVehicles()) {
                vehiclesById.put(v.getVehicleId(), v);
            }
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to load slot details.", ex);
        }
        return buildSlotDetailsSnapshot(slot, accountsByUserId, accountsByStudentNum,
                accountsByPersonnelNum, vehiclesById);
    }

    /** Background-safe refresh for the Admin Dashboard: executes JDBC reads off-lock before atomic swap. */
    public AdminDashboardSnapshot loadAdminDashboardSnapshot() {
        long versionBefore;
        synchronized (this) {
            if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return null;
            versionBefore = stateVersion;
        }

        final AccountRepository.ParkingStateSnapshot snapshot;
        final List<AccountRepository.AccountRecord> dbAccounts;
        final List<Vehicle> dbVehicles;
        final List<VehicleApplication> dbApplications;
        final List<AdminActivityLog> dbLogs;
        try {
            snapshot = parkingStateSnapshotLoader.load();
            dbAccounts = accountRepository.findAccounts();
            dbVehicles = accountRepository.findAllVehicles();
            dbApplications = accountRepository.findAllApplications();
            dbLogs = accountRepository.getAdminActivityLog(100);
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to refresh the Administrator dashboard.", ex);
        }

        ParkingState rebuiltState = buildParkingState(snapshot);
        Map<String, AccountRepository.AccountRecord> accountsByUserId = new HashMap<>();
        Map<String, AccountRepository.AccountRecord> accountsByStudentNum = new HashMap<>();
        Map<String, AccountRepository.AccountRecord> accountsByPersonnelNum = new HashMap<>();
        for (AccountRepository.AccountRecord rec : dbAccounts) {
            accountsByUserId.put(rec.getUserId(), rec);
            if (!isBlank(rec.getStudentNumber())) accountsByStudentNum.put(rec.getStudentNumber(), rec);
            if (!isBlank(rec.getPersonnelNumber())) accountsByPersonnelNum.put(rec.getPersonnelNumber(), rec);
        }
        Map<String, Vehicle> vehiclesById = new HashMap<>();
        for (Vehicle v : dbVehicles) {
            vehiclesById.put(v.getVehicleId(), v);
        }

        synchronized (this) {
            if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return null;
            if (stateVersion == versionBefore) {
                parkingState = rebuiltState;
                vehicles.clear();
                vehicles.addAll(dbVehicles);
                vehicleApplications.clear();
                vehicleApplications.addAll(dbApplications);
                for (AccountRepository.AccountRecord rec : dbAccounts) {
                    accounts.put(rec.getUsername().trim().toLowerCase(Locale.ROOT), UserAccount.fromDatabase(rec));
                    if (!isBlank(rec.getStudentNumber())) {
                        resolvedNameCache.put("student:" + rec.getStudentNumber(), rec.getFullName());
                    }
                    if (!isBlank(rec.getPersonnelNumber())) {
                        resolvedNameCache.put("personnel:" + rec.getPersonnelNumber(), rec.getFullName());
                    }
                    resolvedNameCache.put("visitor:" + rec.getUserId(), rec.getFullName());
                    resolvedNameCache.put("owner:" + rec.getUserId(), rec.getFullName());
                }
            }
            processVisitorNoShows();

            int total = 0;
            int available = 0;
            int occupied = 0;
            int reserved = 0;
            List<ParkingSlot> studentSlots = new ArrayList<>();
            List<ParkingSlot> personnelSlots = new ArrayList<>();
            List<ParkingSlot> visitorSlots = new ArrayList<>();
            Map<String, SlotStatus> statuses = new HashMap<>();
            Map<String, SlotDetailsSnapshot> detailsMap = new HashMap<>();

            List<ParkingSlot> sortedSlots = new ArrayList<>(parkingState.slots);
            sortedSlots.sort(Comparator.comparing(ParkingSlot::getSlotNumber, String.CASE_INSENSITIVE_ORDER));
            for (ParkingSlot slot : sortedSlots) {
                total++;
                SlotStatus status = classifyStoredSlot(slot);
                statuses.put(slot.getSlotNumber(), status);
                if (status == SlotStatus.AVAILABLE) available++;
                else if (status == SlotStatus.RESERVED) reserved++;
                else occupied++;

                ParkingSlot copy = slot.copy();
                if ("Student".equalsIgnoreCase(slot.getZoneType())) studentSlots.add(copy);
                else if ("School Personnel".equalsIgnoreCase(slot.getZoneType())) personnelSlots.add(copy);
                else if ("Visitor".equalsIgnoreCase(slot.getZoneType())) visitorSlots.add(copy);

                detailsMap.put(slot.getSlotNumber(), buildSlotDetailsSnapshot(
                        slot, accountsByUserId, accountsByStudentNum, accountsByPersonnelNum, vehiclesById));
            }

            int activeVehicles = 0;
            for (Vehicle vehicle : vehicles) {
                AccountRepository.AccountRecord owner = accountsByUserId.get(vehicle.getOwnerId());
                boolean ownerApproved = owner == null || "APPROVED".equalsIgnoreCase(owner.getRegistrationStatus());
                if (ownerApproved && vehicle.isApprovedAndValid()) {
                    activeVehicles++;
                }
            }
            int occupancyPct = total > 0 ? (int) Math.round((double) occupied * 100.0 / total) : 0;
            List<RecentParkingActivity> recentActivities = buildRecentActivities(
                    parkingState.records, parkingState.reservations, accountsByUserId);

            return new AdminDashboardSnapshot(
                    total, available, occupied, reserved, occupancyPct, activeVehicles,
                    studentSlots, personnelSlots, visitorSlots,
                    statuses, detailsMap, recentActivities, dbLogs);
        }
    }

    private SlotDetailsSnapshot buildSlotDetailsSnapshot(
            ParkingSlot slot,
            Map<String, AccountRepository.AccountRecord> accountsByUserId,
            Map<String, AccountRepository.AccountRecord> accountsByStudentNum,
            Map<String, AccountRepository.AccountRecord> accountsByPersonnelNum,
            Map<String, Vehicle> vehiclesById) {
        SlotStatus status = classifyStoredSlot(slot);
        ParkingRecord activeRecord = null;
        for (int i = parkingState.records.size() - 1; i >= 0; i--) {
            ParkingRecord rec = parkingState.records.get(i);
            if (slot.getSlotNumber().equalsIgnoreCase(rec.getSlotNumber()) && rec.getExitTime() == null) {
                activeRecord = rec;
                break;
            }
        }
        Reservation activeReservation = null;
        LocalDateTime now = LocalDateTime.now();
        if (!isBlank(slot.getAssignedReservationId())) {
            activeReservation = findReservation(slot.getAssignedReservationId());
        }
        if (activeReservation == null) {
            for (Reservation res : parkingState.reservations) {
                if (res.getSlotNumber() != null
                        && res.getSlotNumber().equalsIgnoreCase(slot.getSlotNumber())
                        && isActiveReservation(res, now)) {
                    activeReservation = res;
                    break;
                }
            }
        }

        AccountRepository.AccountRecord ownerAccount = null;
        String ownerIdentifier = null;
        String ownerRoleLabel = null;
        if (activeRecord != null) {
            ownerAccount = accountsByUserId.get(activeRecord.getVisitorId());
            ownerIdentifier = activeRecord.getHolderId();
            ownerRoleLabel = activeRecord.getUserType() == null ? null : activeRecord.getUserType().getLabel();
        } else if (activeReservation != null) {
            ownerAccount = accountsByUserId.get(activeReservation.getRequesterId());
            ownerIdentifier = activeReservation.getRequesterId();
            ownerRoleLabel = activeReservation.getRequesterRole().getLabel();
        } else if (!isBlank(slot.getAssignedStudentId())) {
            ownerAccount = accountsByStudentNum.getOrDefault(
                    slot.getAssignedStudentId(), accountsByUserId.get(slot.getAssignedStudentId()));
            ownerIdentifier = slot.getAssignedStudentId();
            ownerRoleLabel = UserType.STUDENT.getLabel();
        } else if (!isBlank(slot.getAssignedPersonnelId())) {
            ownerAccount = accountsByPersonnelNum.getOrDefault(
                    slot.getAssignedPersonnelId(), accountsByUserId.get(slot.getAssignedPersonnelId()));
            ownerIdentifier = slot.getAssignedPersonnelId();
            ownerRoleLabel = UserType.SCHOOL_PERSONNEL.getLabel();
        } else if (!isBlank(slot.getAssignedVisitorId())) {
            ownerAccount = accountsByUserId.get(slot.getAssignedVisitorId());
            ownerIdentifier = slot.getAssignedVisitorId();
            ownerRoleLabel = UserType.VISITOR.getLabel();
        }

        String ownerName = ownerAccount != null ? ownerAccount.getFullName()
                : (activeReservation != null ? activeReservation.getRequesterName() : null);
        if (ownerAccount != null) {
            if (ownerAccount.getUserType() == UserType.STUDENT && !isBlank(ownerAccount.getStudentNumber())) {
                ownerIdentifier = ownerAccount.getStudentNumber();
            } else if (ownerAccount.getUserType() == UserType.SCHOOL_PERSONNEL && !isBlank(ownerAccount.getPersonnelNumber())) {
                ownerIdentifier = ownerAccount.getPersonnelNumber();
            }
            ownerRoleLabel = ownerAccount.getUserType().getLabel();
        }

        String plateNumber = null;
        String vehicleType = null;
        if (activeRecord != null) {
            plateNumber = activeRecord.getPlateNumberSnapshot();
            if (!isBlank(activeRecord.getVehicleId())) {
                Vehicle v = vehiclesById.get(activeRecord.getVehicleId());
                if (v != null) {
                    if (isBlank(plateNumber)) plateNumber = v.getPlateNumber();
                    vehicleType = v.getVehicleType();
                }
            }
        }
        if (activeReservation != null) {
            if (isBlank(plateNumber)) plateNumber = activeReservation.getPlateNumber();
            if (isBlank(vehicleType)) vehicleType = activeReservation.getVehicleType();
            if (isBlank(vehicleType) && !isBlank(activeReservation.getVehicleId())) {
                Vehicle v = vehiclesById.get(activeReservation.getVehicleId());
                if (v != null) {
                    if (isBlank(plateNumber)) plateNumber = v.getPlateNumber();
                    vehicleType = v.getVehicleType();
                }
            }
        }

        String entryTimeFormatted = activeRecord == null ? null : activeRecord.getFormattedEntryTime();
        return new SlotDetailsSnapshot(
                slot.copy(), status, ownerName, ownerIdentifier, ownerRoleLabel,
                plateNumber, vehicleType, entryTimeFormatted,
                activeReservation == null ? null : activeReservation.copy());
    }

    private static List<RecentParkingActivity> buildRecentActivities(
            List<ParkingRecord> records,
            List<Reservation> reservations,
            Map<String, AccountRepository.AccountRecord> accountsByUserId) {
        List<RecentParkingActivity> activities = new ArrayList<>();
        for (ParkingRecord rec : records) {
            AccountRepository.AccountRecord owner = accountsByUserId.get(rec.getVisitorId());
            String ownerName = owner != null ? owner.getFullName()
                    : (!isBlank(rec.getHolderId()) ? rec.getHolderId() : "Unknown");
            String plate = !isBlank(rec.getPlateNumberSnapshot()) ? rec.getPlateNumberSnapshot() : "-";
            String role = rec.getUserType() != null ? rec.getUserType().getLabel() : "Unknown";
            if (rec.getEntryTime() != null) {
                activities.add(new RecentParkingActivity(
                        rec.getEntryTime(), ownerName, plate, role,
                        rec.getSlotNumber(), "Entry",
                        rec.getExitTime() == null ? "Active" : "Completed"));
            }
            if (rec.getExitTime() != null) {
                activities.add(new RecentParkingActivity(
                        rec.getExitTime(), ownerName, plate, role,
                        rec.getSlotNumber(), "Exit", "Completed"));
            }
        }
        for (Reservation res : reservations) {
            LocalDateTime eventTime = res.getDepartedAt();
            if (eventTime == null) eventTime = res.getArrivedAt();
            if (eventTime == null) eventTime = res.getNoShowAt();
            if (eventTime == null) eventTime = parseReservationDateTime(res.getStartDateTime());
            if (eventTime == null && res.getRequestedDate() != null) {
                eventTime = res.getRequestedDate().atStartOfDay();
            }
            String plate = !isBlank(res.getPlateNumber()) ? res.getPlateNumber() : "-";
            String slotId = !isBlank(res.getSlotNumber()) ? res.getSlotNumber() : "Unassigned";
            activities.add(new RecentParkingActivity(
                    eventTime,
                    res.getRequesterName(),
                    plate,
                    res.getRequesterRole().getLabel(),
                    slotId,
                    "Reservation",
                    res.getStatus()));
        }
        activities.sort(Comparator.comparing(
                RecentParkingActivity::getTimestamp,
                Comparator.nullsLast(Comparator.reverseOrder())));
        if (activities.size() > 200) {
            return Collections.unmodifiableList(new ArrayList<>(activities.subList(0, 200)));
        }
        return Collections.unmodifiableList(activities);
    }

    public static final class RecentParkingActivity {
        private final LocalDateTime timestamp;
        private final String ownerName;
        private final String plateNumber;
        private final String userRole;
        private final String slotId;
        private final String activityType;
        private final String status;

        public RecentParkingActivity(LocalDateTime timestamp, String ownerName, String plateNumber,
                                     String userRole, String slotId, String activityType, String status) {
            this.timestamp = timestamp;
            this.ownerName = ownerName;
            this.plateNumber = plateNumber;
            this.userRole = userRole;
            this.slotId = slotId;
            this.activityType = activityType;
            this.status = status;
        }

        public LocalDateTime getTimestamp() { return timestamp; }
        public String getOwnerName() { return ownerName; }
        public String getPlateNumber() { return plateNumber; }
        public String getUserRole() { return userRole; }
        public String getSlotId() { return slotId; }
        public String getActivityType() { return activityType; }
        public String getStatus() { return status; }
    }

    public static final class SlotDetailsSnapshot {
        private final ParkingSlot slot;
        private final SlotStatus status;
        private final String ownerName;
        private final String ownerIdentifier;
        private final String ownerRoleLabel;
        private final String plateNumber;
        private final String vehicleType;
        private final String entryTimeFormatted;
        private final Reservation reservation;

        public SlotDetailsSnapshot(ParkingSlot slot, SlotStatus status, String ownerName,
                                   String ownerIdentifier, String ownerRoleLabel, String plateNumber,
                                   String vehicleType, String entryTimeFormatted, Reservation reservation) {
            this.slot = slot;
            this.status = status;
            this.ownerName = ownerName;
            this.ownerIdentifier = ownerIdentifier;
            this.ownerRoleLabel = ownerRoleLabel;
            this.plateNumber = plateNumber;
            this.vehicleType = vehicleType;
            this.entryTimeFormatted = entryTimeFormatted;
            this.reservation = reservation;
        }

        public ParkingSlot getSlot() { return slot.copy(); }
        public SlotStatus getStatus() { return status; }
        public String getOwnerName() { return ownerName; }
        public String getOwnerIdentifier() { return ownerIdentifier; }
        public String getOwnerRoleLabel() { return ownerRoleLabel; }
        public String getPlateNumber() { return plateNumber; }
        public String getVehicleType() { return vehicleType; }
        public String getEntryTimeFormatted() { return entryTimeFormatted; }
        public Reservation getReservation() { return reservation == null ? null : reservation.copy(); }
    }

    public static final class AdminDashboardSnapshot {
        private final int totalSlots;
        private final int availableSlots;
        private final int occupiedSlots;
        private final int reservedSlots;
        private final int occupancyPercentage;
        private final int activeRegisteredVehicles;
        private final List<ParkingSlot> studentSlots;
        private final List<ParkingSlot> personnelSlots;
        private final List<ParkingSlot> visitorSlots;
        private final Map<String, SlotStatus> slotStatuses;
        private final Map<String, SlotDetailsSnapshot> slotDetails;
        private final List<RecentParkingActivity> recentActivities;
        private final List<AdminActivityLog> adminActivityLogs;

        public AdminDashboardSnapshot(int totalSlots, int availableSlots, int occupiedSlots,
                                      int reservedSlots, int occupancyPercentage, int activeRegisteredVehicles,
                                      List<ParkingSlot> studentSlots, List<ParkingSlot> personnelSlots,
                                      List<ParkingSlot> visitorSlots, Map<String, SlotStatus> slotStatuses,
                                      Map<String, SlotDetailsSnapshot> slotDetails,
                                      List<RecentParkingActivity> recentActivities,
                                      List<AdminActivityLog> adminActivityLogs) {
            this.totalSlots = totalSlots;
            this.availableSlots = availableSlots;
            this.occupiedSlots = occupiedSlots;
            this.reservedSlots = reservedSlots;
            this.occupancyPercentage = occupancyPercentage;
            this.activeRegisteredVehicles = activeRegisteredVehicles;
            this.studentSlots = Collections.unmodifiableList(new ArrayList<>(studentSlots));
            this.personnelSlots = Collections.unmodifiableList(new ArrayList<>(personnelSlots));
            this.visitorSlots = Collections.unmodifiableList(new ArrayList<>(visitorSlots));
            this.slotStatuses = Collections.unmodifiableMap(new HashMap<>(slotStatuses));
            this.slotDetails = Collections.unmodifiableMap(new HashMap<>(slotDetails));
            this.recentActivities = Collections.unmodifiableList(new ArrayList<>(recentActivities));
            this.adminActivityLogs = Collections.unmodifiableList(new ArrayList<>(adminActivityLogs));
        }

        public int getTotalSlots() { return totalSlots; }
        public int getAvailableSlots() { return availableSlots; }
        public int getOccupiedSlots() { return occupiedSlots; }
        public int getReservedSlots() { return reservedSlots; }
        public int getOccupancyPercentage() { return occupancyPercentage; }
        public int getActiveRegisteredVehicles() { return activeRegisteredVehicles; }
        public List<ParkingSlot> getStudentSlots() { return studentSlots; }
        public List<ParkingSlot> getPersonnelSlots() { return personnelSlots; }
        public List<ParkingSlot> getVisitorSlots() { return visitorSlots; }
        public Map<String, SlotStatus> getSlotStatuses() { return slotStatuses; }
        public Map<String, SlotDetailsSnapshot> getSlotDetails() { return slotDetails; }
        public List<RecentParkingActivity> getRecentActivities() { return recentActivities; }
        public List<AdminActivityLog> getAdminActivityLogs() { return adminActivityLogs; }
    }

    public synchronized String getLatestVisitorReservationId(String visitorName) {
        List<Reservation> reservations = getReservations();
        for (int i = reservations.size() - 1; i >= 0; i--) {
            Reservation r = reservations.get(i);
            if (r.getRequesterRole() == UserType.VISITOR
                    && r.getRequesterName().equalsIgnoreCase(visitorName)
                    && "Pending".equalsIgnoreCase(r.getStatus())) {
                return r.getReservationId();
            }
        }
        return null;
    }

    public synchronized List<model.AdminActivityLog> getAdminActivityLog(int limit) {
        if (!isCurrentUser(UserType.PARKING_ADMINISTRATOR)) return Collections.emptyList();
        try {
            return accountRepository.getAdminActivityLog(limit);
        } catch (SQLException ex) {
            throw new DatabaseException("Unable to fetch admin activity log.", ex);
        }
    }

    public Map<String, Student> getStudents() {
        return Collections.unmodifiableMap(students);
    }

    public Map<String, SchoolPersonnel> getPersonnelMap() {
        return Collections.unmodifiableMap(personnelMap);
    }

    public Map<String, Visitor> getVisitors() {
        return Collections.unmodifiableMap(visitors);
    }

    private void logAdminActivity(String action, String target, String details, String status) {
        if (currentUser == null || currentUser.getUserType() != UserType.PARKING_ADMINISTRATOR) return;
        try {
            accountRepository.logAdminActivity(currentUser.getUserId(), action, target, details, status);
        } catch (SQLException ex) {
            // Log locally but don't fail the main operation
            System.err.println("Failed to log admin activity: " + ex.getMessage());
        }
    }

    private static boolean isBlank(String text) {
        return text == null || text.trim().isEmpty();
    }
}
