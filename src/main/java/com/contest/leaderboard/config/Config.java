package com.contest.leaderboard.config;

/**
 * Every knob the process has, resolved once at startup and then immutable.
 *
 * <p>Construct it directly in tests; {@link #fromEnv()} is only the production
 * binding. Nothing here is re-read at runtime — a config value that can change
 * under a running request is a config value that can disagree with itself
 * between two lines of the same transaction.
 */
public record Config(
        String jdbcUrl,
        String dbUser,
        String dbPassword,
        int poolSize,
        int httpPort,
        int topNCacheTtlSeconds,
        int maxLeaderboardLimit,
        int lifecycleTickSeconds,
        boolean seedOnStart,
        String seedContestId,
        int seedParticipants) {

    public Config {
        // Only the two values whose zero has no sensible meaning. httpPort 0
        // (ephemeral, used by tests) and a 0-second TTL or tick (cache disabled,
        // tick-on-demand) are all legitimate, so they are left alone.
        if (poolSize < 1) {
            throw new IllegalArgumentException("poolSize must be at least 1, got " + poolSize);
        }
        if (maxLeaderboardLimit < 1) {
            throw new IllegalArgumentException(
                    "maxLeaderboardLimit must be at least 1, got " + maxLeaderboardLimit);
        }
        if (seedParticipants < 0) {
            throw new IllegalArgumentException(
                    "seedParticipants must not be negative, got " + seedParticipants);
        }
    }

    public static Config fromEnv() {
        return new Config(
                string("LEADERBOARD_JDBC_URL", "jdbc:postgresql://localhost:5432/leaderboard"),
                string("LEADERBOARD_DB_USER", "leaderboard"),
                string("LEADERBOARD_DB_PASSWORD", "leaderboard"),
                integer("LEADERBOARD_POOL_SIZE", 16),
                integer("LEADERBOARD_HTTP_PORT", 8080),
                integer("LEADERBOARD_TOPN_TTL_SECONDS", 5),
                integer("LEADERBOARD_MAX_LIMIT", 100),
                integer("LEADERBOARD_LIFECYCLE_TICK_SECONDS", 1),
                bool("LEADERBOARD_SEED_ON_START", true),
                string("LEADERBOARD_SEED_CONTEST_ID", "demo-100k"),
                integer("LEADERBOARD_SEED_PARTICIPANTS", 100_000));
    }

    private static boolean bool(String name, boolean fallback) {
        var raw = System.getenv(name);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        return switch (raw.trim().toLowerCase()) {
            case "1", "true", "yes", "on" -> true;
            case "0", "false", "no", "off" -> false;
            default -> throw new IllegalArgumentException(
                    name + " must be true or false, got '" + raw + "'");
        };
    }

    private static String string(String name, String fallback) {
        var raw = System.getenv(name);
        return raw == null || raw.isBlank() ? fallback : raw.trim();
    }

    /**
     * Unset means "use the default"; set-but-unparseable means the operator meant
     * something and got it wrong. Falling back to the default there would hide a
     * typo until the misconfigured pool size or timeout matters — which is always
     * under load, at 3am. Fail at startup instead, naming the variable and value.
     */
    private static int integer(String name, int fallback) {
        var raw = System.getenv(name);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    name + " must be an integer, got '" + raw + "'", e);
        }
    }
}
