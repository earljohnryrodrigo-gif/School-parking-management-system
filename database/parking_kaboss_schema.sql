CREATE DATABASE IF NOT EXISTS parking_kaboss
    CHARACTER SET utf8mb4
    COLLATE utf8mb4_0900_ai_ci;

USE parking_kaboss;

CREATE TABLE IF NOT EXISTS user_accounts (
    user_id VARCHAR(40) NOT NULL,
    username VARCHAR(100) NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    user_role ENUM(
        'STUDENT',
        'SCHOOL_PERSONNEL',
        'VISITOR',
        'PARKING_ADMINISTRATOR'
    ) NOT NULL,
    full_name VARCHAR(150) NOT NULL,
    profile_info VARCHAR(500) NOT NULL DEFAULT '',
    registered_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    registration_status ENUM('PENDING', 'APPROVED', 'REJECTED')
        NOT NULL DEFAULT 'APPROVED',
    registration_rejection_reason VARCHAR(1000) NOT NULL DEFAULT '',
    registration_reviewed_at DATETIME(6) NULL,
    registration_reviewed_by VARCHAR(40) NULL,
    PRIMARY KEY (user_id),
    UNIQUE KEY uq_user_accounts_username (username),
    KEY ix_user_accounts_role_status (user_role, registration_status),
    CONSTRAINT fk_user_accounts_registration_reviewer
        FOREIGN KEY (registration_reviewed_by)
        REFERENCES user_accounts (user_id)
        ON UPDATE CASCADE
        ON DELETE SET NULL
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS student_profiles (
    user_id VARCHAR(40) NOT NULL,
    student_number VARCHAR(80) NOT NULL,
    course_year VARCHAR(150) NOT NULL,
    PRIMARY KEY (user_id),
    UNIQUE KEY uq_student_profiles_student_number (student_number),
    CONSTRAINT fk_student_profiles_user
        FOREIGN KEY (user_id)
        REFERENCES user_accounts (user_id)
        ON UPDATE CASCADE
        ON DELETE CASCADE
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS personnel_profiles (
    user_id VARCHAR(40) NOT NULL,
    personnel_number VARCHAR(80) NOT NULL,
    department VARCHAR(150) NOT NULL,
    PRIMARY KEY (user_id),
    UNIQUE KEY uq_personnel_profiles_personnel_number (personnel_number),
    CONSTRAINT fk_personnel_profiles_user
        FOREIGN KEY (user_id)
        REFERENCES user_accounts (user_id)
        ON UPDATE CASCADE
        ON DELETE CASCADE
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS parking_slots (
    slot_number VARCHAR(16) NOT NULL,
    slot_type VARCHAR(50) NOT NULL,
    zone_type ENUM('Student', 'School Personnel', 'Visitor') NOT NULL,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    PRIMARY KEY (slot_number),
    KEY ix_parking_slots_zone_active (zone_type, is_active)
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS vehicles (
    vehicle_id VARCHAR(40) NOT NULL,
    owner_id VARCHAR(40) NOT NULL,
    plate_number VARCHAR(20) NOT NULL,
    vehicle_type VARCHAR(50) NOT NULL,
    sticker_category ENUM('Student', 'School Personnel') NOT NULL,
    registration_status ENUM('PENDING', 'APPROVED', 'REJECTED')
        NOT NULL DEFAULT 'PENDING',
    approval_date DATE NULL,
    expiration_date DATE NULL,
    rejection_reason VARCHAR(1000) NOT NULL DEFAULT '',
    payment_status ENUM(
        'NOT_REQUIRED',
        'NOT_SUBMITTED',
        'PENDING_VERIFICATION',
        'VERIFIED',
        'REJECTED'
    ) NOT NULL DEFAULT 'NOT_SUBMITTED',
    PRIMARY KEY (vehicle_id),
    UNIQUE KEY uq_vehicles_plate_number (plate_number),
    KEY ix_vehicles_owner (owner_id),
    KEY ix_vehicles_status_expiration (registration_status, expiration_date),
    CONSTRAINT fk_vehicles_owner
        FOREIGN KEY (owner_id)
        REFERENCES user_accounts (user_id)
        ON UPDATE CASCADE
        ON DELETE RESTRICT,
    CONSTRAINT chk_vehicles_approval_dates
        CHECK (
            (registration_status <> 'APPROVED')
            OR (approval_date IS NOT NULL AND expiration_date IS NOT NULL)
        )
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS vehicle_applications (
    application_id VARCHAR(40) NOT NULL,
    vehicle_id VARCHAR(40) NOT NULL,
    owner_id VARCHAR(40) NOT NULL,
    application_type ENUM(
        'STUDENT_INITIAL_REGISTRATION',
        'PERSONNEL_INITIAL_REGISTRATION',
        'REGISTRATION',
        'RENEWAL'
    ) NOT NULL,
    submitted_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    fee_amount DECIMAL(10, 2) NOT NULL DEFAULT 0.00,
    applicant_name VARCHAR(150) NOT NULL,
    identification_number VARCHAR(80) NOT NULL,
    program_or_department VARCHAR(150) NOT NULL,
    vehicle_type VARCHAR(50) NOT NULL,
    plate_number VARCHAR(20) NOT NULL,
    application_status ENUM('PENDING', 'APPROVED', 'REJECTED')
        NOT NULL DEFAULT 'PENDING',
    rejection_reason VARCHAR(1000) NOT NULL DEFAULT '',
    reviewed_at DATETIME(6) NULL,
    reviewed_by VARCHAR(40) NULL,
    PRIMARY KEY (application_id),
    KEY ix_vehicle_applications_vehicle_submitted (vehicle_id, submitted_at),
    KEY ix_vehicle_applications_owner_submitted (owner_id, submitted_at),
    KEY ix_vehicle_applications_status_submitted (application_status, submitted_at),
    CONSTRAINT fk_vehicle_applications_vehicle
        FOREIGN KEY (vehicle_id)
        REFERENCES vehicles (vehicle_id)
        ON UPDATE CASCADE
        ON DELETE RESTRICT,
    CONSTRAINT fk_vehicle_applications_owner
        FOREIGN KEY (owner_id)
        REFERENCES user_accounts (user_id)
        ON UPDATE CASCADE
        ON DELETE RESTRICT,
    CONSTRAINT fk_vehicle_applications_reviewer
        FOREIGN KEY (reviewed_by)
        REFERENCES user_accounts (user_id)
        ON UPDATE CASCADE
        ON DELETE SET NULL,
    CONSTRAINT chk_vehicle_applications_fee
        CHECK (fee_amount >= 0)
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS vehicle_application_payments (
    payment_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    application_id VARCHAR(40) NOT NULL,
    payment_method ENUM('GCash', 'Maya', 'Bank Transfer', 'Cash/Cashier') NOT NULL,
    reference_number VARCHAR(120) NOT NULL,
    receipt_image LONGBLOB NOT NULL,
    payment_status ENUM('PENDING_VERIFICATION', 'VERIFIED', 'REJECTED')
        NOT NULL DEFAULT 'PENDING_VERIFICATION',
    payment_rejection_reason VARCHAR(1000) NOT NULL DEFAULT '',
    submitted_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    reviewed_at DATETIME(6) NULL,
    reviewed_by VARCHAR(40) NULL,
    PRIMARY KEY (payment_id),
    KEY ix_application_payments_application_submitted (application_id, submitted_at),
    KEY ix_application_payments_status_submitted (payment_status, submitted_at),
    CONSTRAINT fk_application_payments_application
        FOREIGN KEY (application_id)
        REFERENCES vehicle_applications (application_id)
        ON UPDATE CASCADE
        ON DELETE RESTRICT,
    CONSTRAINT fk_application_payments_reviewer
        FOREIGN KEY (reviewed_by)
        REFERENCES user_accounts (user_id)
        ON UPDATE CASCADE
        ON DELETE SET NULL
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS reservations (
    reservation_id VARCHAR(40) NOT NULL,
    requester_id VARCHAR(40) NOT NULL,
    requester_role ENUM('STUDENT', 'SCHOOL_PERSONNEL', 'VISITOR') NOT NULL,
    requester_name VARCHAR(150) NOT NULL,
    vehicle_id VARCHAR(40) NULL,
    plate_number VARCHAR(20) NULL,
    vehicle_type VARCHAR(50) NULL,
    visit_purpose VARCHAR(500) NULL,
    requested_date DATE NULL,
    slot_number VARCHAR(16) NULL,
    start_at DATETIME(6) NULL,
    end_at DATETIME(6) NULL,
    reservation_status ENUM(
        'PENDING',
        'APPROVED',
        'REJECTED',
        'ARRIVED',
        'DEPARTED',
        'NO_SHOW',
        'COMPLETED',
        'CANCELLED'
    ) NOT NULL DEFAULT 'PENDING',
    rejection_reason VARCHAR(1000) NOT NULL DEFAULT '',
    arrived_at DATETIME(6) NULL,
    departed_at DATETIME(6) NULL,
    no_show_at DATETIME(6) NULL,
    assigned_by VARCHAR(40) NULL,
    PRIMARY KEY (reservation_id),
    KEY ix_reservations_requester_status (requester_id, reservation_status),
    KEY ix_reservations_slot_window (slot_number, reservation_status, start_at, end_at),
    KEY ix_reservations_requested_date (requested_date, reservation_status),
    KEY ix_reservations_vehicle (vehicle_id),
    CONSTRAINT fk_reservations_requester
        FOREIGN KEY (requester_id)
        REFERENCES user_accounts (user_id)
        ON UPDATE CASCADE
        ON DELETE RESTRICT,
    CONSTRAINT fk_reservations_vehicle
        FOREIGN KEY (vehicle_id)
        REFERENCES vehicles (vehicle_id)
        ON UPDATE CASCADE
        ON DELETE RESTRICT,
    CONSTRAINT fk_reservations_slot
        FOREIGN KEY (slot_number)
        REFERENCES parking_slots (slot_number)
        ON UPDATE CASCADE
        ON DELETE RESTRICT,
    CONSTRAINT fk_reservations_assigner
        FOREIGN KEY (assigned_by)
        REFERENCES user_accounts (user_id)
        ON UPDATE CASCADE
        ON DELETE SET NULL,
    CONSTRAINT chk_reservations_time_window
        CHECK (start_at IS NULL OR end_at IS NULL OR end_at > start_at),
    CONSTRAINT chk_reservations_visitor_details
        CHECK (
            requester_role <> 'VISITOR'
            OR (plate_number IS NOT NULL AND vehicle_type IS NOT NULL)
        )
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS parking_records (
    record_id VARCHAR(40) NOT NULL,
    user_id VARCHAR(40) NOT NULL,
    vehicle_id VARCHAR(40) NULL,
    reservation_id VARCHAR(40) NULL,
    slot_number VARCHAR(16) NOT NULL,
    plate_number_snapshot VARCHAR(20) NOT NULL,
    entry_time DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    exit_time DATETIME(6) NULL,
    visitor_id_surrendered BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (record_id),
    UNIQUE KEY uq_parking_records_reservation (reservation_id),
    KEY ix_parking_records_user_entry (user_id, entry_time),
    KEY ix_parking_records_slot_exit (slot_number, exit_time),
    KEY ix_parking_records_vehicle_entry (vehicle_id, entry_time),
    CONSTRAINT fk_parking_records_user
        FOREIGN KEY (user_id)
        REFERENCES user_accounts (user_id)
        ON UPDATE CASCADE
        ON DELETE RESTRICT,
    CONSTRAINT fk_parking_records_vehicle
        FOREIGN KEY (vehicle_id)
        REFERENCES vehicles (vehicle_id)
        ON UPDATE CASCADE
        ON DELETE RESTRICT,
    CONSTRAINT fk_parking_records_reservation
        FOREIGN KEY (reservation_id)
        REFERENCES reservations (reservation_id)
        ON UPDATE CASCADE
        ON DELETE RESTRICT,
    CONSTRAINT fk_parking_records_slot
        FOREIGN KEY (slot_number)
        REFERENCES parking_slots (slot_number)
        ON UPDATE CASCADE
        ON DELETE RESTRICT,
    CONSTRAINT chk_parking_records_exit_time
        CHECK (exit_time IS NULL OR exit_time >= entry_time)
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS vehicle_reminders (
    reminder_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    vehicle_id VARCHAR(40) NOT NULL,
    owner_id VARCHAR(40) NOT NULL,
    plate_number VARCHAR(20) NOT NULL,
    message VARCHAR(1000) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    is_manual BOOLEAN NOT NULL DEFAULT FALSE,
    created_by VARCHAR(40) NULL,
    PRIMARY KEY (reminder_id),
    KEY ix_vehicle_reminders_owner_created (owner_id, created_at),
    KEY ix_vehicle_reminders_vehicle_created (vehicle_id, created_at),
    CONSTRAINT fk_vehicle_reminders_vehicle
        FOREIGN KEY (vehicle_id)
        REFERENCES vehicles (vehicle_id)
        ON UPDATE CASCADE
        ON DELETE RESTRICT,
    CONSTRAINT fk_vehicle_reminders_owner
        FOREIGN KEY (owner_id)
        REFERENCES user_accounts (user_id)
        ON UPDATE CASCADE
        ON DELETE RESTRICT,
    CONSTRAINT fk_vehicle_reminders_creator
        FOREIGN KEY (created_by)
        REFERENCES user_accounts (user_id)
        ON UPDATE CASCADE
        ON DELETE SET NULL
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS campus_map_landmarks (
    landmark_id VARCHAR(50) NOT NULL,
    x_coordinate DECIMAL(5, 4) NOT NULL,
    y_coordinate DECIMAL(5, 4) NOT NULL,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
        ON UPDATE CURRENT_TIMESTAMP(6),
    updated_by VARCHAR(40) NULL,
    PRIMARY KEY (landmark_id),
    CONSTRAINT fk_campus_map_landmarks_updater
        FOREIGN KEY (updated_by)
        REFERENCES user_accounts (user_id)
        ON UPDATE CASCADE
        ON DELETE SET NULL,
    CONSTRAINT chk_campus_map_landmarks_x
        CHECK (x_coordinate BETWEEN 0.1200 AND 0.8800),
    CONSTRAINT chk_campus_map_landmarks_y
        CHECK (y_coordinate BETWEEN 0.1200 AND 0.8800)
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS admin_activity_log (
    log_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    admin_id VARCHAR(40) NOT NULL,
    action VARCHAR(80) NOT NULL,
    target VARCHAR(150) NOT NULL,
    details VARCHAR(1000) NOT NULL DEFAULT '',
    status VARCHAR(255) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (log_id),
    KEY ix_admin_activity_log_created (created_at),
    KEY ix_admin_activity_log_admin_created (admin_id, created_at),
    CONSTRAINT fk_admin_activity_log_admin
        FOREIGN KEY (admin_id)
        REFERENCES user_accounts (user_id)
        ON UPDATE CASCADE
        ON DELETE RESTRICT
) ENGINE = InnoDB;
