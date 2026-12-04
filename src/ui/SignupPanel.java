package ui;

import model.UserType;
import service.ParkingService;
import database.DatabaseException;

import javax.swing.*;
import java.awt.*;

/** Public Student and Visitor registration form. */
public final class SignupPanel extends JPanel {
    private static final long serialVersionUID = 1L;
    private transient final ParkingService service;
    private transient final Runnable onShowLogin;
    private final JPanel form = Theme.roundedPanel();
    private final JComboBox<UserType> registrationType =
            new JComboBox<>(new UserType[]{UserType.STUDENT, UserType.VISITOR});
    private final JTextField fullName = new JTextField();
    private final JTextField studentId = new JTextField();
    private final JTextField courseYear = new JTextField();
    private final JTextField contactInformation = new JTextField();
    private final JTextField username = new JTextField();
    private final JPasswordField password = new JPasswordField();
    private final JPasswordField confirmPassword = new JPasswordField();
    private final JComboBox<String> vehicleType = new JComboBox<>(new String[]{"Motorcycle", "Car"});
    private final JTextField plateNumber = new JTextField();
    private final JLabel error = new JLabel(" ");

    public SignupPanel(ParkingService service, Runnable onShowLogin) {
        this.service = service;
        this.onShowLogin = onShowLogin;

        setLayout(new BorderLayout());
        setBackground(Theme.BACKGROUND);
        add(new BrandPanel(), BorderLayout.WEST);

        JPanel right = new JPanel(new BorderLayout(0, 10));
        right.setBackground(Theme.CARD_WHITE);
        right.setBorder(BorderFactory.createEmptyBorder(20, 36, 20, 36));

        JLabel heading = new JLabel("Student Registration", SwingConstants.CENTER);
        heading.setFont(Theme.FONT_TITLE);
        heading.setForeground(Theme.PRIMARY_NAVY);
        right.add(heading, BorderLayout.NORTH);

        form.setLayout(new GridLayout(0, 2, 12, 8));
        form.setBorder(BorderFactory.createEmptyBorder(18, 22, 18, 22));
        styleInput(fullName);
        styleInput(studentId);
        styleInput(courseYear);
        styleInput(contactInformation);
        styleInput(username);
        Theme.stylePassword(password);
        Theme.stylePassword(confirmPassword);
        styleInput(plateNumber);
        vehicleType.setFont(Theme.FONT_LABEL);
        registrationType.setFont(Theme.FONT_LABEL);
        error.setForeground(Theme.STATUS_RED);
        error.setFont(Theme.FONT_LABEL);

        registrationType.addActionListener(event -> registrationTypeChanged(heading));
        refreshFields(heading);

        JScrollPane scroller = new JScrollPane(form);
        scroller.setBorder(BorderFactory.createEmptyBorder());
        scroller.getViewport().setBackground(Theme.CARD_WHITE);
        right.add(scroller, BorderLayout.CENTER);

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        actions.setOpaque(false);
        JButton back = Theme.secondaryButton("Back to Login");
        JButton submit = Theme.primaryButton("Submit Registration");
        back.addActionListener(event -> onShowLogin.run());
        submit.addActionListener(event -> submit());
        actions.add(back);
        actions.add(submit);
        right.add(actions, BorderLayout.SOUTH);
        add(right, BorderLayout.CENTER);
    }

    private void styleInput(JTextField field) {
        Theme.styleInput(field);
        field.setPreferredSize(new Dimension(220, 36));
    }

    private void registrationTypeChanged(JLabel heading) {
        UserType selectedType = (UserType) registrationType.getSelectedItem();
        if (selectedType == null) return;

        if (selectedType == UserType.STUDENT) {
            contactInformation.setText("");
        } else {
            studentId.setText("");
            courseYear.setText("");
            vehicleType.setSelectedIndex(0);
            plateNumber.setText("");
        }
        error.setText(" ");
        refreshFields(heading);
    }

    private void refreshFields(JLabel heading) {
        boolean student = registrationType.getSelectedItem() == UserType.STUDENT;
        heading.setText(student ? "Student Registration" : "Visitor Registration");
        form.removeAll();
        addField("Registration Type", registrationType);
        addField("Full Name", fullName);
        if (student) {
            addField("Student ID", studentId);
            addField("Course & Year", courseYear);
        } else {
            addField("Contact Information", contactInformation);
        }
        addField("Username", username);
        addField("Password", password);
        addField("Confirm Password", confirmPassword);
        if (student) {
            addField("Vehicle Type", vehicleType);
            addField("Plate Number", plateNumber);
        }
        addField("", error);
        form.revalidate();
        form.repaint();
    }

    private void addField(String label, JComponent component) {
        JLabel fieldLabel = new JLabel(label);
        fieldLabel.setFont(Theme.FONT_LABEL);
        fieldLabel.setForeground(Theme.TEXT_MUTED);
        form.add(fieldLabel);
        form.add(component);
    }

    private void submit() {
        UserType selectedType = (UserType) registrationType.getSelectedItem();
        boolean student = selectedType == UserType.STUDENT;
        String passwordText = new String(password.getPassword());
        String confirmation = new String(confirmPassword.getPassword());

        if (fullName.getText().isBlank() || username.getText().isBlank()
                || passwordText.isBlank() || confirmation.isBlank()) {
            showError("Complete all required fields.");
            return;
        }
        if (student && (studentId.getText().isBlank() || courseYear.getText().isBlank()
                || plateNumber.getText().isBlank() || vehicleType.getSelectedItem() == null)) {
            showError("Complete all required Student and vehicle fields.");
            return;
        }
        if (!student && contactInformation.getText().isBlank()) {
            showError("Enter your contact information.");
            return;
        }
        if (!passwordText.equals(confirmation)) {
            showError("Passwords do not match.");
            return;
        }

        String result;
        try {
            if (student) {
                result = service.submitStudentRegistration(fullName.getText(), studentId.getText(),
                        courseYear.getText(), username.getText(), passwordText,
                        String.valueOf(vehicleType.getSelectedItem()), plateNumber.getText());
            } else {
                result = service.submitVisitorRegistration(fullName.getText(), contactInformation.getText(),
                        username.getText(), passwordText);
            }
        } catch (DatabaseException ex) {
            showError(ex.getMessage());
            return;
        }
        if (!"OK".equals(result)) {
            showError(result);
            return;
        }

        if (student) {
            JOptionPane.showMessageDialog(this,
                    "Registration submitted! Please wait for the Parking Administrator to review and approve your registration before logging in.",
                    "Registration Submitted", JOptionPane.INFORMATION_MESSAGE);
        } else {
            JOptionPane.showMessageDialog(this,
                    "Visitor account created successfully. You can now log in.",
                    "Registration Submitted", JOptionPane.INFORMATION_MESSAGE);
        }
        onShowLogin.run();
    }

    private void showError(String message) {
        String safeMessage = message.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\n", "<br>");
        error.setText("<html>" + safeMessage + "</html>");
    }
}
