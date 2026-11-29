package database;

public final class DatabaseException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public DatabaseException(String message, Throwable cause) {
        super(message, cause);
    }

    public boolean isDuplicateKey() {
        Throwable cause = getCause();
        while (cause != null) {
            if (cause instanceof java.sql.SQLException sqlException
                    && sqlException.getErrorCode() == 1062) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }
}
