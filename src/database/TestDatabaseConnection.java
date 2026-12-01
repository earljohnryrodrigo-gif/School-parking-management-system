package database;

import java.sql.Connection;
import java.sql.SQLException;

public class TestDatabaseConnection {
    public static void main(String[] args) {
        try (Connection connection = DatabaseConnection.getConnection()) {
            if (connection.isValid(2)) {
                System.out.println("SUCCESS! Parking-ka-BOSS is connected!");
            }
        } catch (SQLException ex) {
            System.err.println("CONNECTION FAILED! " + ex.getMessage());
        }
    }
}