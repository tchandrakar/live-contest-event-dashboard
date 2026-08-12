import java.time.Duration

plugins {
    java
    application
}

group = "com.contest"
version = "1.0.0"

java {
    toolchain {
        // Java 21: virtual threads carry the request-per-thread model (ARCHITECTURE-REVIEW F10).
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

val jacksonVersion = "2.18.1"
val flywayVersion = "10.20.1"
val testcontainersVersion = "1.20.4"

dependencies {
    implementation("org.postgresql:postgresql:42.7.4")
    implementation("com.zaxxer:HikariCP:5.1.0")
    implementation("org.flywaydb:flyway-core:$flywayVersion")
    runtimeOnly("org.flywaydb:flyway-database-postgresql:$flywayVersion")
    implementation("com.fasterxml.jackson.core:jackson-databind:$jacksonVersion")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:$jacksonVersion")
    implementation("org.slf4j:slf4j-simple:2.0.16")

    testImplementation(platform("org.junit:junit-bom:5.11.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.testcontainers:postgresql:$testcontainersVersion")
    testImplementation("org.testcontainers:junit-jupiter:$testcontainersVersion")
}

application {
    mainClass = "com.contest.leaderboard.Main"
}

/**
 * Testcontainers looks for /var/run/docker.sock, which only Docker Desktop provides.
 * colima and Rancher put their socket under the user's home directory, so on those
 * setups the integration tests fail with "Could not find a valid Docker environment"
 * even though docker works fine on the command line. Ask the docker CLI where its
 * socket actually is and hand that to Testcontainers, so a contributor does not have
 * to export anything to run ./gradlew test.
 */
fun activeDockerHost(): String? {
    if (File("/var/run/docker.sock").exists()) return null // the default already works
    return runCatching {
        providers.exec {
            commandLine("docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}")
        }.standardOutput.asText.get().trim().takeIf { host -> host.startsWith("unix://") }
    }.getOrNull()
}

/**
 * Testcontainers 1.20.x negotiates on Docker API 1.32, which Docker Engine 25 and
 * later refuse outright ("client version 1.32 is too old. Minimum supported API
 * version is 1.44"). The failure surfaces as "Could not find a valid Docker
 * environment", which points at the socket rather than at the version, so pin the
 * client to whatever the running daemon actually serves.
 */
fun dockerApiVersion(): String? = runCatching {
    providers.exec {
        commandLine("docker", "version", "--format", "{{.Server.APIVersion}}")
    }.standardOutput.asText.get().trim().takeIf { v -> v.matches(Regex("""\d+\.\d+""")) }
}.getOrNull()

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = false
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.SHORT
    }

    // colima and Rancher put their socket under the user's home directory rather than
    // at /var/run/docker.sock, so hand Testcontainers the real path instead of making
    // every contributor export it themselves.
    activeDockerHost()?.let { host ->
        environment("DOCKER_HOST", host)
        // Ryuk, the reaper container, bind-mounts the socket by its in-container path,
        // which is always the default one regardless of where it lives on the host.
        environment("TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE", "/var/run/docker.sock")
    }
    dockerApiVersion()?.let { version ->
        // docker-java reads this as the "api.version" system property; the environment
        // variable alone is not consulted by the strategy Testcontainers picks first.
        systemProperty("api.version", version)
        environment("DOCKER_API_VERSION", version)
    }

    // The concurrency tests spin up hundreds of virtual threads against one pool;
    // give the JVM room and fail fast rather than hanging a CI job.
    maxHeapSize = "1g"
    timeout.set(Duration.ofMinutes(15))
}

