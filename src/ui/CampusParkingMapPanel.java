package ui;

import model.ParkingRecord;
import model.ParkingSlot;
import model.Reservation;
import model.SchoolPersonnel;
import model.Student;
import model.UserType;
import model.Visitor;
import service.ParkingService;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Live, top-down campus parking plan. Renders a realistic aerial campus (academic buildings,
 * grandstand, lawns, trees, crosswalks, perimeter roads, internal lanes, direction arrows and
 * ENTRY/EXIT gates) with four distinct parking areas whose bays show real database status.
 * Slot data is loaded off the EDT via ParkingService and refreshed automatically. This is the
 * campus location guide, separate from the detailed Parking Lot Map.
 */
public final class CampusParkingMapPanel extends JPanel {

    private static final double MIN_ZOOM = 0.5;
    private static final double MAX_ZOOM = 2.5;
    private static final int BASE_W = 1400;
    private static final int BASE_H = 1000;

    private enum Status { AVAILABLE, OCCUPIED, RESERVED, INACTIVE }

    private final ParkingService service;
    private UserType role;
    private final CampusCanvas canvas = new CampusCanvas();
    private JScrollPane scroll;
    private Timer refreshTimer;
    private SwingWorker<List<SlotView>, Void> worker;
    private volatile List<SlotView> snapshot = new ArrayList<>();

    public CampusParkingMapPanel(ParkingService service) {
        this.service = service;
        setLayout(new BorderLayout(12, 12));
        setBackground(Theme.BACKGROUND);
        setBorder(BorderFactory.createEmptyBorder(18, 18, 18, 18));

        JPanel heading = new JPanel(new BorderLayout(12, 0));
        heading.setOpaque(false);
        JLabel title = new JLabel("Campus Parking Map");
        title.setFont(Theme.FONT_TITLE);
        title.setForeground(Theme.PRIMARY_NAVY);
        JLabel subtitle = new JLabel("Live top-down campus guide - buildings, roads, zones and real slot availability");
        subtitle.setFont(Theme.FONT_SUBTITLE);
        subtitle.setForeground(Theme.TEXT_MUTED);
        JPanel titleStack = new JPanel();
        titleStack.setOpaque(false);
        titleStack.setLayout(new BoxLayout(titleStack, BoxLayout.Y_AXIS));
        titleStack.add(title);
        titleStack.add(Box.createVerticalStrut(3));
        titleStack.add(subtitle);
        heading.add(titleStack, BorderLayout.CENTER);

        JPanel controls = new JPanel(new FlowLayout(FlowLayout.RIGHT, 7, 0));
        controls.setOpaque(false);
        JButton zoomOut = Theme.secondaryButton("-");
        zoomOut.setToolTipText("Zoom out");
        JButton zoomIn = Theme.secondaryButton("+");
        zoomIn.setToolTipText("Zoom in");
        JButton reset = Theme.secondaryButton("Reset");
        reset.setToolTipText("Reset zoom");
        JButton refresh = Theme.secondaryButton("Refresh");
        refresh.setToolTipText("Refresh now");
        controls.add(zoomOut);
        controls.add(zoomIn);
        controls.add(reset);
        controls.add(refresh);
        heading.add(controls, BorderLayout.EAST);

        scroll = new JScrollPane(canvas,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED);
        Theme.styleScrollPane(scroll);
        scroll.getVerticalScrollBar().setUnitIncrement(16);
        scroll.getHorizontalScrollBar().setUnitIncrement(16);
        canvas.setScroll(scroll);

        add(heading, BorderLayout.NORTH);
        add(buildMapCard(), BorderLayout.CENTER);

        zoomIn.addActionListener(e -> canvas.setZoom(canvas.getZoom() * 1.15));
        zoomOut.addActionListener(e -> canvas.setZoom(canvas.getZoom() / 1.15));
        reset.addActionListener(e -> canvas.setZoom(1.0));
        refresh.addActionListener(e -> loadData());

        setRole(service.getCurrentUser() == null ? null : service.getCurrentUser().getUserType());
    }

    /** Map card with the scrollable canvas and a floating bottom-left legend. */
    private JPanel buildMapCard() {
        final JPanel card = new JPanel(null) {
            @Override public void doLayout() {
                scroll.setBounds(0, 0, getWidth(), getHeight());
                legend.setBounds(10, getHeight() - legend.getPreferredSize().height - 10,
                        legend.getPreferredSize().width, legend.getPreferredSize().height);
            }
        };
        card.setOpaque(false);
        card.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        card.add(scroll);
        legend = buildLegend();
        card.add(legend);
        return card;
    }

    private JPanel legend;

    public void setRole(UserType role) {
        this.role = role;
        loadData();
        startRefresh();
    }

    private void startRefresh() {
        if (refreshTimer != null && refreshTimer.isRunning()) return;
        refreshTimer = new Timer(6000, e -> {
            if (service.getCurrentUser() == null) { stopRefresh(); return; }
            loadData();
        });
        refreshTimer.setRepeats(true);
        refreshTimer.start();
    }

    public void stopRefresh() {
        if (refreshTimer != null) { refreshTimer.stop(); refreshTimer = null; }
        if (worker != null && !worker.isDone()) worker.cancel(true);
    }

    private void loadData() {
        if (role == null || service.getCurrentUser() == null) { snapshot = new ArrayList<>(); canvas.refresh(); return; }
        if (worker != null && !worker.isDone()) return;
        worker = new SwingWorker<>() {
            @Override protected List<SlotView> doInBackground() {
                List<ParkingSlot> slots = service.getSlotsForUser(role);
                List<Reservation> reservations = service.getReservations();
                List<ParkingRecord> records = service.getRecords();
                Map<String, String> names = new HashMap<>();
                for (Student s : service.getStudents().values()) { names.put(s.getStudentId(), s.getName()); if (s.getUserId()!=null) names.put(s.getUserId(), s.getName()); }
                for (SchoolPersonnel p : service.getPersonnelMap().values()) { names.put(p.getPersonnelId(), p.getName()); if (p.getUserId()!=null) names.put(p.getUserId(), p.getName()); }
                if (service.getVisitors()!=null) for (Visitor v : service.getVisitors().values()) names.put(v.getVisitorId(), v.getName());
                List<SlotView> out = new ArrayList<>();
                for (ParkingSlot slot : slots) {
                    Status st;
                    if (!slot.isActive()) st = Status.INACTIVE;
                    else {
                        ParkingService.SlotStatus s = service.classifySlot(slot);
                        st = s == ParkingService.SlotStatus.AVAILABLE ? Status.AVAILABLE
                                : s == ParkingService.SlotStatus.RESERVED ? Status.RESERVED : Status.OCCUPIED;
                    }
                    String owner = null, plate = null;
                    if (st == Status.RESERVED) {
                        for (Reservation r : reservations) {
                            if (r.getSlotNumber()!=null && r.getSlotNumber().equalsIgnoreCase(slot.getSlotNumber())
                                    && ("Approved".equalsIgnoreCase(r.getStatus()) || "Arrived".equalsIgnoreCase(r.getStatus()))) {
                                owner = r.getRequesterName(); plate = r.getPlateNumber(); break;
                            }
                        }
                    }
                    if (owner == null && (st == Status.OCCUPIED || st == Status.RESERVED)) {
                        String id = slot.getAssignedStudentId()!=null ? slot.getAssignedStudentId()
                                : slot.getAssignedPersonnelId()!=null ? slot.getAssignedPersonnelId()
                                : slot.getAssignedVisitorId();
                        if (id != null) owner = names.getOrDefault(id, id);
                    }
                    if (plate == null && st == Status.OCCUPIED) {
                        for (ParkingRecord rec : records) {
                            if (rec.getSlotNumber()!=null && rec.getSlotNumber().equalsIgnoreCase(slot.getSlotNumber()) && rec.getExitTime()==null) {
                                plate = rec.getPlateNumberSnapshot(); break;
                            }
                        }
                    }
                    out.add(new SlotView(slot, st, owner, plate));
                }
                return out;
            }
            @Override protected void done() {
                try { snapshot = get(); } catch (Exception ex) { snapshot = new ArrayList<>(); }
                canvas.refresh();
            }
        };
        worker.execute();
    }

    private JPanel buildLegend() {
        JPanel legend = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 6));
        legend.setOpaque(true);
        legend.setBackground(new Color(255, 255, 255, 235));
        legend.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(Theme.BORDER_MEDIUM),
                BorderFactory.createEmptyBorder(4, 10, 4, 10)));
        legend.add(legendItem(Theme.STATUS_GREEN, "Available"));
        legend.add(legendItem(Theme.STATUS_RED, "Occupied"));
        legend.add(legendItem(Theme.STATUS_ORANGE, "Reserved"));
        legend.add(legendItem(new Color(148, 163, 184), "Inactive"));
        return legend;
    }

    private JPanel legendItem(Color color, String label) {
        JPanel item = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 0));
        item.setOpaque(false);
        JLabel swatch = new JLabel("  ");
        swatch.setOpaque(true);
        swatch.setBackground(color);
        swatch.setBorder(BorderFactory.createLineBorder(Theme.BORDER_MEDIUM));
        JLabel text = new JLabel(label);
        text.setFont(Theme.FONT_LABEL);
        text.setForeground(Theme.TEXT_DARK);
        item.add(swatch);
        item.add(text);
        return item;
    }

    private Color statusColor(Status st) {
        return switch (st) {
            case AVAILABLE -> Theme.STATUS_GREEN;
            case OCCUPIED -> Theme.STATUS_RED;
            case RESERVED -> Theme.STATUS_ORANGE;
            case INACTIVE -> new Color(148, 163, 184);
        };
    }

    private boolean isTwoWheeler(ParkingSlot slot) {
        String t = slot.getSlotType() == null ? "" : slot.getSlotType().toLowerCase(Locale.ROOT);
        return t.contains("motor") || t.contains("2-wheel") || t.contains("two");
    }

    private void openSlot(SlotView view) {
        if (view.status == Status.INACTIVE && role != UserType.PARKING_ADMINISTRATOR) return;
        Window w = SwingUtilities.getWindowAncestor(this);
        SlotDetailDialog dialog = new SlotDetailDialog(w instanceof Frame ? (Frame) w : null,
                service, view.slot, service.classifySlot(view.slot));
        dialog.setVisible(true);
        if (dialog.wasActionPerformed()) loadData();
    }

    private static final class SlotView {
        final ParkingSlot slot;
        final Status status;
        final String owner;
        final String plate;
        SlotView(ParkingSlot slot, Status status, String owner, String plate) {
            this.slot = slot; this.status = status; this.owner = owner; this.plate = plate;
        }
    }

    /** A parking area placed at a fixed campus location. */
    private static final class Area {
        final String key, title;
        final Color fill, accent;
        final int x, y, w, h, cols, bayW, bayH;
        final List<SlotView> slots = new ArrayList<>();
        Area(String key, String title, Color fill, Color accent, int x, int y, int w, int h, int cols, int bayW, int bayH) {
            this.key = key; this.title = title; this.fill = fill; this.accent = accent;
            this.x = x; this.y = y; this.w = w; this.h = h; this.cols = cols; this.bayW = bayW; this.bayH = bayH;
        }
    }

    private List<Area> buildAreas() {
        List<Area> areas = new ArrayList<>();
        Area s4 = new Area("s4", "Student 4-Wheeler Parking", new Color(219, 234, 254), new Color(96, 165, 250), 70, 110, 380, 300, 4, 74, 48);
        Area s2 = new Area("s2", "Student 2-Wheeler / Motorcycle", new Color(255, 237, 213), new Color(251, 146, 60), 70, 440, 380, 210, 6, 46, 48);
        Area pp = new Area("pp", "School Personnel (4-Wheeler)", new Color(224, 231, 255), new Color(129, 140, 248), 950, 110, 380, 300, 4, 74, 48);
        Area vi = new Area("vi", "Visitor Parking", new Color(254, 243, 199), new Color(251, 191, 36), 950, 720, 380, 190, 4, 74, 48);
        for (SlotView v : snapshot) {
            String z = v.slot.getZoneType();
            if (z.equalsIgnoreCase("Student")) (isTwoWheeler(v.slot) ? s2 : s4).slots.add(v);
            else if (z.equalsIgnoreCase("School Personnel")) pp.slots.add(v);
            else if (z.equalsIgnoreCase("Visitor")) vi.slots.add(v);
        }
        if (role == UserType.PARKING_ADMINISTRATOR || role == UserType.STUDENT) {
            if (!s4.slots.isEmpty()) areas.add(s4);
            if (!s2.slots.isEmpty()) areas.add(s2);
        }
        if (role == UserType.PARKING_ADMINISTRATOR || role == UserType.SCHOOL_PERSONNEL) {
            if (!pp.slots.isEmpty()) areas.add(pp);
        }
        if (role == UserType.PARKING_ADMINISTRATOR || role == UserType.VISITOR) {
            if (!vi.slots.isEmpty()) areas.add(vi);
        }
        return areas;
    }

    private final class CampusCanvas extends JPanel {
        private double zoom = 1.0;
        private JScrollPane scroll;
        private final List<Bay> bays = new ArrayList<>();
        private boolean dragging;
        private boolean movedEnough;
        private Point pressPoint;
        private Point dragStartScreen;
        private Point dragStartScroll;

        CampusCanvas() { setBackground(new Color(232, 240, 227)); MouseAdapter h = new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) {
                dragging = true; movedEnough = false; pressPoint = e.getPoint();
                dragStartScreen = new Point(e.getXOnScreen(), e.getYOnScreen());
                if (scroll != null) dragStartScroll = scroll.getViewport().getViewPosition();
            }
            @Override public void mouseDragged(MouseEvent e) {
                if (!dragging || scroll == null || dragStartScroll == null) return;
                int dx = e.getXOnScreen() - dragStartScreen.x, dy = e.getYOnScreen() - dragStartScreen.y;
                if (Math.abs(dx) > 6 || Math.abs(dy) > 6) movedEnough = true;
                if (!movedEnough) return;
                Dimension vs = scroll.getViewport().getViewSize(), ex = scroll.getViewport().getExtentSize();
                int maxX = Math.max(0, vs.width - ex.width), maxY = Math.max(0, vs.height - ex.height);
                scroll.getViewport().setViewPosition(new Point(
                        Math.max(0, Math.min(maxX, dragStartScroll.x - dx)),
                        Math.max(0, Math.min(maxY, dragStartScroll.y - dy))));
            }
            @Override public void mouseReleased(MouseEvent e) {
                boolean wasDrag = movedEnough; dragging = false;
                if (!wasDrag && pressPoint != null) { Bay hit = hitTest(pressPoint); if (hit != null) openSlot(hit.view); }
            }
            @Override public void mouseWheelMoved(MouseWheelEvent e) {
                setZoom(zoom * (e.getPreciseWheelRotation() < 0 ? 1.1 : 1.0 / 1.1));
            }
        }; addMouseListener(h); addMouseMotionListener(h); addMouseWheelListener(h); }

        void setScroll(JScrollPane s) { this.scroll = s; }
        double getZoom() { return zoom; }
        void setZoom(double z) {
            double c = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, z));
            if (Math.abs(c - zoom) < 0.001) return;
            zoom = c; revalidate(); repaint();
            if (scroll != null) { scroll.revalidate(); scroll.repaint(); }
        }
        void refresh() { revalidate(); repaint(); if (scroll != null) scroll.repaint(); }

        private int s(int v) { return (int) Math.round(v * zoom); }

        @Override public Dimension getPreferredSize() {
            return new Dimension(s(BASE_W), s(BASE_H));
        }

        @Override protected void paintComponent(Graphics graphics) {
            super.paintComponent(graphics);
            Graphics2D g = (Graphics2D) graphics.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            bays.clear();
            drawCampus(g);
            for (Area a : buildAreas()) drawArea(g, a);
            g.dispose();
        }

        private void drawCampus(Graphics2D g) {
            int w = s(BASE_W), h = s(BASE_H);
            // Lawn background
            g.setColor(new Color(232, 240, 227));
            g.fillRect(0, 0, w, h);
            g.setColor(new Color(214, 233, 205));
            g.fillRoundRect(s(50), s(50), s(1300), s(900), s(40), s(40));

            // Perimeter road
            g.setColor(new Color(190, 198, 208));
            g.setStroke(new BasicStroke(s(46)));
            g.drawRoundRect(s(50), s(50), s(1300), s(900), s(40), s(40));
            // Internal lanes
            g.fillRect(s(668), s(70), s(64), s(860));
            g.fillRect(s(70), s(660), s(1260), s(64));
            // Lane markings
            g.setColor(Color.WHITE);
            Stroke old = g.getStroke();
            g.setStroke(new BasicStroke(Math.max(1f, s(3)), BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 10f, new float[]{s(16), s(14)}, 0f));
            g.drawLine(s(700), s(80), s(700), s(920));
            g.drawLine(s(80), s(692), s(1320), s(692));
            g.setStroke(old);

            // Direction arrows
            g.setColor(new Color(90, 100, 115));
            arrow(g, s(700), s(300), true);
            arrow(g, s(700), s(560), false);
            arrow(g, s(400), s(692), false);
            arrow(g, s(1000), s(692), true);

            // Academic buildings
            building(g, 520, 120, 360, 170, "Academic Building");
            building(g, 520, 320, 360, 150, "Academic Building II");
            building(g, 560, 500, 280, 120, "Grandstand");

            // Trees
            int[][] trees = {{120,90},{300,90},{470,95},{900,95},{1250,95},{1300,300},{120,640},{300,640},{900,640},{1250,640},{1300,900},{120,900},{540,900},{900,900}};
            for (int[] t : trees) tree(g, t[0], t[1]);

            // Crosswalks
            crosswalk(g, 640, 120, true);
            crosswalk(g, 760, 320, true);
            crosswalk(g, 120, 640, false);
            crosswalk(g, 1180, 660, false);

            // Gates
            gate(g, 90, 930, "ENTRY", true);
            gate(g, 1310, 930, "EXIT", false);
        }

        private void building(Graphics2D g, int x, int y, int w, int h, String label) {
            g.setColor(new Color(0, 0, 0, 20));
            g.fillRoundRect(s(x + 3), s(y + 4), s(w), s(h), s(10), s(10));
            g.setColor(new Color(226, 232, 240));
            g.fillRoundRect(s(x), s(y), s(w), s(h), s(10), s(10));
            g.setColor(new Color(148, 163, 184));
            g.setStroke(new BasicStroke(1.5f));
            g.drawRoundRect(s(x), s(y), s(w), s(h), s(10), s(10));
            g.setColor(new Color(71, 85, 105));
            g.setFont(new Font("Segoe UI", Font.BOLD, Math.max(10, s(14))));
            drawCentered(g, label, s(x + w / 2), s(y + h / 2 + 5));
        }

        private void tree(Graphics2D g, int x, int y) {
            g.setColor(new Color(22, 101, 52));
            g.fillOval(s(x - 12), s(y - 12), s(24), s(24));
            g.setColor(new Color(134, 239, 172));
            g.fillOval(s(x - 8), s(y - 10), s(14), s(14));
        }

        private void crosswalk(Graphics2D g, int x, int y, boolean vertical) {
            g.setColor(Color.WHITE);
            for (int i = -2; i <= 2; i++) {
                if (vertical) g.fillRect(s(x + i * 10), s(y), s(6), s(40));
                else g.fillRect(s(x), s(y + i * 10), s(40), s(6));
            }
        }

        private void gate(Graphics2D g, int x, int y, String label, boolean entry) {
            g.setColor(entry ? new Color(22, 163, 74) : new Color(220, 38, 38));
            g.fillRect(s(x - 30), s(y - 6), s(60), s(12));
            g.setFont(new Font("Segoe UI", Font.BOLD, Math.max(10, s(14))));
            drawCentered(g, label, s(x), s(y - 14));
            arrow(g, s(x), s(y + (entry ? -26 : 26)), entry);
        }

        private void arrow(Graphics2D g, int cx, int cy, boolean down) {
            int sz = Math.max(4, s(9));
            Polygon p = new Polygon();
            p.addPoint(cx - sz, cy); p.addPoint(cx + sz, cy); p.addPoint(cx, cy + (down ? sz : -sz));
            g.fill(p);
        }

        private void drawArea(Graphics2D g, Area a) {
            int x = s(a.x), y = s(a.y), w = s(a.w), h = s(a.h);
            g.setColor(new Color(0, 0, 0, 20));
            g.fillRoundRect(x + 2, y + 3, w, h, s(14), s(14));
            g.setColor(Color.WHITE);
            g.fillRoundRect(x, y, w, h, s(14), s(14));
            g.setColor(a.accent);
            g.setStroke(new BasicStroke(1.5f));
            g.drawRoundRect(x, y, w, h, s(14), s(14));
            g.setColor(a.fill);
            g.fillRoundRect(x, y, w, s(30), s(14), s(14));
            g.setColor(a.accent.darker());
            g.setFont(new Font("Segoe UI", Font.BOLD, Math.max(10, s(13))));
            g.drawString(a.title, x + s(10), y + s(20));

            int col = 0, row = 0;
            for (SlotView v : a.slots) {
                int bx = x + s(8) + col * (s(a.bayW) + s(6));
                int by = y + s(38) + row * (s(a.bayH) + s(6));
                drawBay(g, v, bx, by, s(a.bayW), s(a.bayH), a.key.equals("s2"));
                bays.add(new Bay(bx, by, s(a.bayW), s(a.bayH), v));
                col++;
                if (col >= a.cols) { col = 0; row++; }
            }
        }

        private void drawBay(Graphics2D g, SlotView v, int x, int y, int w, int h, boolean compact) {
            Color base = statusColor(v.status);
            int arc = Math.max(4, s(8));
            g.setColor(base);
            g.fillRoundRect(x, y, w - 1, h - 1, arc, arc);
            g.setColor(base.darker());
            g.setStroke(new BasicStroke(1f));
            g.drawRoundRect(x, y, w - 1, h - 1, arc, arc);

            int cx = x + w / 2;
            g.setColor(Color.WHITE);
            g.setFont(new Font("Segoe UI", Font.BOLD, Math.max(9, s(compact ? 12 : 14))));
            drawCentered(g, v.slot.getSlotNumber(), cx, y + h * 2 / 3 - (compact ? s(2) : s(6)));
            g.setFont(new Font("Segoe UI", Font.BOLD, Math.max(7, s(9))));
            drawCentered(g, v.status.name(), cx, y + h * 2 / 3 + s(10));
            if (!compact && v.owner != null && v.status != Status.AVAILABLE) {
                g.setFont(new Font("Segoe UI", Font.PLAIN, Math.max(7, s(8))));
                drawCentered(g, trim("Owner: " + v.owner, 16), cx, y + h - s(6));
            }
        }

        private String trim(String s, int max) { return s.length() <= max ? s : s.substring(0, max - 1) + ".."; }

        private void drawCentered(Graphics2D g, String text, int x, int y) {
            FontMetrics m = g.getFontMetrics();
            g.drawString(text, x - m.stringWidth(text) / 2, y);
        }

        private Bay hitTest(Point p) {
            for (int i = bays.size() - 1; i >= 0; i--) {
                Bay b = bays.get(i);
                if (new Rectangle(b.x, b.y, b.w, b.h).contains(p)) return b;
            }
            return null;
        }
    }

    private static final class Bay {
        final int x, y, w, h;
        final SlotView view;
        Bay(int x, int y, int w, int h, SlotView view) { this.x = x; this.y = y; this.w = w; this.h = h; this.view = view; }
    }
}