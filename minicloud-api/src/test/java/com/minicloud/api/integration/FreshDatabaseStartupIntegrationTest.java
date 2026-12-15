package com.minicloud.api.integration;

import com.minicloud.api.domain.UserRepository;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.TestPropertySource;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Boots the application against a brand-new, empty H2 database using the real
 * schema settings from application.properties: Flyway builds the schema and
 * Hibernate only validates it ({@code ddl-auto=validate}).
 *
 * The other integration tests override {@code ddl-auto} with {@code create-drop},
 * so they cannot catch a missing Flyway dependency or a migration that does not
 * match the entities. This test deliberately does NOT override {@code ddl-auto}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
    "java.awt.headless=true",
    "minicloud.system-tray.enabled=false",
    "minicloud.h2.tcp.enabled=false",
    "minicloud.execution.mode=LOCAL",
    // A database name no other test uses, so the first boot always sees an empty schema.
    "spring.datasource.url=jdbc:h2:mem:fresh-schema;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa",
    "spring.datasource.password="
})
class FreshDatabaseStartupIntegrationTest {

    @Autowired
    private Environment environment;

    @Autowired
    private Flyway flyway;

    @Autowired
    private UserRepository userRepository;

    @Test
    void schemaIsValidatedNotGeneratedByHibernate() {
        assertEquals("validate", environment.getProperty("spring.jpa.hibernate.ddl-auto"),
                "This test must run with the production ddl-auto setting");
    }

    @Test
    void flywayAppliesEveryMigrationOnAnEmptyDatabase() {
        List<String> applied = Arrays.stream(flyway.info().applied())
                .map(MigrationInfo::getVersion)
                .map(Object::toString)
                .toList();

        assertTrue(applied.containsAll(List.of("1", "2", "3", "4")),
                "Expected V1..V4 to be applied, got " + applied);
        assertEquals(0, flyway.info().pending().length, "No migration should be left pending");
    }

    @Test
    void seedDataIsWrittenIntoTheMigratedSchema() {
        assertTrue(userRepository.findByUsername("admin").isPresent(),
                "DataSeeder should create the default admin on a fresh database");
    }
}
