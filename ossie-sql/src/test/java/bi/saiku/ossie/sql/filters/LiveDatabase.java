/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.filters;

import java.util.Locale;
import org.junit.jupiter.api.Assumptions;

/**
 * Connection settings for a live warehouse, read from system properties {@code
 * ossie.test.<engine>.url|user|password} or environment variables {@code
 * OSSIE_TEST_<ENGINE>_URL|USER|PASSWORD}. Tests that need one are skipped when no URL is set, so
 * the default build needs no server.
 */
public record LiveDatabase(String url, String user, String password) {

    public static LiveDatabase require(String engine) {
        String url = setting(engine, "url");
        Assumptions.assumeTrue(
                url != null && !url.isBlank(),
                "No live " + engine + " server configured (ossie.test." + engine + ".url)");
        return new LiveDatabase(url, setting(engine, "user"), setting(engine, "password"));
    }

    private static String setting(String engine, String key) {
        String value = System.getProperty("ossie.test." + engine + "." + key);
        if (value != null) return value;
        return System.getenv(("OSSIE_TEST_" + engine + "_" + key).toUpperCase(Locale.ROOT));
    }
}
