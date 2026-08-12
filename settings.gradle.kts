plugins {
    // Lets Gradle auto-provision the Java 21 toolchain even when the host JDK is older.
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.8.0"
}

rootProject.name = "live-contest-leaderboard"
