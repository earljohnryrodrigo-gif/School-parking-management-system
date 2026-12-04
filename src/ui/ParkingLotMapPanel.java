package ui;

import model.ParkingSlot;
import model.UserType;
import service.ParkingService;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Interactive visual parking lot map showing individual slot boxes with live status.
 * Supports zoom (buttons + mouse wheel), drag-to-pan, and full-screen expansion.
 * Separated into three tabs: Student Zone, School Personnel Zone, Visitor Zone.
 */
public final class ParkingLotMapPanel extends JPanel {

    private static final long serialVersionUID = 1L;

    private static final double MIN_ZOOM = 0.5;
    private static final double MAX_ZOOM = 2.5;
    private static final int BASE_CELL = 104;
    private static final int BASE_GAP = 8;
    private static final int COLS = 8;

    private transient final ParkingService service;
    private transient final Consumer<ParkingSlot> onSlotClick;
    private transient final Runnable onFullScreenToggle;

    private JTabbedPane zoneTabs;
    private transient final List<ZoneView> zoneViews = new ArrayList<>();

    private Timer autoRefreshTimer;
    private double zoom = 1.0;

    public ParkingLotMapPanel(ParkingService service, Consumer<ParkingSlot> onSlotClick) {
        this(service, onSlotClick, null);
    }

    public ParkingLotMapPanel(ParkingService service, Consumer<ParkingSlot> onSlotClick, Runnable onFullScreenToggle) {
        this.service = service;
        this.onSlotClick = onSlotClick;
        this.onFullScreenToggle = onFullScreenToggle;

        setLayout(new BorderLayout(12, 12));
        setBackground(Theme.BACKGROUND);
        setBorder(BorderFactory.createEmptyBorder(18, 18, 18, 18));

        buildUI();
        startAutoRefresh();
    }

    private void buildUI() {
        JPanel heading = new JPanel(new BorderLayout(12, 0));
        heading.setOpaque(false);
        JLabel mapIcon = new JLabel("🅿");
        mapIcon.setFont(new Font("Segoe UI Emoji", Font.PLAIN, 28));
        JLabel title = new JLabel("Parking Lot Map");
        title.setFont(Theme.FONT_TITLE);
        title.setForeground(Theme.PRIMARY_NAVY);
        JLabel subtitle = new JLabel("Live slot availability — click a slot for details and actions");
        subtitle.setFont(Theme.FONT_SUBTITLE);
        subtitle.setForeground(Theme.TEXT_MUTED);
        JPanel titleStack = new JPanel();
        titleStack.setOpaque(false);
        titleStack.setLayout(new BoxLayout(titleStack, BoxLayout.Y_AXIS));
        titleStack.add(title);
        titleStack.add(Box.createVerticalStrut(3));
        titleStack.add(subtitle);
        heading.add(mapIcon, BorderLayout.WEST);
        heading.add(titleStack, BorderLayout.CENTER);

        JPanel controls = new JPanel(new FlowLayout(FlowLayout.RIGHT, 7, 0));
        controls.setOpaque(false);
        JButton zoomOut = Theme.secondaryButton("−");
        zoomOut.setToolTipText("Zoom out");
        JButton zoomIn = Theme.secondaryButton("+");
        zoomIn.setToolTipText("Zoom in");
        JButton reset = Theme.secondaryButton("Reset");
        reset.setToolTipText("Reset zoom to 100%");
        JButton full = Theme.secondaryButton("⛶ Full Screen");
        full.setToolTipText("Toggle full-screen map");
        controls.add(zoomOut);
        controls.add(zoomIn);
        controls.add(reset);
        if (onFullScreenToggle != null) controls.add(full);
        heading.add(controls, BorderLayout.EAST);

        zoneTabs = new JTabbedPane();
        zoneTabs.setFont(Theme.FONT_LABEL_BOLD);
        zoneTabs.setBackground(Theme.CARD_WHITE);

        zoneViews.clear();
        zoneViews.add(buildZoneView("Student"));
        zoneViews.add(buildZoneView("School Personnel"));
        zoneViews.add(buildZoneView("Visitor"));

        zoneTabs.addTab("🎓 Student Zone", zoneViews.get(0));
        zoneTabs.addTab("👔 Personnel Zone", zoneViews.get(1));
        zoneTabs.addTab("🚗 Visitor Zone", zoneViews.get(2));

        JPanel mapCard = Theme.roundedPanel();
        mapCard.setLayout(new BorderLayout());
        mapCard.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        mapCard.add(zoneTabs, BorderLayout.CENTER);

        JPanel legend = buildLegend();

        add(heading, BorderLayout.NORTH);
        add(mapCard, BorderLayout.CENTER);
        add(legend, BorderLayout.SOUTH);

        zoomIn.addActionListener(e -> setZoom(zoom * 1.15));
        zoomOut.addActionListener(e -> setZoom(zoom / 1.15));
        reset.addActionListener(e -> setZoom(1.0));
        full.addActionListener(e -> {
            if (onFullScreenToggle != null) onFullScreenToggle.run();
        });
    }

    private ZoneView buildZoneView(String zoneType) {
        ZoneView view = new ZoneView(zoneType);
        JScrollPane scroll = new JScrollPane(view);
        Theme.styleScrollPane(scroll);
        scroll.getViewport().setBackground(Theme.CARD_WHITE);
        view.setScrollPane(scroll);
        return view;
    }

    private JPanel buildLegend() {
        JPanel legend = Theme.roundedPanel();
        legend.setLayout(new FlowLayout(FlowLayout.LEFT, 18, 4));
        legend.add(legendItem(Theme.STATUS_GREEN, "Available"));
        legend.add(legendItem(Theme.STATUS_RED, "Occupied"));
        legend.add(legendItem(Theme.STATUS_ORANGE, "Reserved"));
        legend.add(legendItem(new Color(148, 163, 184), "Inactive"));
        return legend;
    }

    private JPanel legendItem(Color color, String label) {
        JPanel item = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        item.setOpaque(false);
        JLabel swatch = new JLabel("  ");
        swatch.setOpaque(true);
        swatch.setBackground(color);
        swatch.setBorder(BorderFactory.createLineBorder(Theme.BORDER_MEDIUM));
        JLabel text = new JLabel(label);
        text.setFont(Theme.FONT_LABEL);
        text.setForeground(Theme.TEXT_MUTED);
        item.add(swatch);
        item.add(text);
        return item;
    }

    /** Applies a new zoom level (clamped) and refreshes every zone. */
    public void setZoom(double newZoom) {
        double clamped = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, newZoom));
        if (Math.abs(clamped - zoom) < 0.001) return;
        this.zoom = clamped;
        for (ZoneView view : zoneViews) {
            view.rebuildLayout();
        }
    }

    public double getZoom() {
        return zoom;
    }

    public void refreshAllZones() {
        for (ZoneView view : zoneViews) {
            view.reloadSlots();
        }
    }

    private void startAutoRefresh() {
        if (autoRefreshTimer != null && autoRefreshTimer.isRunning()) return;
        autoRefreshTimer = new Timer(8000, e -> {
            if (service.getCurrentUser() != null &&
                    service.getCurrentUser().getUserType() == UserType.PARKING_ADMINISTRATOR) {
                refreshAllZones();
            }
        });
        autoRefreshTimer.setRepeats(true);
        autoRefreshTimer.start();
    }

    public void stopAutoRefresh() {
        if (autoRefreshTimer != null) {
            autoRefreshTimer.stop();
            autoRefreshTimer = null;
        }
    }

    private Color getStatusColor(ParkingService.SlotStatus status) {
        return switch (status) {
            case AVAILABLE -> Theme.STATUS_GREEN;
            case OCCUPIED -> Theme.STATUS_RED;
            case RESERVED -> Theme.STATUS_ORANGE;
        };
    }

    /**
     * A single zone rendered as a grid of slot cells. Slots are painted directly (not child
     * components) so that zoom, pan and hit-testing stay accurate at every scale.
     */
    private final class ZoneView extends JPanel {
        private static final long serialVersionUID = 1L;
        private final String zoneType;
        private transient final List<ParkingSlot> slots = new ArrayList<>();
        private JScrollPane scrollPane;

        private boolean dragging;
        private boolean movedEnough;
        private Point pressPoint;
        private Point dragStartScreen;
        private Point dragStartScroll;

        ZoneView(String zoneType) {
            this.zoneType = zoneType;
            setBackground(Theme.CARD_WHITE);
            setOpaque(true);
            MouseAdapter handler = new MouseAdapter() {
                @Override public void mousePressed(MouseEvent e) {
                    dragging = true;
                    movedEnough = false;
                    pressPoint = e.getPoint();
                    dragStartScreen = new Point(e.getXOnScreen(), e.getYOnScreen());
                    if (scrollPane != null) dragStartScroll = scrollPane.getViewport().getViewPosition();
                }
                @Override public void mouseDragged(MouseEvent e) {
                    if (!dragging || scrollPane == null || dragStartScroll == null) return;
                    int dx = e.getXOnScreen() - dragStartScreen.x;
                    int dy = e.getYOnScreen() - dragStartScreen.y;
                    if (Math.abs(dx) > 6 || Math.abs(dy) > 6) movedEnough = true;
                    if (!movedEnough) return;
                    Dimension viewSize = scrollPane.getViewport().getViewSize();
                    Dimension extent = scrollPane.getViewport().getExtentSize();
                    int maxX = Math.max(0, viewSize.width - extent.width);
                    int maxY = Math.max(0, viewSize.height - extent.height);
                    int x = Math.max(0, Math.min(maxX, dragStartScroll.x - dx));
                    int y = Math.max(0, Math.min(maxY, dragStartScroll.y - dy));
                    scrollPane.getViewport().setViewPosition(new Point(x, y));
                }
                @Override public void mouseReleased(MouseEvent e) {
                    boolean wasDrag = movedEnough;
                    dragging = false;
                    if (!wasDrag && pressPoint != null) {
                        ParkingSlot hit = hitTest(pressPoint);
                        if (hit != null && onSlotClick != null) onSlotClick.accept(hit);
                    }
                }
                @Override public void mouseWheelMoved(MouseWheelEvent e) {
                    double factor = e.getPreciseWheelRotation() < 0 ? 1.1 : 1.0 / 1.1;
                    setZoom(zoom * factor);
                }
            };
            addMouseListener(handler);
            addMouseMotionListener(handler);
            addMouseWheelListener(handler);
        }

        void setScrollPane(JScrollPane scroll) {
            this.scrollPane = scroll;
        }

        void reloadSlots() {
            slots.clear();
            slots.addAll(service.getSlotsForAdministratorZone(zoneType));
            rebuildLayout();
        }

        void rebuildLayout() {
            revalidate();
            repaint();
            if (scrollPane != null) {
                scrollPane.revalidate();
                scrollPane.repaint();
            }
        }

        private int cell() { return (int) Math.round(BASE_CELL * zoom); }
        private int gap() { return (int) Math.round(BASE_GAP * zoom); }

        private int columns() { return COLS; }

        private int rows() {
            int visible = 0;
            for (ParkingSlot s : slots) if (s.isActive()) visible++;
            return Math.max(1, (visible + columns() - 1) / columns());
        }

        @Override public Dimension getPreferredSize() {
            int c = cell(), g = gap();
            int w = g + columns() * (c + g);
            int h = g + rows() * (c + g);
            return new Dimension(w, h);
        }

        @Override protected void paintComponent(Graphics graphics) {
            super.paintComponent(graphics);
            Graphics2D g = (Graphics2D) graphics.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

            int c = cell(), gap = gap();
            int col = 0, row = 0;
            for (ParkingSlot slot : slots) {
                if (!slot.isActive()) continue;
                int x = gap + col * (c + gap);
                int y = gap + row * (c + gap);
                drawSlot(g, slot, x, y, c);
                col++;
                if (col >= columns()) { col = 0; row++; }
            }
            g.dispose();
        }

        private void drawSlot(Graphics2D g, ParkingSlot slot, int x, int y, int size) {
            ParkingService.SlotStatus status = service.classifySlot(slot);
            Color base = getStatusColor(status);

            int arc = Math.max(8, (int) (14 * zoom));
            g.setColor(new Color(0, 0, 0, 30));
            g.fillRoundRect(x + 2, y + 3, size - 4, size - 4, arc, arc);

            GradientPaint gradient = new GradientPaint(x, y, base.brighter(), x, y + size, base.darker());
            g.setPaint(gradient);
            g.fillRoundRect(x, y, size - 1, size - 1, arc, arc);
            g.setColor(base.darker());
            g.setStroke(new BasicStroke(1.5f));
            g.drawRoundRect(x, y, size - 1, size - 1, arc, arc);

            int cx = x + size / 2;
            g.setFont(new Font("Segoe UI", Font.BOLD, Math.max(11, (int) (16 * zoom))));
            g.setColor(Color.WHITE);
            drawCentered(g, slot.getSlotNumber(), cx, y + size * 30 / 100);

            g.setFont(new Font("Segoe UI", Font.PLAIN, Math.max(8, (int) (10 * zoom))));
            g.setColor(new Color(255, 255, 255, 200));
            drawCentered(g, slot.getSlotType(), cx, y + size * 50 / 100);

            g.setFont(new Font("Segoe UI", Font.BOLD, Math.max(8, (int) (10 * zoom))));
            g.setColor(Color.WHITE);
            drawCentered(g, status.name(), cx, y + size * 72 / 100);
        }

        private void drawCentered(Graphics2D g, String text, int x, int y) {
            FontMetrics metrics = g.getFontMetrics();
            g.drawString(text, x - metrics.stringWidth(text) / 2, y);
        }

        private ParkingSlot hitTest(Point point) {
            int c = cell(), gap = gap();
            int col = 0, row = 0;
            for (ParkingSlot slot : slots) {
                if (!slot.isActive()) continue;
                int x = gap + col * (c + gap);
                int y = gap + row * (c + gap);
                if (new Rectangle(x, y, c, c).contains(point)) return slot;
                col++;
                if (col >= columns()) { col = 0; row++; }
            }
            return null;
        }
    }
}