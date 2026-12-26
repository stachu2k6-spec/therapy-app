package com.example.demo.infrastructure;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.logging.Logger;

import com.example.demo.infrastructure.IsolationPolicy.Endpoint;

final class VerifiedDataSource implements DataSource, AutoCloseable {
    record Identity(String database, String role, int serverVersionNum, String clusterId) {
        boolean complete() {
            return database != null && !database.isBlank() && role != null && !role.isBlank()
                    && serverVersionNum > 0 && clusterId != null && !clusterId.isBlank();
        }
    }

    @FunctionalInterface
    interface ConnectionFactory {
        // Bound to one fixture role. Open a fresh connection using only the supplied endpoint.
        Connection open(Endpoint endpoint) throws SQLException;
    }

    @FunctionalInterface
    interface IdentityReader {
        // Read from this connection using privileges available to the configured role.
        Identity read(Connection connection) throws SQLException;
    }

    private final IsolationPolicy policy;
    private final Identity expected;
    private final ConnectionFactory factory;
    private final IdentityReader reader;
    private boolean closed;

    VerifiedDataSource(IsolationPolicy policy, Identity expected, ConnectionFactory factory, IdentityReader reader) {
        this.policy = policy;
        this.expected = expected;
        this.factory = factory;
        this.reader = reader;
    }

    @Override
    public synchronized Connection getConnection() throws SQLException {
        if (closed) {
            throw new SQLException("Fixture closed");
        }
        if (policy == null || expected == null || !expected.complete() || factory == null || reader == null) {
            throw new SQLException("Incomplete fixture configuration");
        }

        Connection connection = null;
        String failure = "Endpoint verification failed";
        try {
            Endpoint endpoint = policy.verify();
            failure = "Connection creation failed";
            connection = factory.open(endpoint);
            if (connection == null) {
                throw new SQLException();
            }
            failure = "Database identity query failed";
            Identity actual = reader.read(connection);
            if (!expected.equals(actual)) {
                failure = "Database identity mismatch";
                throw new SQLException();
            }
            return connection;
        } catch (SQLException | RuntimeException cause) {
            SQLException rejected = sanitized(failure, cause);
            if (connection != null) {
                try {
                    connection.close();
                } catch (SQLException | RuntimeException cleanup) {
                    rejected.addSuppressed(sanitized("Connection cleanup failed", cleanup));
                }
            }
            throw rejected;
        }
    }

    // Driver messages, chained exceptions and suppressed messages can contain connection details.
    private static SQLException sanitized(String message, Exception cause) {
        String state = cause instanceof SQLException sql ? sql.getSQLState() : null;
        if (state != null && !state.matches("[A-Z0-9]{5}")) {
            state = null;
        }
        SQLException safe = new SQLException(message, state,
                cause instanceof SQLException sql ? sql.getErrorCode() : 0);
        safe.setStackTrace(cause.getStackTrace());
        return safe;
    }

    @Override
    public synchronized void close() {
        closed = true;
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        throw new SQLException("Caller credentials forbidden");
    }

    @Override
    public boolean isWrapperFor(Class<?> type) {
        return type != null && type.isInstance(this);
    }

    @Override
    public <T> T unwrap(Class<T> type) throws SQLException {
        if (isWrapperFor(type)) {
            return type.cast(this);
        }
        throw new SQLException("Delegate access forbidden");
    }

    @Override public PrintWriter getLogWriter() { return null; }
    @Override public int getLoginTimeout() { return 0; }
    @Override public void setLogWriter(PrintWriter writer) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setLoginTimeout(int seconds) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
}
