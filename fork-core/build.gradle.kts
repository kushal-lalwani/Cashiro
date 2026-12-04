// Cashiro fork: pure-JVM module holding all fork logic that does not need Android
// (transaction kinds, pre-parsers, spend policy, matching engine, SMS audit CLI).
plugins {
    kotlin("jvm")
}

dependencies {
    api(project(":parser-core"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    // -PfixturesDir=/path/to/cashiro-fixtures runs the real (private) masked fixtures;
    // default is the synthetic fixtures committed in src/test/resources/fixtures.
    project.findProperty("fixturesDir")?.let { systemProperty("fork.fixturesDir", it.toString()) }
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// ./gradlew :fork-core:audit -Pin=/path/masked.xml [-Pout=/path/report-dir]
tasks.register<JavaExec>("audit") {
    group = "verification"
    description = "Runs masked SMS through fork pre-parsers + upstream parsers and writes an audit report."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.ritesh.cashiro.fork.core.audit.SmsAuditKt")
    args = listOfNotNull(
        project.findProperty("in")?.toString(),
        project.findProperty("out")?.toString()
    )
}
