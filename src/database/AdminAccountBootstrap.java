package database;

import security.PasswordHasher;

import javax.swing.*;
import java.awt.*;
import java.io.Console;
import java.sql.SQLException;
import java.util.Arrays;

/** Manually launched utility for provisioning the first database Administrator. */
public final class AdminAccountBootstrap {
    private AdminAccountBootstrap() { }

    public static void main(String[] args) {
        Console console = System.console();
        char[] password = null;
        char[] confirmation = null;
        try {
            AccountRepository repository = new AccountRepository();
            if (repository.administratorExists()) {
                System.out.println("A Parking Administrator already exists; no account was created.");
                return;
            }

            String username;
            String fullName;
            if (console == null) {
                if (GraphicsEnvironment.isHeadless()) {
                    System.err.println("Secure input is unavailable. Run this utility in an interactive terminal or desktop session.");
                    return;
                }
                username = JOptionPane.showInputDialog(null, "Administrator username:");
                fullName = JOptionPane.showInputDialog(null, "Administrator full name:");
                if (username == null || fullName == null) {
                    System.err.println("Administrator setup was cancelled.");
                    return;
                }
                char[][] enteredPasswords = promptPasswordsInDialog();
                if (enteredPasswords == null) {
                    System.err.println("Secure password input is unavailable or was cancelled.");
                    return;
                }
                password = enteredPasswords[0];
                confirmation = enteredPasswords[1];
            } else {
                username = console.readLine("Administrator username: ");
                fullName = console.readLine("Administrator full name: ");
                if (username == null || username.isBlank() || fullName == null || fullName.isBlank()) {
                    System.err.println("Username and full name are required.");
                    return;
                }
                password = console.readPassword("Administrator password: ");
                confirmation = console.readPassword("Confirm password: ");
                if (password == null || password.length == 0
                        || confirmation == null || confirmation.length == 0) {
                    if (password != null) Arrays.fill(password, '\0');
                    if (confirmation != null) Arrays.fill(confirmation, '\0');
                    char[][] enteredPasswords = promptPasswordsInDialog();
                    if (enteredPasswords == null) {
                        System.err.println("Secure password input is unavailable or was cancelled.");
                        return;
                    }
                    password = enteredPasswords[0];
                    confirmation = enteredPasswords[1];
                }
            }

            if (username == null || username.isBlank() || fullName == null || fullName.isBlank()) {
                System.err.println("Username and full name are required.");
                return;
            }
            if (password == null || password.length == 0
                    || confirmation == null || !Arrays.equals(password, confirmation)) {
                System.err.println("The password is empty or the confirmation does not match.");
                return;
            }

            String passwordHash = PasswordHasher.hash(new String(password));
            boolean created = repository.createBootstrapAdministrator(
                    AccountRepository.newId("ADM-"), username.trim(), passwordHash, fullName.trim());
            System.out.println(created
                    ? "Parking Administrator account created."
                    : "A Parking Administrator already exists; no account was created.");
        } catch (SQLException ex) {
            System.err.println("Administrator bootstrap failed: " + ex.getMessage());
        } finally {
            if (password != null) Arrays.fill(password, '\0');
            if (confirmation != null) Arrays.fill(confirmation, '\0');
        }
    }

    private static char[][] promptPasswordsInDialog() {
        if (GraphicsEnvironment.isHeadless()) return null;

        JPasswordField password = new JPasswordField(24);
        JPasswordField confirmation = new JPasswordField(24);
        JPanel fields = new JPanel(new GridLayout(0, 2, 8, 8));
        fields.add(new JLabel("Administrator password:"));
        fields.add(password);
        fields.add(new JLabel("Confirm password:"));
        fields.add(confirmation);

        int choice = JOptionPane.showConfirmDialog(null, fields,
                "Create Parking Administrator", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE);
        if (choice != JOptionPane.OK_OPTION) {
            password.setText("");
            confirmation.setText("");
            return null;
        }

        char[] entered = password.getPassword();
        char[] confirmed = confirmation.getPassword();
        password.setText("");
        confirmation.setText("");
        return new char[][]{entered, confirmed};
    }
}
