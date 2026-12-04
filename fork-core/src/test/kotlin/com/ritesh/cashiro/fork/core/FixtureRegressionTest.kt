package com.ritesh.cashiro.fork.core

import com.ritesh.cashiro.fork.core.audit.Fixtures
import com.ritesh.cashiro.fork.core.audit.ParseOutcome
import com.ritesh.cashiro.fork.core.parsing.ForkParsers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import java.io.File

/**
 * Every fixture SMS must parse to its expected values through the same path the app uses
 * (fork pre-parsers first, then upstream parsers).
 *
 * Synthetic fixtures live in src/test/resources/fixtures. Real masked fixtures live in a private repo:
 * `./gradlew :fork-core:test -PfixturesDir=../cashiro-fixtures`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FixtureRegressionTest {

    @BeforeAll
    fun install() = ForkParsers.install()

    @AfterAll
    fun uninstall() = ForkParsers.uninstall()

    @TestFactory
    fun fixtures(): List<DynamicTest> {
        val dirs = buildList {
            add(File("src/test/resources/fixtures"))
            System.getProperty("fork.fixturesDir")?.let { add(File(it)) }
        }
        val fixtures = dirs.flatMap { dir ->
            require(dir.isDirectory) { "fixtures dir not found: ${dir.absolutePath}" }
            Fixtures.loadDir(dir)
        }
        assertTrue(fixtures.isNotEmpty(), "no fixtures found")
        return fixtures.map { f ->
            dynamicTest("${f.source} › ${f.id}") {
                val actual = ParseOutcome.of(f.sender, f.body).actual()
                val problems = ParseOutcome.mismatches(f.expect, actual)
                assertTrue(problems.isEmpty(), problems.joinToString("; ") + "\n  actual: $actual")
            }
        }
    }
}
