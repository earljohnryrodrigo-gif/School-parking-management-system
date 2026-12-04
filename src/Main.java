import service.ParkingService;
import database.DatabaseException;
import ui.DashboardPanel;
import ui.LoginPanel;
import ui.SignupPanel;

import javax.swing.*;
import java.awt.*;

public class Main {
    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            ui.Theme.installDefaults();
            ParkingService service;
            try {
                service = new ParkingService();
            } catch (DatabaseException ex) {
                JOptionPane.showMessageDialog(null, ex.getMessage(),
                        "Database Error", JOptionPane.ERROR_MESSAGE);
                return;
            }
            JFrame frame = new JFrame("Parking-ka-BOSS");
            frame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
            frame.setUndecorated(false);
            frame.addWindowListener(new java.awt.event.WindowAdapter() {
                @Override
                public void windowClosing(java.awt.event.WindowEvent event) {
                    for (Window window : Window.getWindows()) {
                        if (window != frame && window.isDisplayable()) window.dispose();
                    }
                    frame.dispose();
                    System.exit(0);
                }
            });
            frame.setSize(1120, 720);
            CardLayout cards = new CardLayout();
            JPanel root = new JPanel(cards);
            DashboardPanel[] dashboard = new DashboardPanel[1];
            Runnable showDashboard = () -> {
                dashboard[0].refreshAll();
                cards.show(root, "DASHBOARD");
            };
            Runnable showSignup = () -> cards.show(root, "SIGNUP");
            root.add(new SignupPanel(service, () -> cards.show(root, "LOGIN")), "SIGNUP");
            root.add(new LoginPanel(service, showSignup, showDashboard), "LOGIN");
            DashboardPanel mainDashboard = new DashboardPanel(service, () -> cards.show(root, "LOGIN"));
            dashboard[0] = mainDashboard;
            root.add(mainDashboard, "DASHBOARD");
            root.add(new LoginPanel(service, showSignup, showDashboard), "LOGIN");
            frame.add(root);
            //cards.show(root, "LOGIN");
            frame.setLocationRelativeTo(null);
            frame.setVisible(true);
        });
    }
}

