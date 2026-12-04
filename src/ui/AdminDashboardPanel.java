package ui;

import model.AdminActivityLog;
import model.ParkingRecord;
import model.ParkingSlot;
import model.Reservation;
import model.UserType;
import model.Vehicle;
import service.ParkingService;

import javax.swing.*;
import javax.swing.table.*;
import java.awt.*;
import java.awt.event.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.List;
import java.util.function.Consumer;

/**
 * Modern Admin Dashboard with KPI cards, interactive parking map, activity tables, and live updates.
 */
public final class AdminDashboardPanel extends JPanel {

    private final ParkingService service;
    private final Runnable onLogout;

    private final JLabel dateTimeLabel = new JLabel();
    private final JLabel statusInfoLabel = new JLabel("Live monitoring ready");

    // KPI Cards
    private JPanel kpiCardsPanel;
    private JLabel totalCapacityCard;
    private JLabel availableSlotsCard;
    private JLabel occupiedSlotsCard;
    private JLabel activeVehiclesCard;

    // Parking Lot Map
    private ParkingLotMapPanel parkingLotMapPanel;
    private JPanel mapCard;
    private JPanel mapSection;
    private JPanel mapHost;
    private JPanel normalView;
    private JPanel fullScreenView;
    private JPanel centerPanel;
    private CardLayout centerCard;
    private boolean fullScreen;

    // Activity Tables
    private final DefaultTableModel entryExitActivityModel = new DefaultTableModel(
            new String[]{"Date & Time", "Owner Name", "Plate Number", "User Role", "Slot ID", "Activity Type", "Status"}, 0
    ) {
        @Override public boolean isCellEditable(int row, int column) { return false; }
    };
    private final DefaultTableModel adminActivityModel = new DefaultTableModel(
            new String[]{"Date & Time", "Admin Action", "Target", "Details", "Status"}, 0
    ) {
        @Override public boolean isCellEditable(int row, int column) { return false; }
    };
    private JTable entryExitActivityTable;
    private JTable adminActivityTable;

    // Filters
    private JTextField activitySearchField;
    private JComboBox<String> activityRoleFilter;
    private JComboBox<String> activityTypeFilter;

    // Refresh
    private javax.swing.Timer dashboardRefreshTimer;
    private javax.swing.Timer dateTimeTimer;
    private SwingWorker<DashboardData, Void> currentRefreshWorker;

    public AdminDashboardPanel(ParkingService service, Runnable onLogout) {
        this.service = service;
        this.onLogout = onLogout;

        Theme.installDefaults();
        setLayout(new BorderLayout(0, 0));
        setBackground(Theme.BACKGROUND);
        setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 0));

        JPanel topSection = new JPanel(new BorderLayout(0, 12));
        topSection.setOpaque(false);
        topSection.add(buildToolbarHeader(), BorderLayout.NORTH);

        // KPI Cards (kept in a single row with a fixed height so the map cannot push them out of view)
        kpiCardsPanel = new JPanel(new GridLayout(1, 4, 16, 0));
        kpiCardsPanel.setOpaque(false);
        kpiCardsPanel.setPreferredSize(new Dimension(0, 96));
        topSection.add(kpiCardsPanel, BorderLayout.CENTER);
        topSection.setPreferredSize(new Dimension(0, 168));
        topSection.setMinimumSize(new Dimension(0, 168));
        topSection.setMaximumSize(new Dimension(Integer.MAX_VALUE, 168));

        // Normal view: a vertical stack (KPI row, capped map, activity tables) that scrolls as a whole.
        normalView = new JPanel();
        normalView.setLayout(new BoxLayout(normalView, BoxLayout.Y_AXIS));
        normalView.setOpaque(false);
        normalView.add(topSection);
        normalView.add(Box.createVerticalStrut(8));

        mapSection = buildMapPanel();
        mapSection.setPreferredSize(new Dimension(0, 300));
        mapSection.setMinimumSize(new Dimension(0, 300));
        mapSection.setMaximumSize(new Dimension(Integer.MAX_VALUE, 300));
        normalView.add(mapSection);
        normalView.add(Box.createVerticalStrut(8));

        JPanel activityPanel = buildActivityPanel();
        activityPanel.setPreferredSize(new Dimension(0, 300));
        activityPanel.setMinimumSize(new Dimension(0, 300));
        normalView.add(activityPanel);

        // Wrap the whole normal dashboard in a vertical scroll pane (sidebar lives outside this panel).
        JScrollPane normalScroll = new JScrollPane(normalView,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        Theme.styleScrollPane(normalScroll);
        normalScroll.getVerticalScrollBar().setUnitIncrement(16);

        // Full-screen view: only the interactive map fills the workspace
        mapHost = new JPanel(new BorderLayout());
        mapHost.setOpaque(false);
        fullScreenView = new JPanel(new BorderLayout(0, 0));
        fullScreenView.setOpaque(false);
        fullScreenView.add(buildFullScreenBar(), BorderLayout.NORTH);
        fullScreenView.add(mapHost, BorderLayout.CENTER);

        centerCard = new CardLayout();
        centerPanel = new JPanel(centerCard);
        centerPanel.add(normalScroll, "normal");
        centerPanel.add(fullScreenView, "fullscreen");

        add(centerPanel, BorderLayout.CENTER);
    }

    private JPanel buildFullScreenBar() {
        JPanel bar = new JPanel(new BorderLayout(12, 0));
        bar.setOpaque(false);
        bar.setBorder(BorderFactory.createEmptyBorder(10, 16, 10, 16));

        JLabel title = new JLabel("Full-Screen Parking Map");
        title.setFont(new Font("Segoe UI", Font.BOLD, 18));
        title.setForeground(Theme.PRIMARY_NAVY);

        JButton exitBtn = Theme.primaryButton("← Exit Full Screen");
        exitBtn.addActionListener(e -> toggleFullScreen());

        bar.add(title, BorderLayout.WEST);
        bar.add(exitBtn, BorderLayout.EAST);
        return bar;
    }

    /** Toggles between the normal dashboard layout and the full-screen map. */
    public void toggleFullScreen() {
        if (centerCard == null) return;
        if (!fullScreen) {
            if (mapCard != null && parkingLotMapPanel != null) {
                mapCard.remove(parkingLotMapPanel);
            }
            mapHost.removeAll();
            mapHost.add(parkingLotMapPanel, BorderLayout.CENTER);
            fullScreen = true;
            centerCard.show(centerPanel, "fullscreen");
        } else {
            mapHost.remove(parkingLotMapPanel);
            if (mapCard != null && parkingLotMapPanel != null) {
                mapCard.add(parkingLotMapPanel, BorderLayout.CENTER);
            }
            fullScreen = false;
            centerCard.show(centerPanel, "normal");
        }
        centerPanel.revalidate();
        centerPanel.repaint();
    }

    private JPanel buildToolbarHeader() {
        JPanel header = new JPanel(new BorderLayout(12, 0));
        header.setOpaque(false);

        JPanel left = new JPanel();
        left.setLayout(new BoxLayout(left, BoxLayout.Y_AXIS));
        left.setOpaque(false);
        JLabel title = new JLabel("Campus Parking Monitoring System");
        title.setForeground(Theme.PRIMARY_NAVY);
        title.setFont(new Font("Segoe UI", Font.BOLD, 20));
        JLabel subtitle = new JLabel("Real-time zone occupancy, slot map, and administrator audit logs");
        subtitle.setForeground(Theme.TEXT_MUTED);
        subtitle.setFont(Theme.FONT_SUBTITLE);
        left.add(title);
        left.add(Box.createVerticalStrut(2));
        left.add(subtitle);

        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 12, 0));
        right.setOpaque(false);

        statusInfoLabel.setForeground(Theme.TEXT_MUTED);
        statusInfoLabel.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        right.add(statusInfoLabel);

        dateTimeLabel.setForeground(Theme.PRIMARY_NAVY);
        dateTimeLabel.setFont(new Font("Segoe UI", Font.BOLD, 14));
        right.add(dateTimeLabel);

        JButton refreshBtn = Theme.iconButton("⟳", "Refresh dashboard now");
        refreshBtn.setBorder(BorderFactory.createLineBorder(Theme.BORDER_LIGHT));
        refreshBtn.addActionListener(e -> refreshAllData());
        right.add(refreshBtn);

        header.add(left, BorderLayout.WEST);
        header.add(right, BorderLayout.EAST);
        return header;
    }

    private JPanel buildMapPanel() {
        JPanel panel = new JPanel(new BorderLayout(12, 12));
        panel.setBackground(Theme.BACKGROUND);
        panel.setBorder(BorderFactory.createEmptyBorder(8, 0, 8, 0));

        parkingLotMapPanel = new ParkingLotMapPanel(service, this::showSlotDetails, this::toggleFullScreen);
        mapCard = Theme.roundedPanel();
        mapCard.setLayout(new BorderLayout());
        mapCard.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        mapCard.add(parkingLotMapPanel, BorderLayout.CENTER);

        JPanel heading = new JPanel(new BorderLayout(12, 0));
        heading.setOpaque(false);
        JLabel mapIcon = new JLabel("🅿");
        mapIcon.setFont(new Font("Segoe UI Emoji", Font.PLAIN, 24));
        JLabel title = new JLabel("Parking Lot Map");
        title.setFont(new Font("Segoe UI", Font.BOLD, 18));
        title.setForeground(Theme.PRIMARY_NAVY);
        JLabel subtitle = new JLabel("Live slot availability — click a slot for details and actions");
        subtitle.setFont(Theme.FONT_SUBTITLE);
        subtitle.setForeground(Theme.TEXT_MUTED);
        JPanel titleStack = new JPanel();
        titleStack.setOpaque(false);
        titleStack.setLayout(new BoxLayout(titleStack, BoxLayout.Y_AXIS));
        titleStack.add(title);
        titleStack.add(Box.createVerticalStrut(2));
        titleStack.add(subtitle);
        heading.add(mapIcon, BorderLayout.WEST);
        heading.add(titleStack, BorderLayout.CENTER);

        panel.add(heading, BorderLayout.NORTH);
        panel.add(mapCard, BorderLayout.CENTER);
        return panel;
    }

    private JPanel buildActivityPanel() {
        JPanel panel = new JPanel(new BorderLayout(12, 12));
        panel.setBackground(Theme.BACKGROUND);
        panel.setBorder(BorderFactory.createEmptyBorder(8, 0, 8, 0));

        // Tabbed pane for activity tables
        JTabbedPane activityTabs = new JTabbedPane();
        activityTabs.setFont(Theme.FONT_LABEL_BOLD);
        activityTabs.setBackground(Theme.CARD_WHITE);

        // Entry/Exit Activity Table
        JPanel activityPanel = new JPanel(new BorderLayout(8, 8));
        activityPanel.setBackground(Theme.BACKGROUND);
        activityPanel.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));

        JPanel activityHeader = new JPanel(new BorderLayout(12, 0));
        activityHeader.setOpaque(false);
        JLabel activityIcon = new JLabel("📋");
        activityIcon.setFont(new Font("Segoe UI Emoji", Font.PLAIN, 24));
        JLabel activityTitle = new JLabel("Entry & Exit Activity");
        activityTitle.setFont(new Font("Segoe UI", Font.BOLD, 18));
        activityTitle.setForeground(Theme.PRIMARY_NAVY);
        JPanel activityTitleStack = new JPanel();
        activityTitleStack.setOpaque(false);
        activityTitleStack.setLayout(new BoxLayout(activityTitleStack, BoxLayout.Y_AXIS));
        activityTitleStack.add(activityTitle);
        activityTitleStack.add(new JLabel("Real-time parking entry and exit records"));
        activityTitleStack.getComponent(1).setFont(Theme.FONT_SUBTITLE);
        activityTitleStack.getComponent(1).setForeground(Theme.TEXT_MUTED);
        activityHeader.add(activityIcon, BorderLayout.WEST);
        activityHeader.add(activityTitleStack, BorderLayout.CENTER);

        // Filter toolbar
        JPanel filterToolbar = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        filterToolbar.setOpaque(false);
        activitySearchField = new JTextField(20);
        activitySearchField.setToolTipText("Search by name, plate, slot, or activity...");
        Theme.styleInput(activitySearchField);
        activitySearchField.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { filterActivityTable(); }
            @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { filterActivityTable(); }
            @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { filterActivityTable(); }
        });

        activityRoleFilter = new JComboBox<>(new String[]{"All Roles", "Student", "School Personnel", "Visitor", "Administrator"});
        activityRoleFilter.setFont(Theme.FONT_LABEL);
        activityRoleFilter.addActionListener(e -> filterActivityTable());

        activityTypeFilter = new JComboBox<>(new String[]{"All Activities", "Entry", "Exit", "Reservation", "Assignment", "Release"});
        activityTypeFilter.setFont(Theme.FONT_LABEL);
        activityTypeFilter.addActionListener(e -> filterActivityTable());

        filterToolbar.add(new JLabel("🔍 Search:"));
        filterToolbar.add(activitySearchField);
        filterToolbar.add(Box.createHorizontalStrut(8));
        filterToolbar.add(new JLabel("Role:"));
        filterToolbar.add(activityRoleFilter);
        filterToolbar.add(Box.createHorizontalStrut(8));
        filterToolbar.add(new JLabel("Type:"));
        filterToolbar.add(activityTypeFilter);

        activityHeader.add(filterToolbar, BorderLayout.EAST);
        activityPanel.add(activityHeader, BorderLayout.NORTH);

        entryExitActivityTable = new JTable(entryExitActivityModel);
        entryExitActivityTable.setRowHeight(32);
        entryExitActivityTable.getTableHeader().setFont(Theme.FONT_TABLE_HEADER);
        entryExitActivityTable.getTableHeader().setBackground(new Color(248, 250, 252));
        entryExitActivityTable.getTableHeader().setForeground(Theme.TEXT_MUTED);
        entryExitActivityTable.getTableHeader().setReorderingAllowed(false);
        entryExitActivityTable.getTableHeader().setPreferredSize(new Dimension(0, 38));
        entryExitActivityTable.getTableHeader().setBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.BORDER_LIGHT));
        entryExitActivityTable.setFont(Theme.FONT_TABLE_CELL);
        entryExitActivityTable.setIntercellSpacing(new Dimension(0, 0));
        entryExitActivityTable.setSelectionBackground(new Color(219, 234, 254));
        entryExitActivityTable.setSelectionForeground(Theme.TEXT_DARK);
        entryExitActivityTable.setFillsViewportHeight(true);
        entryExitActivityTable.setShowHorizontalLines(true);
        entryExitActivityTable.setGridColor(Theme.BACKGROUND);
        entryExitActivityTable.setBorder(BorderFactory.createEmptyBorder(2, 4, 2, 4));
        entryExitActivityTable.setDefaultRenderer(Object.class, new ActivityTableCellRenderer());

        int[] activityColumnWidths = {160, 150, 120, 100, 80, 110, 100};
        for (int i = 0; i < activityColumnWidths.length && i < entryExitActivityTable.getColumnCount(); i++) {
            entryExitActivityTable.getColumnModel().getColumn(i).setPreferredWidth(activityColumnWidths[i]);
        }

        JScrollPane activityScroll = new JScrollPane(entryExitActivityTable);
        Theme.styleScrollPane(activityScroll);
        activityScroll.setPreferredSize(new Dimension(0, 180));
        activityScroll.setMinimumSize(new Dimension(0, 140));
        activityPanel.add(activityScroll, BorderLayout.CENTER);

        activityTabs.addTab("📋 Entry/Exit Activity", activityPanel);

        // Administrative Activity Log Table
        JPanel adminLogPanel = new JPanel(new BorderLayout(8, 8));
        adminLogPanel.setBackground(Theme.BACKGROUND);
        adminLogPanel.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));

        JPanel adminHeader = new JPanel(new BorderLayout(12, 0));
        adminHeader.setOpaque(false);
        JLabel adminIcon = new JLabel("🛡");
        adminIcon.setFont(new Font("Segoe UI Emoji", Font.PLAIN, 24));
        JLabel adminTitle = new JLabel("Administrative Activity Log");
        adminTitle.setFont(new Font("Segoe UI", Font.BOLD, 18));
        adminTitle.setForeground(Theme.PRIMARY_NAVY);
        JPanel adminTitleStack = new JPanel();
        adminTitleStack.setOpaque(false);
        adminTitleStack.setLayout(new BoxLayout(adminTitleStack, BoxLayout.Y_AXIS));
        adminTitleStack.add(adminTitle);
        adminTitleStack.add(new JLabel("Recent administrator actions and decisions"));
        adminTitleStack.getComponent(1).setFont(Theme.FONT_SUBTITLE);
        adminTitleStack.getComponent(1).setForeground(Theme.TEXT_MUTED);
        adminHeader.add(adminIcon, BorderLayout.WEST);
        adminHeader.add(adminTitleStack, BorderLayout.CENTER);
        adminLogPanel.add(adminHeader, BorderLayout.NORTH);

        adminActivityTable = new JTable(adminActivityModel);
        adminActivityTable.setRowHeight(32);
        adminActivityTable.getTableHeader().setFont(Theme.FONT_TABLE_HEADER);
        adminActivityTable.getTableHeader().setBackground(new Color(248, 250, 252));
        adminActivityTable.getTableHeader().setForeground(Theme.TEXT_MUTED);
        adminActivityTable.getTableHeader().setReorderingAllowed(false);
        adminActivityTable.getTableHeader().setPreferredSize(new Dimension(0, 38));
        adminActivityTable.getTableHeader().setBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.BORDER_LIGHT));
        adminActivityTable.setFont(Theme.FONT_TABLE_CELL);
        adminActivityTable.setIntercellSpacing(new Dimension(0, 0));
        adminActivityTable.setSelectionBackground(new Color(219, 234, 254));
        adminActivityTable.setSelectionForeground(Theme.TEXT_DARK);
        adminActivityTable.setFillsViewportHeight(true);
        adminActivityTable.setShowHorizontalLines(true);
        adminActivityTable.setGridColor(Theme.BACKGROUND);
        adminActivityTable.setBorder(BorderFactory.createEmptyBorder(2, 4, 2, 4));
        adminActivityTable.setDefaultRenderer(Object.class, new ActivityTableCellRenderer());

        int[] adminColumnWidths = {160, 180, 150, 300, 100};
        for (int i = 0; i < adminColumnWidths.length && i < adminActivityTable.getColumnCount(); i++) {
            adminActivityTable.getColumnModel().getColumn(i).setPreferredWidth(adminColumnWidths[i]);
        }

        JScrollPane adminScroll = new JScrollPane(adminActivityTable);
        Theme.styleScrollPane(adminScroll);
        adminScroll.setPreferredSize(new Dimension(0, 180));
        adminScroll.setMinimumSize(new Dimension(0, 140));
        adminLogPanel.add(adminScroll, BorderLayout.CENTER);

        activityTabs.addTab("🛡 Admin Activity Log", adminLogPanel);

        panel.add(activityTabs, BorderLayout.CENTER);
        panel.setMinimumSize(new Dimension(0, 240));
        return panel;
    }

    public void ensureTimersRunning() {
        if (dateTimeTimer == null || !dateTimeTimer.isRunning()) {
            startDateTimeUpdater();
        }
        if (dashboardRefreshTimer == null || !dashboardRefreshTimer.isRunning()) {
            startDashboardRefresh();
        }
    }

    private void startDateTimeUpdater() {
        if (dateTimeTimer != null) dateTimeTimer.stop();
        dateTimeTimer = new javax.swing.Timer(1000, e -> updateDateTime());
        dateTimeTimer.start();
        updateDateTime();
    }

    private void updateDateTime() {
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy  |  HH:mm:ss");
        dateTimeLabel.setText(LocalDateTime.now().format(fmt));
    }

    private void startDashboardRefresh() {
        if (dashboardRefreshTimer != null) dashboardRefreshTimer.stop();
        dashboardRefreshTimer = new javax.swing.Timer(7000, e -> {
            if (service.getCurrentUser() != null &&
                    service.getCurrentUser().getUserType() == UserType.PARKING_ADMINISTRATOR) {
                refreshAllData();
            }
        });
        dashboardRefreshTimer.setRepeats(true);
        dashboardRefreshTimer.start();
    }

    public void stopDashboardRefresh() {
        if (dashboardRefreshTimer != null) {
            dashboardRefreshTimer.stop();
            dashboardRefreshTimer = null;
        }
        if (dateTimeTimer != null) {
            dateTimeTimer.stop();
            dateTimeTimer = null;
        }
        if (currentRefreshWorker != null && !currentRefreshWorker.isDone()) {
            currentRefreshWorker.cancel(true);
        }
        if (parkingLotMapPanel != null) {
            parkingLotMapPanel.stopAutoRefresh();
        }
    }

    public void refreshAllData() {
        if (currentRefreshWorker != null && !currentRefreshWorker.isDone()) {
            currentRefreshWorker.cancel(true);
        }
        currentRefreshWorker = new DashboardRefreshWorker();
        currentRefreshWorker.execute();
    }

    private class DashboardRefreshWorker extends SwingWorker<DashboardData, Void> {
        @Override
        protected DashboardData doInBackground() {
            try {
                DashboardData data = new DashboardData();

                // KPI data
                ParkingService.SlotSummary slotSummary = service.getSlotSummary(UserType.PARKING_ADMINISTRATOR);
                data.totalSlots = slotSummary.getTotal();
                data.availableSlots = slotSummary.getAvailable();
                data.occupiedSlots = slotSummary.getOccupied();
                data.reservedSlots = slotSummary.getReserved();

                // Active vehicles (approved and unexpired)
                int activeVehicles = 0;
                for (Vehicle v : service.getVehicles()) {
                    if (v.isApprovedAndValid()) activeVehicles++;
                }
                data.activeVehicles = activeVehicles;
                data.occupancyPercentage = data.totalSlots > 0
                        ? (int) Math.round((double) (data.occupiedSlots + data.reservedSlots) * 100.0 / data.totalSlots)
                        : 0;

                // Zone slots
                data.studentSlots = new ArrayList<>(service.getSlotsForAdministratorZone("Student"));
                data.personnelSlots = new ArrayList<>(service.getSlotsForAdministratorZone("School Personnel"));
                data.visitorSlots = new ArrayList<>(service.getSlotsForAdministratorZone("Visitor"));

                // Entry/Exit activity (recent 200 records)
                List<ParkingRecord> records = service.getRecords();
                data.entryExitActivity = records.stream()
                        .sorted((a, b) -> {
                            LocalDateTime ta = a.getEntryTime() != null ? a.getEntryTime() : LocalDateTime.MIN;
                            LocalDateTime tb = b.getEntryTime() != null ? b.getEntryTime() : LocalDateTime.MIN;
                            return tb.compareTo(ta); // newest first
                        })
                        .limit(200)
                        .toList();

                // Admin activity log
                data.adminActivity = service.getAdminActivityLog(100);

                return data;
            } catch (Exception ex) {
                ex.printStackTrace();
                return null;
            }
        }

        @Override
        protected void done() {
            try {
                DashboardData data = get();
                if (data == null) {
                    statusInfoLabel.setText("Status: Refresh failed");
                    return;
                }
                applyDashboardData(data);
                statusInfoLabel.setText("Status: Updated at " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")));
            } catch (Exception ex) {
                ex.printStackTrace();
                statusInfoLabel.setText("Status: Refresh error");
            }
        }
    }

    private void applyDashboardData(DashboardData data) {
        // Update KPI cards
        updateKPICards(data);

        // Update parking lot map
        if (parkingLotMapPanel != null) {
            parkingLotMapPanel.refreshAllZones();
        }

        // Update entry/exit activity table
        entryExitActivityModel.setRowCount(0);
        DateTimeFormatter activityFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        for (ParkingRecord rec : data.entryExitActivity) {
            String ownerName = rec.getPlateNumberSnapshot() != null ? rec.getPlateNumberSnapshot() : rec.getVehicleId();
            String role = rec.getUserType() != null ? rec.getUserType().getLabel() : "Unknown";
            String activityType = rec.getExitTime() != null ? "Exit" : "Entry";
            String status = rec.getExitTime() != null ? "Completed" : "Active";
            entryExitActivityModel.addRow(new Object[]{
                    rec.getEntryTime() != null ? rec.getEntryTime().format(activityFmt) : "-",
                    ownerName,
                    rec.getPlateNumberSnapshot() != null ? rec.getPlateNumberSnapshot() : "-",
                    role,
                    rec.getSlotNumber(),
                    activityType,
                    status
            });
        }
        filterActivityTable();

        // Update admin activity log table
        adminActivityModel.setRowCount(0);
        DateTimeFormatter adminFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        for (AdminActivityLog log : data.adminActivity) {
            adminActivityModel.addRow(new Object[]{
                    log.timestamp != null ? log.timestamp.format(adminFmt) : "-",
                    log.action,
                    log.target,
                    log.details,
                    log.status
            });
        }
    }

    private void updateKPICards(DashboardData data) {
        kpiCardsPanel.removeAll();

        kpiCardsPanel.add(Theme.statCard("Total Capacity", String.valueOf(data.totalSlots), Theme.PRIMARY_BLUE));
        kpiCardsPanel.add(Theme.statCard("Available Slots", String.valueOf(data.availableSlots), Theme.STATUS_GREEN));

        String occupiedText = data.occupiedSlots + " (" + data.occupancyPercentage + "%)";
        kpiCardsPanel.add(Theme.statCard("Occupied Slots", occupiedText, Theme.STATUS_RED));
        kpiCardsPanel.add(Theme.statCard("Active Registered Vehicles", String.valueOf(data.activeVehicles), Theme.PRIMARY_NAVY));

        kpiCardsPanel.revalidate();
        kpiCardsPanel.repaint();
    }

    private void filterActivityTable() {
        String query = activitySearchField.getText().trim().toLowerCase(Locale.ROOT);
        String roleFilter = (String) activityRoleFilter.getSelectedItem();
        String typeFilter = (String) activityTypeFilter.getSelectedItem();

        TableRowSorter<DefaultTableModel> sorter = new TableRowSorter<>(entryExitActivityModel);
        entryExitActivityTable.setRowSorter(sorter);

        List<RowFilter<DefaultTableModel, Object>> filters = new ArrayList<>();

        if (!query.isEmpty()) {
            filters.add(RowFilter.regexFilter("(?i)" + java.util.regex.Pattern.quote(query)));
        }
        if (!"All Roles".equals(roleFilter)) {
            filters.add(RowFilter.regexFilter("^" + java.util.regex.Pattern.quote(roleFilter) + "$", 3));
        }
        if (!"All Activities".equals(typeFilter)) {
            filters.add(RowFilter.regexFilter("^" + java.util.regex.Pattern.quote(typeFilter) + "$", 5));
        }

        sorter.setRowFilter(filters.isEmpty() ? null : RowFilter.andFilter(filters));
    }

    private void showSlotDetails(ParkingSlot slot) {
        ParkingService.SlotStatus status = service.classifySlot(slot);
        SlotDetailDialog dialog = new SlotDetailDialog((Frame) SwingUtilities.getWindowAncestor(this), service, slot, status);
        dialog.setVisible(true);
        if (dialog.wasActionPerformed()) {
            refreshAllData();
        }
    }

    // Data holder class
    private static class DashboardData {
        int totalSlots;
        int availableSlots;
        int occupiedSlots;
        int reservedSlots;
        int activeVehicles;
        int occupancyPercentage;
        List<ParkingSlot> studentSlots = new ArrayList<>();
        List<ParkingSlot> personnelSlots = new ArrayList<>();
        List<ParkingSlot> visitorSlots = new ArrayList<>();
        List<ParkingRecord> entryExitActivity = new ArrayList<>();
        List<model.AdminActivityLog> adminActivity = new ArrayList<>();
    }

    // Custom renderers
    private static class ActivityTableCellRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable table, Object value,
                boolean isSelected, boolean hasFocus, int row, int column) {
            Component c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);

            if (!isSelected) {
                c.setBackground(row % 2 == 0 ? Theme.CARD_WHITE : new Color(248, 250, 252));
            }

            if (value instanceof String && column >= 0) {
                String text = value.toString().trim();
                if (text.equalsIgnoreCase("Entry") || text.equalsIgnoreCase("Available") || text.equalsIgnoreCase("Approved") || text.equalsIgnoreCase("Completed")) {
                    c.setForeground(Theme.STATUS_GREEN);
                    c.setFont(Theme.FONT_LABEL_BOLD);
                } else if (text.equalsIgnoreCase("Exit") || text.equalsIgnoreCase("Occupied") || text.equalsIgnoreCase("Active")) {
                    c.setForeground(Theme.PRIMARY_BLUE);
                    c.setFont(Theme.FONT_LABEL_BOLD);
                } else if (text.equalsIgnoreCase("Reserved") || text.equalsIgnoreCase("Pending") || text.equalsIgnoreCase("Assignment")) {
                    c.setForeground(Theme.STATUS_ORANGE);
                    c.setFont(Theme.FONT_LABEL_BOLD);
                } else if (text.equalsIgnoreCase("Rejected") || text.equalsIgnoreCase("Release")) {
                    c.setForeground(Theme.STATUS_RED);
                    c.setFont(Theme.FONT_LABEL_BOLD);
                } else {
                    c.setForeground(Theme.TEXT_DARK);
                    c.setFont(Theme.FONT_TABLE_CELL);
                }
            } else {
                c.setForeground(Theme.TEXT_DARK);
                c.setFont(Theme.FONT_TABLE_CELL);
            }
            return c;
        }
    }
}