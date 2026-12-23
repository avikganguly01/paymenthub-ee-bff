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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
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
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.type.filter.AnnotationTypeFilter;

/**
 * Applies the MySQL migration set to a scratch database on a real MySQL (5.7, the engine Gazelle deploys) and the PostgreSQL set to a
 * scratch schema on a real PostgreSQL, then compares them. Switched on by OPS_APP_MYSQL_TEST_URL and OPS_APP_PG_TEST_URL (each with
 * _USER and _PASSWORD); creates and drops its own parity_* database/schema and never touches public. Runs per kind (core, tenant); a
 * kind with no PostgreSQL migrations yet is skipped (tenant only).
 */
@EnabledIfEnvironmentVariable(named = "OPS_APP_PG_TEST_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "OPS_APP_MYSQL_TEST_URL", matches = ".+")
class MigrationParityTest {

    private static final Map<String, String> PLACEHOLDERS = Map.of("tenantDatabase", "parity", "userAccessTokenValidity", "3600",
            "userRefreshTokenValidity", "3600", "clientAccessTokenValidity", "3600", "channelClientSecret", "secret",
            "identityProviderResourceId", "identity");

    @ParameterizedTest
    @ValueSource(strings = { "core", "tenant" })
    void bothSetsBuildTheSameTables(String kind) throws Exception {
        requireMigrations(kind);
        String s = schemaName(kind);
        try {
            String version = applyPostgres(kind, s);
            applyMysql(kind, s, version);
            Map<String, String> pg = describe(pgConnection(), null, s);
            Map<String, String> my = describe(mysqlConnection(), s, null);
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
            dropMysql(s);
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
                    types.put(rs.getString(1) + "." + rs.getString(2), rs.getString(3));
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

    @ParameterizedTest
    @ValueSource(strings = { "core", "tenant" })
    void bothSetsSeedTheSameRows(String kind) throws Exception {
        requireMigrations(kind);
        String s = schemaName(kind);
        try {
            String version = applyPostgres(kind, s);
            applyMysql(kind, s, version);
            Map<String, List<String>> pg = rows(pgConnection(), s, false);
            Map<String, List<String>> my = rows(mysqlConnection(), s, true);
            for (String table : new TreeSet<>(my.keySet())) {
                if (pg.containsKey(table)) {
                    assertEquals(my.get(table), pg.get(table), kind + ": rows of " + table + " differ (mysql vs postgresql)");
                }
            }
        } finally {
            drop(s);
            dropMysql(s);
        }
    }

    // ---------------------------------------------------------------- helpers

    private static String schemaName(String kind) {
        return "parity_" + kind + "_" + System.nanoTime();
    }

    private static Resource[] postgresFiles(String kind) throws IOException {
        return new PathMatchingResourcePatternResolver().getResources("classpath*:sql/migrations-postgresql/" + kind + "/V*.sql");
    }

    /** core must have PostgreSQL migrations (the test fails if not); tenant is skipped while it has none. */
    private static void requireMigrations(String kind) throws Exception {
        boolean has = postgresFiles(kind).length > 0;
        Assumptions.assumeTrue(has || kind.equals("core"), kind + " has no PostgreSQL migrations yet");
        assertTrue(has, kind + " has no PostgreSQL migrations");
    }

    private static Connection pgConnection() throws SQLException {
        return DriverManager.getConnection(System.getenv("OPS_APP_PG_TEST_URL"), System.getenv("OPS_APP_PG_TEST_USER"),
                System.getenv("OPS_APP_PG_TEST_PASSWORD"));
    }

    /** Returns the version the PostgreSQL set migrated to; the MySQL side targets the same one. */
    private static String applyPostgres(String kind, String schema) {
        return Flyway.configure().dataSource(System.getenv("OPS_APP_PG_TEST_URL"), System.getenv("OPS_APP_PG_TEST_USER"),
                System.getenv("OPS_APP_PG_TEST_PASSWORD")).schemas(schema).createSchemas(true).placeholders(PLACEHOLDERS)
                .locations("classpath:sql/migrations-postgresql/" + kind).load().migrate().targetSchemaVersion;
    }

    private static void drop(String schema) throws SQLException {
        try (Connection c = pgConnection(); Statement st = c.createStatement()) {
            st.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private static Connection mysqlConnection() throws SQLException {
        return DriverManager.getConnection(System.getenv("OPS_APP_MYSQL_TEST_URL"), System.getenv("OPS_APP_MYSQL_TEST_USER"),
                System.getenv("OPS_APP_MYSQL_TEST_PASSWORD"));
    }

    private static void applyMysql(String kind, String database, String target) {
        Flyway.configure().dataSource(System.getenv("OPS_APP_MYSQL_TEST_URL"), System.getenv("OPS_APP_MYSQL_TEST_USER"),
                System.getenv("OPS_APP_MYSQL_TEST_PASSWORD")).schemas(database).createSchemas(true).placeholders(PLACEHOLDERS)
                .locations("classpath:sql/migrations/" + kind).target(target).load().migrate();
    }

    private static void dropMysql(String database) throws SQLException {
        try (Connection c = mysqlConnection(); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + database);
        }
    }

    /** table to its sorted rows; a row is its "column=value" pairs sorted by lowercase column name (column order differs between the sets). */
    private static Map<String, List<String>> rows(Connection c, String schema, boolean mysql) throws SQLException {
        Map<String, List<String>> out = new TreeMap<>();
        try (c; Statement st = c.createStatement()) {
            List<String> tables = new ArrayList<>();
            try (ResultSet rs = st.executeQuery("select table_name from information_schema.tables where table_schema = '" + schema
                    + "' and table_type = 'BASE TABLE'")) {
                while (rs.next()) {
                    tables.add(rs.getString(1));
                }
            }
            for (String table : tables) {
                if (table.equalsIgnoreCase("flyway_schema_history")) {
                    continue;
                }
                List<String> rows = new ArrayList<>();
                try (ResultSet rs = st.executeQuery("select * from " + schema + "." + table)) {
                    int n = rs.getMetaData().getColumnCount();
                    while (rs.next()) {
                        TreeMap<String, String> row = new TreeMap<>();
                        for (int i = 1; i <= n; i++) {
                            Object v = rs.getObject(i);
                            row.put(rs.getMetaData().getColumnLabel(i).toLowerCase(Locale.ROOT), v == null ? "null"
                                    : v instanceof Boolean b ? (b ? "1" : "0")
                                    : v instanceof Number ? new BigDecimal(v.toString()).stripTrailingZeros().toPlainString()
                                    : v.toString());
                        }
                        rows.add(row.toString());
                    }
                }
                rows.sort(null);
                out.put(table.toLowerCase(Locale.ROOT), rows);
            }
        }
        return out;
    }

    private static String family(String dataType, String len, String prec, String scale) {
        return switch (dataType.toLowerCase(Locale.ROOT)) {
            case "boolean", "tinyint", "smallint", "bit" -> "small";
            case "integer", "int" -> "integer";
            case "bigint" -> "bigint";
            case "character varying", "varchar" -> "varchar(" + len + ")";
            case "text", "longtext" -> "text";
            case "numeric", "decimal" -> "numeric(" + prec + "," + scale + ")";
            case "timestamp", "datetime", "timestamp without time zone" -> "timestamp";
            case "date" -> "date";
            case "time", "time without time zone" -> "time";
            default -> dataType;
        };
    }

    /**
     * "table.column" to "family NULL|NOT NULL", plus "table UNIQUE(a,b)" (index names ignored) to "unique". MySQL names are case-insensitive
     * so they are lowercased; PostgreSQL names are kept as stored, so a quoted uppercase twin shows up as a difference. flyway_schema_history
     * is left out. Exactly one of mysqlDatabase / pgSchema is set.
     */
    private static Map<String, String> describe(Connection c, String mysqlDatabase, String pgSchema) throws SQLException {
        boolean mysql = mysqlDatabase != null;
        String schema = mysql ? mysqlDatabase : pgSchema;
        Map<String, String> out = new TreeMap<>();
        Map<String, String> stored = new TreeMap<>(); // map-key table name -> name as information_schema stores it
        try (c; Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("select table_name, column_name, is_nullable, data_type, character_maximum_length, "
                        + "numeric_precision, numeric_scale from information_schema.columns where table_schema = '" + schema + "'")) {
            while (rs.next()) {
                String table = mysql ? rs.getString(1).toLowerCase(Locale.ROOT) : rs.getString(1);
                if (table.equals("flyway_schema_history")) {
                    continue;
                }
                stored.put(table, rs.getString(1)); // getIndexInfo needs the stored name: case-sensitive on Linux MySQL
                String column = mysql ? rs.getString(2).toLowerCase(Locale.ROOT) : rs.getString(2);
                out.put(table + "." + column, family(rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7)) + " "
                        + ("YES".equals(rs.getString(3)) ? "NULL" : "NOT NULL"));
            }
            DatabaseMetaData md = c.getMetaData();
            for (Map.Entry<String, String> t : stored.entrySet()) {
                String table = t.getKey();
                Map<String, List<String>> keys = new TreeMap<>(); // index name -> ordered columns
                try (ResultSet ix = mysql ? md.getIndexInfo(mysqlDatabase, null, t.getValue(), true, false)
                        : md.getIndexInfo(null, pgSchema, t.getValue(), true, false)) {
                    while (ix.next()) {
                        if (ix.getString("COLUMN_NAME") != null) {
                            String col = ix.getString("COLUMN_NAME");
                            keys.computeIfAbsent(ix.getString("INDEX_NAME"), n -> new ArrayList<>()).add(mysql ? col.toLowerCase(Locale.ROOT) : col);
                        }
                    }
                }
                keys.values().forEach(cols -> out.put(table + " UNIQUE(" + String.join(",", cols) + ")", "unique"));
            }
        }
        return out;
    }
}
