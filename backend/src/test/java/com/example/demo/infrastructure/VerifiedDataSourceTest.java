package com.example.demo.infrastructure;

import com.example.demo.infrastructure.IsolationPolicy.Inspector;
import com.example.demo.infrastructure.VerifiedDataSource.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.stream.Stream;

import static com.example.demo.infrastructure.IsolationPolicyTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VerifiedDataSourceTest {
    private static final Identity EXPECTED = new Identity("db", "runtime", 160001, "cluster");
    private final Inspector inspector = mock(Inspector.class);
    private final ConnectionFactory factory = mock(ConnectionFactory.class);
    private final IdentityReader reader = mock(IdentityReader.class);
    private final Connection connection = mock(Connection.class);
    private final IsolationPolicy policy = new IsolationPolicy(OWNER, inspector, List::of);
    private final VerifiedDataSource source = new VerifiedDataSource(policy, EXPECTED, factory, reader);

    @Test
    void verifiesBeforeEveryOpenAndBeforeReturning() throws SQLException {
        Connection second = mock(Connection.class);
        when(inspector.inspect()).thenReturn(VALID);
        when(factory.open(LOCAL)).thenReturn(connection, second);
        when(reader.read(connection)).thenReturn(EXPECTED);
        when(reader.read(second)).thenReturn(EXPECTED);

        assertSame(connection, source.getConnection());
        assertSame(second, source.getConnection());
        var order = inOrder(inspector, factory, reader);
        for (Connection current : List.of(connection, second)) {
            order.verify(inspector).inspect();
            order.verify(factory).open(LOCAL);
            order.verify(reader).read(current);
            verify(current, never()).close();
        }
    }

    static Stream<Identity> incomplete() {
        return Stream.of(null, new Identity(null, "runtime", 160001, "cluster"),
                new Identity("db", " ", 160001, "cluster"),
                new Identity("db", "runtime", 0, "cluster"),
                new Identity("db", "runtime", 160001, null));
    }

    @ParameterizedTest
    @MethodSource("incomplete")
    void requiresCompleteExpectedIdentity(Identity expected) {
        var invalid = new VerifiedDataSource(policy, expected, factory, reader);
        assertThrows(SQLException.class, invalid::getConnection);
        verifyNoInteractions(inspector, factory, reader);
    }

    @Test
    void factoryFailurePreservesSqlMetadataWithoutDriverText() throws SQLException {
        when(inspector.inspect()).thenReturn(VALID);
        when(factory.open(LOCAL)).thenThrow(new SQLException("sensitive", "08001", 17));
        SQLException failure = assertThrows(SQLException.class, source::getConnection);
        assertEquals("Connection creation failed", failure.getMessage());
        assertEquals("08001", failure.getSQLState());
        assertEquals(17, failure.getErrorCode());
        assertNull(failure.getCause());
        verifyNoInteractions(reader);
    }

    @Test
    void failsClosedWhenInspectionThrows() throws SQLException {
        when(inspector.inspect()).thenThrow(new SQLException("sensitive"));
        SQLException failure = assertThrows(SQLException.class, source::getConnection);
        assertEquals("Endpoint verification failed", failure.getMessage());
        verifyNoInteractions(factory, reader);
    }

    static Stream<Identity> mismatches() {
        return Stream.of(null, new Identity("other", "runtime", 160001, "cluster"),
                new Identity("db", "admin", 160001, "cluster"),
                new Identity("db", "runtime", 160002, "cluster"),
                new Identity("db", "runtime", 160001, "other"));
    }

    @FunctionalInterface
    interface Consumer {
        void accept(Connection verified);
    }

    private SQLException assertRejectedAfterOpen() throws SQLException {
        when(inspector.inspect()).thenReturn(VALID);
        when(factory.open(LOCAL)).thenReturn(connection);
        Consumer consumer = mock(Consumer.class);
        SQLException failure = assertThrows(SQLException.class, () -> consumer.accept(source.getConnection()));
        verify(reader).read(connection);
        verify(connection).close();
        verifyNoInteractions(consumer);
        return failure;
    }

    @ParameterizedTest
    @MethodSource("mismatches")
    void closesAndWithholdsIncorrectIdentity(Identity actual) throws SQLException {
        when(reader.read(connection)).thenReturn(actual);
        assertEquals("Database identity mismatch", assertRejectedAfterOpen().getMessage());
    }

    @Test
    void queryFailureClosesConnection() throws SQLException {
        when(reader.read(connection)).thenThrow(new SQLException("sensitive"));
        SQLException failure = assertRejectedAfterOpen();
        assertEquals("Database identity query failed", failure.getMessage());
        assertNull(failure.getCause());
    }

    @Test
    void cleanupFailureIsSuppressedAndSanitized() throws SQLException {
        when(reader.read(connection)).thenThrow(new IllegalStateException("sensitive"));
        doThrow(new SQLException("sensitive")).when(connection).close();
        SQLException failure = assertRejectedAfterOpen();
        assertEquals("Database identity query failed", failure.getMessage());
        assertEquals(1, failure.getSuppressed().length);
        assertEquals("Connection cleanup failed", failure.getSuppressed()[0].getMessage());
    }

    @Test
    void closedFixtureCannotOpen() {
        source.close();
        assertThrows(SQLException.class, source::getConnection);
        verifyNoInteractions(inspector, factory, reader);
    }

    @Test
    void callerCredentialsCannotOpen() {
        assertThrows(SQLException.class, () -> source.getConnection("caller", "synthetic"));
        assertThrows(SQLException.class, () -> source.getConnection(null, null));
        verifyNoInteractions(inspector, factory, reader);
    }

    @Test
    void unwrapOnlyExposesGuard() throws SQLException {
        assertSame(source, source.unwrap(DataSource.class));
        assertFalse(source.isWrapperFor(ConnectionFactory.class));
        assertThrows(SQLException.class, () -> source.unwrap(ConnectionFactory.class));
        verifyNoInteractions(inspector, factory, reader);
    }
}
