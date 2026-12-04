package ui;

import model.ParkingRecord;
import model.ParkingSlot;
import model.Reservation;
import model.UserType;
import service.ParkingService;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Optional;

/**
 * Clean dialog showing parking slot details and context-sensitive actions.
 */
public final class SlotDetailDialog extends JDialog {

    private final ParkingService service;
    private final ParkingSlot slot;
    private final ParkingService.SlotStatus status;

    private boolean actionPerformed = false;

    public SlotDetailDialog(Frame owner, ParkingService service, ParkingSlot slot, ParkingService.SlotStatus status) {
        super(owner, "Slot Details — " + slot.getSlotNumber(), true);
        this.service = service;
        this.slot = slot;
        this.status = status;

        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setLayout(new BorderLayout());
        setBackground(Theme.CARD_WHITE);
        setMinimumSize(new Dimension(480, 520));
        setLocationRelativeTo(owner);

        buildUI();
        pack();
    }

    private void buildUI() {
        JPanel content = new JPanel();
        content.setLayout(new BoxLayout(content, BoxLayout.Y_AXIS));
        content.setBackground(Theme.CARD_WHITE);
        content.setBorder(new EmptyBorder(20, 24, 20, 24));

        // Header with status badge
        JPanel header = new JPanel(new BorderLayout(12, 0));
        header.setOpaque(false);
        header.setMaximumSize(new Dimension(Integer.MAX_VALUE, 60));

        JLabel slotIcon = new JLabel("🅿");
        slotIcon.setFont(new Font("Segoe UI Emoji", Font.PLAIN, 32));

        JPanel titleArea = new JPanel();
        titleArea.setLayout(new BoxLayout(titleArea, BoxLayout.Y_AXIS));
        titleArea.setOpaque(false);
        JLabel title = new JLabel("Slot " + slot.getSlotNumber());
        title.setFont(new Font("Segoe UI", Font.BOLD, 22));
        title.setForeground(Theme.TEXT_DARK);
        JLabel subtitle = new JLabel(slot.getSlotType() + "  •  " + slot.getZoneType() + " Zone");
        subtitle.setFont(Theme.FONT_SUBTITLE);
        subtitle.setForeground(Theme.TEXT_MUTED);
        titleArea.add(title);
        titleArea.add(subtitle);

        JLabel statusBadge = Theme.statusBadge(status.name());
        statusBadge.setFont(new Font("Segoe UI", Font.BOLD, 14));
        statusBadge.setBorder(new EmptyBorder(6, 14, 6, 14));

        header.add(slotIcon, BorderLayout.WEST);
        header.add(titleArea, BorderLayout.CENTER);
        header.add(statusBadge, BorderLayout.EAST);

        content.add(header);
        content.add(Box.createVerticalStrut(16));

        // Details section
        JPanel details = buildDetailsSection();
        content.add(details);
        content.add(Box.createVerticalStrut(20));

        // Actions section
        JPanel actions = buildActionsSection();
        content.add(actions);
        content.add(Box.createVerticalGlue());

        // Close button
        JButton closeBtn = Theme.secondaryButton("Close");
        closeBtn.addActionListener(e -> dispose());
        JPanel closePanel = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        closePanel.setOpaque(false);
        closePanel.add(closeBtn);
        content.add(closePanel);

        JScrollPane scroll = new JScrollPane(content);
        scroll.setBorder(null);
        scroll.getVerticalScrollBar().setUnitIncrement(16);
        Theme.styleScrollPane(scroll);
        add(scroll, BorderLayout.CENTER);
    }

    private JPanel buildDetailsSection() {
        JPanel section = Theme.roundedPanel();
        section.setLayout(new BorderLayout(12, 12));
        section.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(Theme.BORDER_LIGHT),
                new EmptyBorder(16, 18, 16, 18)));

        JLabel sectionTitle = new JLabel("Slot Information");
        sectionTitle.setFont(new Font("Segoe UI", Font.BOLD, 15));
        sectionTitle.setForeground(Theme.TEXT_DARK);
        section.add(sectionTitle, BorderLayout.NORTH);

        JPanel grid = new JPanel(new GridBagLayout());
        grid.setOpaque(false);
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.anchor = GridBagConstraints.WEST;
        gbc.insets = new Insets(6, 6, 6, 12);
        gbc.fill = GridBagConstraints.HORIZONTAL;

        int row = 0;
        addDetailRow(grid, gbc, row++, "Slot ID", slot.getSlotNumber());
        addDetailRow(grid, gbc, row++, "Zone", slot.getZoneType());
        addDetailRow(grid, gbc, row++, "Type", slot.getSlotType());
        addDetailRow(grid, gbc, row++, "Current Status", status.name());

        // Only show assignment/occupancy details when relevant
        if (status != ParkingService.SlotStatus.AVAILABLE) {
            String holder = getHolderDisplay();
            if (!"-".equals(holder)) {
                addDetailRow(grid, gbc, row++, "Assigned To", holder);
            }

            String vehicleInfo = getVehicleInfo();
            if (!"-".equals(vehicleInfo)) {
                addDetailRow(grid, gbc, row++, "Vehicle", vehicleInfo);
            }

            String entryTime = getEntryTime();
            if (entryTime != null) {
                addDetailRow(grid, gbc, row++, "Entry Time", entryTime);
            }

            String reservationInfo = getReservationInfo();
            if (reservationInfo != null) {
                addDetailRow(grid, gbc, row++, "Reservation", reservationInfo);
            }
        }

        section.add(grid, BorderLayout.CENTER);
        return section;
    }

    private void addDetailRow(JPanel panel, GridBagConstraints gbc, int row, String label, String value) {
        gbc.gridx = 0;
        gbc.gridy = row;
        gbc.weightx = 0.3;
        JLabel l = new JLabel(label);
        l.setFont(Theme.FONT_LABEL);
        l.setForeground(Theme.TEXT_MUTED);
        panel.add(l, gbc);

        gbc.gridx = 1;
        gbc.weightx = 0.7;
        JLabel v = new JLabel(value == null ? "-" : value);
        v.setFont(Theme.FONT_LABEL_BOLD);
        v.setForeground(Theme.TEXT_DARK);
        panel.add(v, gbc);
    }

    private String getHolderDisplay() {
        if (slot.getAssignedStudentId() != null && !slot.getAssignedStudentId().isEmpty()) {
            var students = service.getStudents();
            if (students.containsKey(slot.getAssignedStudentId())) {
                return students.get(slot.getAssignedStudentId()).getName() + " (Student: " + slot.getAssignedStudentId() + ")";
            }
            return "Student: " + slot.getAssignedStudentId();
        }
        if (slot.getAssignedPersonnelId() != null && !slot.getAssignedPersonnelId().isEmpty()) {
            var personnel = service.getPersonnelMap();
            if (personnel.containsKey(slot.getAssignedPersonnelId())) {
                return personnel.get(slot.getAssignedPersonnelId()).getName() + " (Personnel: " + slot.getAssignedPersonnelId() + ")";
            }
            return "Personnel: " + slot.getAssignedPersonnelId();
        }
        if (slot.getAssignedVisitorId() != null && !slot.getAssignedVisitorId().isEmpty()) {
            var visitors = service.getVisitors();
            if (visitors != null && visitors.containsKey(slot.getAssignedVisitorId())) {
                return visitors.get(slot.getAssignedVisitorId()).getName() + " (Visitor: " + slot.getAssignedVisitorId() + ")";
            }
            return "Visitor: " + slot.getAssignedVisitorId();
        }
        return "-";
    }

    private String getVehicleInfo() {
        if (slot.getAssignedReservationId() != null) {
            for (Reservation r : service.getReservations()) {
                if (r.getReservationId().equals(slot.getAssignedReservationId())) {
                    return r.getPlateNumber() + " — " + r.getVehicleType() + " (Reservation: " + r.getReservationId() + ")";
                }
            }
        }
        // Check parking record
        for (ParkingRecord rec : service.getRecords()) {
            if (rec.getSlotNumber().equals(slot.getSlotNumber()) && rec.getExitTime() == null) {
                return rec.getPlateNumberSnapshot() != null ? rec.getPlateNumberSnapshot() + " — " + rec.getVehicleId() : rec.getVehicleId();
            }
        }
        return "-";
    }

    private String getEntryTime() {
        for (ParkingRecord rec : service.getRecords()) {
            if (rec.getSlotNumber().equals(slot.getSlotNumber()) && rec.getExitTime() == null) {
                return rec.getFormattedEntryTime();
            }
        }
        return null;
    }

    private String getReservationInfo() {
        if (slot.getAssignedReservationId() != null) {
            for (Reservation r : service.getReservations()) {
                if (r.getReservationId().equals(slot.getAssignedReservationId())) {
                    StringBuilder sb = new StringBuilder(r.getReservationId());
                    sb.append(" — ").append(r.getStatus());
                    if (r.getStartDateTime() != null) sb.append(" (").append(r.getStartDateTime()).append(" to ").append(r.getEndDateTime()).append(")");
                    return sb.toString();
                }
            }
        }
        return null;
    }

    private JPanel buildActionsSection() {
        JPanel section = Theme.roundedPanel();
        section.setLayout(new BorderLayout(12, 12));
        section.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(Theme.BORDER_LIGHT),
                new EmptyBorder(16, 18, 16, 18)));

        JLabel sectionTitle = new JLabel("Available Actions");
        sectionTitle.setFont(new Font("Segoe UI", Font.BOLD, 15));
        sectionTitle.setForeground(Theme.TEXT_DARK);
        section.add(sectionTitle, BorderLayout.NORTH);

        JPanel actionsGrid = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 6));
        actionsGrid.setOpaque(false);

        switch (status) {
            case AVAILABLE -> {
                // Allow assignment for admin
                if (service.getCurrentUser() != null && service.getCurrentUser().getUserType() == UserType.PARKING_ADMINISTRATOR) {
                    JButton assignBtn = Theme.primaryButton("Assign Slot");
                    assignBtn.addActionListener(e -> handleAssignSlot());
                    actionsGrid.add(assignBtn);

                    JButton reserveBtn = Theme.secondaryButton("Reserve for Visitor");
                    reserveBtn.addActionListener(e -> handleReserveForVisitor());
                    actionsGrid.add(reserveBtn);
                }
            }
            case RESERVED -> {
                JButton viewReservationBtn = Theme.primaryButton("View Reservation Details");
                viewReservationBtn.addActionListener(e -> handleViewReservation());
                actionsGrid.add(viewReservationBtn);

                if (service.getCurrentUser() != null && service.getCurrentUser().getUserType() == UserType.PARKING_ADMINISTRATOR) {
                    JButton markArrivedBtn = Theme.primaryButton("Mark Arrived");
                    markArrivedBtn.addActionListener(e -> handleMarkArrived());
                    actionsGrid.add(markArrivedBtn);

                    JButton cancelReservationBtn = Theme.secondaryButton("Cancel Reservation");
                    cancelReservationBtn.addActionListener(e -> handleCancelReservation());
                    actionsGrid.add(cancelReservationBtn);
                }
            }
            case OCCUPIED -> {
                JButton viewDetailsBtn = Theme.primaryButton("View Parking Details");
                viewDetailsBtn.addActionListener(e -> handleViewParkingDetails());
                actionsGrid.add(viewDetailsBtn);

                if (service.getCurrentUser() != null && service.getCurrentUser().getUserType() == UserType.PARKING_ADMINISTRATOR) {
                    JButton recordExitBtn = Theme.primaryButton("Record Exit (Release Slot)");
                    recordExitBtn.addActionListener(e -> handleRecordExit());
                    actionsGrid.add(recordExitBtn);
                }
            }
        }

        section.add(actionsGrid, BorderLayout.CENTER);
        return section;
    }

    // Action handlers
    private void handleAssignSlot() {
        // Show assignment dialog with eligible users
        String[] userTypes = {"Student", "School Personnel"};
        JComboBox<String> typeBox = new JComboBox<>(userTypes);
        JComboBox<String> userBox = new JComboBox<>();
        JTextField vehicleBox = new JTextField(15);

        updateUserBox(typeBox, userBox);

        typeBox.addActionListener(e -> updateUserBox(typeBox, userBox));

        JPanel form = new JPanel(new GridLayout(0, 2, 8, 8));
        form.add(new JLabel("User Type:")); form.add(typeBox);
        form.add(new JLabel("User:")); form.add(userBox);
        form.add(new JLabel("Vehicle (optional):")); form.add(vehicleBox);

        int choice = JOptionPane.showConfirmDialog(this, form, "Assign Slot " + slot.getSlotNumber(), JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (choice != JOptionPane.OK_OPTION) return;

        String userId = getSelectedUserId(typeBox, userBox);
        if (userId == null) {
            JOptionPane.showMessageDialog(this, "Select a valid user.");
            return;
        }

        String vehicleId = vehicleBox.getText().trim().isEmpty() ? null : vehicleBox.getText().trim();
        String result = service.adminAssignSlot(slot.getSlotNumber(), userId, vehicleId);
        if ("OK".equals(result)) {
            actionPerformed = true;
            JOptionPane.showMessageDialog(this, "Slot assigned successfully.");
            dispose();
        } else {
            JOptionPane.showMessageDialog(this, result, "Assignment Failed", JOptionPane.WARNING_MESSAGE);
        }
    }

    private void updateUserBox(JComboBox<String> typeBox, JComboBox<String> userBox) {
        String type = (String) typeBox.getSelectedItem();
        userBox.removeAllItems();
        if ("Student".equals(type)) {
            for (var s : service.getStudents().values()) {
                userBox.addItem(s.getName() + " (" + s.getStudentId() + ")");
            }
        } else {
            for (var p : service.getPersonnelMap().values()) {
                userBox.addItem(p.getName() + " (" + p.getPersonnelId() + ")");
            }
        }
    }

    private String getSelectedUserId(JComboBox<String> typeBox, JComboBox<String> userBox) {
        String type = (String) typeBox.getSelectedItem();
        String selected = (String) userBox.getSelectedItem();
        if (selected == null) return null;
        String id = selected.substring(selected.lastIndexOf('(') + 1, selected.lastIndexOf(')'));
        return id;
    }

    private void handleReserveForVisitor() {
        // Show visitor reservation dialog
        JTextField name = new JTextField(20);
        JTextField plate = new JTextField(20);
        JComboBox<String> vehicleType = new JComboBox<>(new String[]{"Car", "Sedan", "SUV", "Van", "Motorcycle"});
        JTextField purpose = new JTextField(20);
        JTextField date = new JTextField(LocalDateTime.now().toLocalDate().plusDays(1).toString(), 15);
        JTextField start = new JTextField("09:00", 8);
        JTextField end = new JTextField("12:00", 8);

        JPanel form = new JPanel(new GridLayout(0, 2, 8, 8));
        form.add(new JLabel("Visitor Name:")); form.add(name);
        form.add(new JLabel("Plate Number:")); form.add(plate);
        form.add(new JLabel("Vehicle Type:")); form.add(vehicleType);
        form.add(new JLabel("Purpose:")); form.add(purpose);
        form.add(new JLabel("Date (yyyy-MM-dd):")); form.add(date);
        JPanel times = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        times.add(new JLabel("Start:")); times.add(start);
        times.add(new JLabel("End:")); times.add(end);
        form.add(new JLabel("Time:")); form.add(times);

        int choice = JOptionPane.showConfirmDialog(this, form, "Reserve Slot for Visitor", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (choice != JOptionPane.OK_OPTION) return;

        String result = service.submitVisitorReservation(name.getText(), plate.getText(),
                (String) vehicleType.getSelectedItem(), purpose.getText(), date.getText());
        if (!"OK".equals(result)) {
            JOptionPane.showMessageDialog(this, result, "Reservation Failed", JOptionPane.WARNING_MESSAGE);
            return;
        }

        // Now assign the slot
        String reservationId = service.getLatestVisitorReservationId(name.getText());
        if (reservationId != null) {
            result = service.assignAndApproveVisitorReservation(reservationId, slot.getSlotNumber(), start.getText(), end.getText());
            if ("OK".equals(result)) {
                actionPerformed = true;
                JOptionPane.showMessageDialog(this, "Visitor reservation created and slot assigned.");
                dispose();
            } else {
                JOptionPane.showMessageDialog(this, result, "Assignment Failed", JOptionPane.WARNING_MESSAGE);
            }
        }
    }

    private void handleViewReservation() {
        if (slot.getAssignedReservationId() == null) return;
        for (Reservation r : service.getReservations()) {
            if (r.getReservationId().equals(slot.getAssignedReservationId())) {
                showReservationDetails(r);
                return;
            }
        }
    }

    private void showReservationDetails(Reservation r) {
        StringBuilder sb = new StringBuilder();
        sb.append("Reservation ID: ").append(r.getReservationId()).append("\n");
        sb.append("Requester: ").append(r.getRequesterName()).append("\n");
        sb.append("Role: ").append(r.getRequesterRole().getLabel()).append("\n");
        sb.append("Plate: ").append(r.getPlateNumber()).append("\n");
        sb.append("Vehicle Type: ").append(r.getVehicleType()).append("\n");
        sb.append("Purpose: ").append(r.getVisitPurpose()).append("\n");
        sb.append("Requested Date: ").append(r.getRequestedDate()).append("\n");
        sb.append("Slot: ").append(r.getSlotNumber()).append("\n");
        sb.append("Time: ").append(r.getStartDateTime()).append(" to ").append(r.getEndDateTime()).append("\n");
        sb.append("Status: ").append(r.getStatus()).append("\n");
        if (!r.getRejectionReason().isBlank()) sb.append("Reason: ").append(r.getRejectionReason()).append("\n");

        JTextArea area = new JTextArea(sb.toString(), 14, 50);
        area.setEditable(false);
        area.setFont(new Font("Monospaced", Font.PLAIN, 12));
        area.setCaretPosition(0);
        JScrollPane scroll = new JScrollPane(area);
        Theme.styleScrollPane(scroll);
        JOptionPane.showMessageDialog(this, scroll, "Reservation Details", JOptionPane.INFORMATION_MESSAGE);
    }

    private void handleMarkArrived() {
        if (slot.getAssignedReservationId() == null) return;
        String result = service.markReservationArrived(slot.getAssignedReservationId());
        if ("OK".equals(result)) {
            actionPerformed = true;
            JOptionPane.showMessageDialog(this, "Arrival recorded. Slot is now occupied.");
            dispose();
        } else {
            JOptionPane.showMessageDialog(this, result, "Failed", JOptionPane.WARNING_MESSAGE);
        }
    }

    private void handleCancelReservation() {
        if (slot.getAssignedReservationId() == null) return;
        String reason = JOptionPane.showInputDialog(this, "Enter cancellation reason:", "Cancel Reservation", JOptionPane.QUESTION_MESSAGE);
        if (reason == null) return;
        String result = service.rejectReservation(slot.getAssignedReservationId(), reason);
        if ("OK".equals(result)) {
            actionPerformed = true;
            JOptionPane.showMessageDialog(this, "Reservation cancelled.");
            dispose();
        } else {
            JOptionPane.showMessageDialog(this, result, "Failed", JOptionPane.WARNING_MESSAGE);
        }
    }

    private void handleViewParkingDetails() {
        StringBuilder sb = new StringBuilder();
        sb.append("Slot: ").append(slot.getSlotNumber()).append("\n");
        sb.append("Status: Occupied\n");
        sb.append("Holder: ").append(getHolderDisplay()).append("\n");
        sb.append("Vehicle: ").append(getVehicleInfo()).append("\n");
        sb.append("Entry Time: ").append(getEntryTime() != null ? getEntryTime() : "Unknown").append("\n");

        JTextArea area = new JTextArea(sb.toString(), 10, 50);
        area.setEditable(false);
        area.setFont(new Font("Monospaced", Font.PLAIN, 12));
        area.setCaretPosition(0);
        JScrollPane scroll = new JScrollPane(area);
        Theme.styleScrollPane(scroll);
        JOptionPane.showMessageDialog(this, scroll, "Parking Details", JOptionPane.INFORMATION_MESSAGE);
    }

    private void handleRecordExit() {
        int confirm = JOptionPane.showConfirmDialog(this,
                "Record exit and release slot " + slot.getSlotNumber() + "?",
                "Confirm Exit", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE);
        if (confirm != JOptionPane.YES_OPTION) return;

        String result = service.releaseSlot(slot.getSlotNumber());
        if ("OK".equals(result)) {
            actionPerformed = true;
            JOptionPane.showMessageDialog(this, "Exit recorded. Slot is now available.");
            dispose();
        } else {
            JOptionPane.showMessageDialog(this, result, "Exit Failed", JOptionPane.WARNING_MESSAGE);
        }
    }

    public boolean wasActionPerformed() {
        return actionPerformed;
    }
}