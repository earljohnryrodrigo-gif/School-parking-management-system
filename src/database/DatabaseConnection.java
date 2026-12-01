package database;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

public final class DatabaseConnection {
    private static final String URL_VARIABLE = "PARKING_DB_URL";
    private static final String USER_VARIABLE = "PARKING_DB_USER";
    private static final String PASSWORD_VARIABLE = "PARKING_DB_PASSWORD";

    private DatabaseConnection() { }

    public static Connection getConnection() throws SQLException {
        String url = requiredEnvironmentVariable(URL_VARIABLE, true);
        String user = requiredEnvironmentVariable(USER_VARIABLE, true);
        String password = requiredEnvironmentVariable(PASSWORD_VARIABLE, false);

        try {
            return DriverManager.getConnection(url, user, password);
        } catch (SQLException ex) {
            throw new SQLException("Unable to connect to the Parking-ka-BOSS database.", ex);
        }
    }

    private static String requiredEnvironmentVariable(String name, boolean trim) throws SQLException {
        String value = System.getenv(name);
        if (value == null || (trim ? value.trim().isEmpty() : value.isEmpty())) {
            throw new SQLException("Required database environment variable is not set: " + name);
        }
        return trim ? value.trim() : value;
    }
}
