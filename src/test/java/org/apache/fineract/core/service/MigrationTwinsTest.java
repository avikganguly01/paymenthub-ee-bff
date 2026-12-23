package org.apache.fineract.core.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Every MySQL migration has a PostgreSQL twin of the same name, with the same ${placeholders}. Hermetic: reads files only. */
class MigrationTwinsTest {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{[A-Za-z]+\\}");

    private static Path dir(String set, String kind) {
        return Path.of("src/main/resources/sql/" + set + "/" + kind);
    }

    private static Set<String> names(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return new TreeSet<>(files.map(p -> p.getFileName().toString()).toList());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"core", "tenant"})
    void everyMysqlMigrationHasAPostgresTwin(String kind) throws IOException {
        Set<String> mysql = names(dir("migrations", kind));
        Set<String> postgres = names(dir("migrations-postgresql", kind));
        Set<String> missing = new TreeSet<>(mysql);
        missing.removeAll(postgres);
        Set<String> extra = new TreeSet<>(postgres);
        extra.removeAll(mysql);
        assertThat(missing).as("%s missing: %s extra: %s", kind, missing, extra).isEmpty();
        assertThat(extra).as("%s missing: %s extra: %s", kind, missing, extra).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"core", "tenant"})
    void twinsKeepTheSamePlaceholders(String kind) throws IOException {
        for (String name : names(dir("migrations", kind))) {
            Path twin = dir("migrations-postgresql", kind).resolve(name);
            if (Files.exists(twin)) {
                assertThat(placeholders(twin)).as("%s/%s", kind, name).isEqualTo(placeholders(dir("migrations", kind).resolve(name)));
            }
        }
    }

    private static Set<String> placeholders(Path file) throws IOException {
        Set<String> found = new TreeSet<>();
        Matcher m = PLACEHOLDER.matcher(Files.readString(file, StandardCharsets.UTF_8));
        while (m.find()) {
            found.add(m.group());
        }
        return found;
    }
}
