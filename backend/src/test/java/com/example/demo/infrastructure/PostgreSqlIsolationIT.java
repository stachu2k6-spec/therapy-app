package com.example.demo.infrastructure;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;

class PostgreSqlIsolationIT {
    @Test
    void verifiesOwnedPostgresAndRejectsAnotherCluster() throws Exception {
        VerifiedDataSource source;
        try (var fixture = IsolatedPostgres.start()) {
            source = fixture.dataSource();
            try (var connection = source.getConnection()) {
                var actual = IsolatedPostgres.readIdentity(connection);
                assertEquals(180007, actual.serverVersionNum());
                assertEquals(fixture.identity(), actual);
                try (var statement = connection.createStatement();
                     var rows = statement.executeQuery("""
                             SELECT count(*) FROM pg_catalog.pg_class c
                             JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                             WHERE c.relkind IN ('r', 'p', 'f')
                               AND n.nspname !~ '^pg_' AND n.nspname <> 'information_schema'
                             """)) {
                    assertTrue(rows.next());
                    assertEquals(0L, rows.getLong(1));
                }
            }
            try (var wrong = fixture.withWrongClusterForTest()) {
                var failure = assertThrows(SQLException.class, wrong::getConnection);
                assertEquals("Database identity mismatch", failure.getMessage());
                assertEquals(0, failure.getSuppressed().length);
            }
            try (var fresh = source.getConnection()) {
                assertEquals(fixture.identity(), IsolatedPostgres.readIdentity(fresh));
            }
        }
        // Fixture close also requires a Docker not-found response for the owned ID.
        assertEquals("Fixture closed", assertThrows(SQLException.class, source::getConnection).getMessage());
    }
}
