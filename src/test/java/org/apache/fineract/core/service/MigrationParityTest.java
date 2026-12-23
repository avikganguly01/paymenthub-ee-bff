/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 * <p>
 * http://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.fineract.core.service;

import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.type.filter.AnnotationTypeFilter;

/**
 * Applies the MySQL migration set to H2 (MySQL mode) and the PostgreSQL set to a scratch schema on a real PostgreSQL, then
 * compares them. Switched on by OPS_APP_PG_TEST_URL (+ _USER, _PASSWORD); creates and drops its own parity_* schemas and never
 * touches public. Runs per kind (core, tenant); a kind with no PostgreSQL migrations yet is skipped (tenant only).
 */
@EnabledIfEnvironmentVariable(named = "OPS_APP_PG_TEST_URL", matches = ".+")
class MigrationParityTest {

    private static final Pattern VERSION = Pattern.compile("^V(\\d+(?:[._]\\d+)*)__.*\\.sql$");

    /** Literal MySQL text to the replacement H2 needs. Only applied to the temp copy, never to the MySQL files. */
    private static final Map<String, String> H2_MYSQL_REWRITES = Map.of(
            // core/V2__tenant-server-connections.sql: H2 rejects the quoted collation, 'Syntax error in SQL statement "...COLLATE=[*]'utf8_general_ci'";
            // expected "identifier"'. The collation has no bearing on the column set compared here.
            "COLLATE='utf8_general_ci'", "");

    private static final Map<String, String> PLACEHOLDERS = Map.of("tenantDatabase", "parity", "userAccessTokenValidity", "3600",
            "userRefreshTokenValidity", "3600", "clientAccessTokenValidity", "3600", "channelClientSecret", "secret",
            "identityProviderResourceId", "identity");

    @TempDir
    Path tmp;

    @ParameterizedTest
    @ValueSource(strings = { "core", "tenant" })
    void bothSetsBuildTheSameTables(String kind) throws Exception {
        requireMigrations(kind);
        String s = schemaName(kind);
        try {
            applyPostgres(kind, s);
            Map<String, String> pg = columns(pgConnection(), s);
            Map<String, String> my = columns(h2Connection(kind), "public");
            List<String> diff = new ArrayList<>();
            for (String k : new TreeSet<>(my.keySet())) {
                if (!pg.containsKey(k)) {
                    diff.add("only in mysql: " + k);
                } else if (!my.get(k).equals(pg.get(k))) {
                    diff.add("differs: " + k + " mysql=" + my.get(k) + " postgresql=" + pg.get(k));
                }
            }
            for (String k : new TreeSet<>(pg.keySet())) {
                if (!my.containsKey(k)) {
                    diff.add("only in postgresql: " + k);
                }
            }
            assertTrue(diff.isEmpty(), kind + ":\n" + String.join("\n", diff.stream().sorted().toList()));
        } finally {
            drop(s);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "core", "tenant" })
    void identitySequencesAreAheadOfTheData(String kind) throws Exception {
        requireMigrations(kind);
        String s = schemaName(kind);
        try {
            applyPostgres(kind, s);
            List<String> bad = new ArrayList<>();
            try (Connection c = pgConnection(); Statement st = c.createStatement()) {
                List<String[]> ids = new ArrayList<>();
                try (ResultSet rs = st.executeQuery("select table_name, column_name from information_schema.columns "
                        + "where table_schema = '" + s + "' and is_identity = 'YES'")) {
                    while (rs.next()) {
                        ids.add(new String[] { rs.getString(1), rs.getString(2) });
                    }
                }
                for (String[] tc : ids) {
                    String seq;
                    try (ResultSet rs = st.executeQuery("select pg_get_serial_sequence('" + s + "." + tc[0] + "', '" + tc[1] + "')")) {
                        rs.next();
                        seq = rs.getString(1);
                    }
                    long last;
                    boolean called;
                    try (ResultSet rs = st.executeQuery("select last_value, is_called from " + seq)) {
                        rs.next();
                        last = rs.getLong(1);
                        called = rs.getBoolean(2);
                    }
                    long next = called ? last + 1 : last;
                    long max;
                    try (ResultSet rs = st.executeQuery("select coalesce(max(" + tc[1] + "), 0) from " + s + "." + tc[0])) {
                        rs.next();
                        max = rs.getLong(1);
                    }
                    if (next <= max) {
                        bad.add(tc[0] + "." + tc[1] + " next=" + next + " max=" + max);
                    }
                }
            }
            assertTrue(bad.isEmpty(), kind + " identity sequence not ahead of data: " + bad);
        } finally {
            drop(s);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "core", "tenant" })
    void booleanEntityFieldsAreBooleanColumns(String kind) throws Exception {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Entity.class));
        List<String[]> wanted = new ArrayList<>(); // table, column, "Class.field"
        for (String pkg : new String[] { "org.apache.fineract", "org.mifos.g2pconnector" }) {
            for (var bd : scanner.findCandidateComponents(pkg)) {
                Class<?> entity = Class.forName(bd.getBeanClassName());
                Table t = entity.getAnnotation(Table.class);
                String table = (t != null && !t.name().isEmpty() ? t.name() : entity.getSimpleName()).toLowerCase(Locale.ROOT);
                for (Class<?> k = entity; k != null && k != Object.class; k = k.getSuperclass()) {
                    for (Field f : k.getDeclaredFields()) {
                        if (Modifier.isStatic(f.getModifiers()) || f.isAnnotationPresent(Transient.class)
                                || !(f.getType() == boolean.class || f.getType() == Boolean.class)) {
                            continue;
                        }
                        Column col = f.getAnnotation(Column.class);
                        String column = (col != null && !col.name().isEmpty() ? col.name() : f.getName()).toLowerCase(Locale.ROOT);
                        wanted.add(new String[] { table, column, entity.getSimpleName() + "." + f.getName() });
                    }
                }
            }
        }
        List<String> bad = new ArrayList<>();
        requireMigrations(kind);
        String s = schemaName(kind);
        try {
            applyPostgres(kind, s);
            Map<String, String> types = new TreeMap<>();
            try (Connection c = pgConnection(); Statement st = c.createStatement();
                    ResultSet rs = st.executeQuery("select table_name, column_name, data_type from information_schema.columns "
                            + "where table_schema = '" + s + "'")) {
                while (rs.next()) {
                    types.put(rs.getString(1).toLowerCase(Locale.ROOT) + "." + rs.getString(2).toLowerCase(Locale.ROOT), rs.getString(3));
                }
            }
            for (String[] w : wanted) {
                String type = types.get(w[0] + "." + w[1]);
                if (type != null && !type.equals("boolean")) {
                    bad.add(kind + ": " + w[2] + " is a Java boolean but " + w[0] + "." + w[1] + " is " + type);
                }
            }
        } finally {
            drop(s);
        }
        assertTrue(bad.isEmpty(), String.join("\n", bad));
    }

    // ---------------------------------------------------------------- helpers

    private static String schemaName(String kind) {
        return "parity_" + kind + "_" + System.nanoTime();
    }

    private static Resource[] postgresFiles(String kind) throws IOException {
        try {
            return new PathMatchingResourcePatternResolver().getResources("classpath:sql/migrations-postgresql/" + kind + "/V*.sql");
        } catch (java.io.FileNotFoundException absent) { // the folder does not exist yet
            return new Resource[0];
        }
    }

    /** core must have PostgreSQL migrations (the test fails if not); tenant is skipped while it has none. */
    private static void requireMigrations(String kind) throws IOException {
        boolean has = postgresFiles(kind).length > 0;
        Assumptions.assumeTrue(has || kind.equals("core"), kind + " has no PostgreSQL migrations yet");
        assertTrue(has, kind + " has no PostgreSQL migrations");
    }

    private static MigrationVersion highest(String kind) throws IOException {
        MigrationVersion best = null;
        for (Resource r : postgresFiles(kind)) {
            Matcher m = VERSION.matcher(r.getFilename());
            if (m.matches()) {
                MigrationVersion v = MigrationVersion.fromVersion(m.group(1));
                if (best == null || v.compareTo(best) > 0) {
                    best = v;
                }
            }
        }
        return best;
    }

    private static Connection pgConnection() throws SQLException {
        return DriverManager.getConnection(System.getenv("OPS_APP_PG_TEST_URL"), System.getenv("OPS_APP_PG_TEST_USER"),
                System.getenv("OPS_APP_PG_TEST_PASSWORD"));
    }

    private static void applyPostgres(String kind, String schema) {
        Flyway.configure().dataSource(System.getenv("OPS_APP_PG_TEST_URL"), System.getenv("OPS_APP_PG_TEST_USER"),
                System.getenv("OPS_APP_PG_TEST_PASSWORD")).schemas(schema).createSchemas(true).placeholders(PLACEHOLDERS)
                .locations("classpath:sql/migrations-postgresql/" + kind).load().migrate();
    }

    private static void drop(String schema) throws SQLException {
        try (Connection c = pgConnection(); Statement st = c.createStatement()) {
            st.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    /** Copies the MySQL set (with the H2 rewrites) into a temp dir and migrates it into H2 up to the PostgreSQL set's highest version. */
    private Connection h2Connection(String kind) throws IOException, SQLException {
        Path dir = Files.createDirectories(tmp.resolve(kind));
        for (Resource r : new PathMatchingResourcePatternResolver().getResources("classpath:sql/migrations/" + kind + "/V*.sql")) {
            String sql = new String(r.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            for (Map.Entry<String, String> e : H2_MYSQL_REWRITES.entrySet()) {
                sql = sql.replace(e.getKey(), e.getValue());
            }
            Files.writeString(dir.resolve(r.getFilename()), sql, StandardCharsets.UTF_8);
        }
        String url = "jdbc:h2:mem:" + kind + "_mysql;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        Flyway.configure().dataSource(url, "sa", "").placeholders(PLACEHOLDERS).locations("filesystem:" + dir.toAbsolutePath())
                .target(highest(kind)).load().migrate();
        return DriverManager.getConnection(url, "sa", "");
    }

    private static String family(String dataType, String len, String prec, String scale) {
        return switch (dataType.toUpperCase(Locale.ROOT)) {
            case "BOOLEAN", "TINYINT", "SMALLINT" -> "small";
            case "INTEGER", "INT" -> "integer";
            case "BIGINT" -> "bigint";
            case "CHARACTER VARYING", "VARCHAR", "CHARACTER", "CHAR" -> "varchar(" + len + ")";
            case "CHARACTER LARGE OBJECT", "CLOB", "TEXT" -> "text";
            case "NUMERIC", "DECIMAL" -> "numeric(" + prec + "," + scale + ")";
            case "DOUBLE PRECISION", "FLOAT", "REAL" -> "float";
            case "TIMESTAMP", "TIMESTAMP WITHOUT TIME ZONE" -> "timestamp";
            case "DATE" -> "date";
            case "TIME", "TIME WITHOUT TIME ZONE" -> "time";
            case "BINARY LARGE OBJECT", "BLOB", "BINARY VARYING", "BYTEA" -> "binary";
            default -> dataType;
        };
    }

    /** table.column to "family NULL|NOT NULL", names lowercased, flyway_schema_history left out. */
    private static Map<String, String> columns(Connection c, String schema) throws SQLException {
        Map<String, String> out = new TreeMap<>();
        try (c; Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("select table_name, column_name, is_nullable, data_type, character_maximum_length, "
                        + "numeric_precision, numeric_scale from information_schema.columns where lower(table_schema) = '" + schema + "'")) {
            while (rs.next()) {
                String table = rs.getString(1).toLowerCase(Locale.ROOT);
                if (table.equals("flyway_schema_history")) {
                    continue;
                }
                out.put(table + "." + rs.getString(2).toLowerCase(Locale.ROOT), family(rs.getString(4), rs.getString(5), rs.getString(6),
                        rs.getString(7)) + " " + ("YES".equals(rs.getString(3)) ? "NULL" : "NOT NULL"));
            }
        }
        return out;
    }
}
