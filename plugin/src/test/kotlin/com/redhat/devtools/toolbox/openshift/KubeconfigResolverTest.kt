/*
 * Copyright (c) 2026 Red Hat, Inc.
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *   Red Hat, Inc. - initial API and implementation
 */
package com.redhat.devtools.toolbox.openshift

import com.jetbrains.toolbox.api.core.diagnostics.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class KubeconfigResolverTest {

    @TempDir
    lateinit var tempDir: Path

    private val logger = RecordingLogger()

    // --- process environment -------------------------------------------------

    @Test
    fun `uses KUBECONFIG from the process environment`() = runBlocking {
        val kubeconfig = existingFile("config").absolutePath

        val result = newResolver(env = mapOf(KUBECONFIG to kubeconfig)).resolve()

        assertEquals(kubeconfig, result)
        assertTrue(logger.debugMessages.contains("Using KUBECONFIG from the process environment"))
        assertTrue(logger.warnMessages.isEmpty())
    }

    @Test
    fun `prefers the process environment over the shell`() = runBlocking {
        val shellRan = tempDir.resolve("shell-ran").toFile()
        val shell = shellScript {
            """
            touch '${shellRan.absolutePath}'
            ${printMarkers("/from/shell")}
            """.trimIndent()
        }

        val result = newResolver(env = mapOf(KUBECONFIG to "/from/env"), shell = shell).resolve()

        assertEquals("/from/env", result)
        assertFalse(shellRan.exists(), "shell must not be evaluated when KUBECONFIG is in the environment")
    }

    @Test
    fun `trims entries and drops empty ones`() = runBlocking {
        val first = existingFile("first").absolutePath
        val second = existingFile("second").absolutePath

        val result = newResolver(
            env = mapOf(KUBECONFIG to " $first ${File.pathSeparator}  ${File.pathSeparator} $second ")
        ).resolve()

        assertEquals(listOf(first, second).joinToString(File.pathSeparator), result)
    }

    @Test
    fun `expands a leading tilde entry`() = runBlocking {
        val home = tempDir.resolve("home").toString()

        val result = newResolver(
            env = mapOf(KUBECONFIG to "~${File.separator}kube${File.separator}config${File.pathSeparator}~"),
            home = home
        ).resolve()

        assertEquals(
            listOf("$home${File.separator}kube${File.separator}config", home).joinToString(File.pathSeparator),
            result
        )
    }

    @Test
    fun `warns about entries that do not exist`() = runBlocking {
        val missingFirst = tempDir.resolve("missing-first").toString()
        val missingSecond = tempDir.resolve("missing-second").toString()

        newResolver(env = mapOf(KUBECONFIG to "$missingFirst${File.pathSeparator}$missingSecond")).resolve()

        val warning = logger.warnMessages.single()
        assertTrue(warning.contains(missingFirst), warning)
        assertTrue(warning.contains(missingSecond), warning)
    }

    @Test
    fun `falls back to the shell when the environment value normalizes to nothing`() = runBlocking {
        val shell = shellScript { printMarkers("/from/shell") }

        val result = newResolver(
            env = mapOf(KUBECONFIG to " ${File.pathSeparator} "),
            shell = shell
        ).resolve()

        assertEquals("/from/shell", result)
        assertTrue(
            logger.debugMessages.any { it.startsWith("KUBECONFIG from the process environment could not be used") }
        )
    }

    @Test
    fun `falls back to the shell when the environment value is blank`() = runBlocking {
        val shell = shellScript { printMarkers("/from/shell") }

        val result = newResolver(env = mapOf(KUBECONFIG to "   "), shell = shell).resolve()

        assertEquals("/from/shell", result)
    }

    // --- login / interactive shell ------------------------------------------

    @Test
    fun `resolves KUBECONFIG from the login shell`() = runBlocking {
        val shell = shellScript {
            """
            echo "some startup noise"
            ${printMarkers("/from/login/shell")}
            """.trimIndent()
        }

        val result = newResolver(shell = shell).resolve()

        assertEquals("/from/login/shell", result)
        assertTrue(logger.infoMessages.contains("Resolved KUBECONFIG from the user's shell"))
    }

    @Test
    fun `falls back to the interactive shell when the login shell yields nothing`() = runBlocking {
        val invocations = tempDir.resolve("invocations.log").toFile()
        val shell = shellScript {
            """
            printf '%s\n' "${'$'}1" >> '${invocations.absolutePath}'
            if [ "${'$'}1" = "-l" ]; then
              echo "no kubeconfig here"
              exit 0
            fi
            ${printMarkers("/from/interactive/shell")}
            """.trimIndent()
        }

        val result = newResolver(shell = shell).resolve()

        assertEquals("/from/interactive/shell", result)
        assertEquals(listOf("-l", "-i"), invocations.readLines())
    }

    @Test
    fun `returns null when neither shell yields a value`() = runBlocking {
        val shell = shellScript {
            """
            echo "nothing useful"
            exit 1
            """.trimIndent()
        }

        val result = newResolver(shell = shell).resolve()

        assertNull(result)
        assertTrue(
            logger.debugMessages.any {
                it.startsWith("KUBECONFIG is not set in the process environment and could not be resolved")
            }
        )
    }

    @Test
    fun `returns null when the shell cannot be started`() = runBlocking {
        val result = newResolver(shell = tempDir.resolve("no-such-shell").toString()).resolve()

        assertNull(result)
        assertEquals(2, logger.debugMessages.count { it.startsWith("Could not evaluate KUBECONFIG") })
    }

    @Test
    fun `gives up when the shell does not finish in time`() = runBlocking {
        val shell = shellScript { "exec sleep 30" }

        val startedAt = System.nanoTime()
        val result = newResolver(shell = shell, shellTimeout = 200.milliseconds).resolve()
        val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000

        assertNull(result)
        assertTrue(elapsedMillis < 10_000, "resolve() took $elapsedMillis ms")
        assertEquals(2, logger.debugMessages.count { it.startsWith("Timed out evaluating KUBECONFIG") })
    }

    // --- shell output parsing -----------------------------------------------

    @Test
    fun `ignores noise around the marked value`() = runBlocking {
        val shell = shellScript {
            """
            echo "before"
            echo "warning: something" >&2
            ${printMarkers("/the/value")}
            echo "after"
            """.trimIndent()
        }

        assertEquals("/the/value", newResolver(shell = shell).resolve())
    }

    @Test
    fun `uses the last marked value when the shell echoes the command`() = runBlocking {
        val shell = shellScript {
            """
            ${printMarkers("/stale")}
            ${printMarkers("/real")}
            """.trimIndent()
        }

        assertEquals("/real", newResolver(shell = shell).resolve())
    }

    @Test
    fun `returns null when the markers are missing`() = runBlocking {
        val shell = shellScript { "echo 'KUBECONFIG is /somewhere/but/unmarked'" }

        assertNull(newResolver(shell = shell).resolve())
    }

    @Test
    fun `returns null when the begin marker is missing`() = runBlocking {
        val shell = shellScript { "printf '%s' '$MARKER_END'" }

        assertNull(newResolver(shell = shell).resolve())
    }

    @Test
    fun `returns null when the end marker is missing`() = runBlocking {
        val shell = shellScript { "printf '%s' '$MARKER_BEGIN/partial'" }

        assertNull(newResolver(shell = shell).resolve())
    }

    @Test
    fun `returns null when the marked value is empty`() = runBlocking {
        val shell = shellScript { "printf '%s%s' '$MARKER_BEGIN' '$MARKER_END'" }

        assertNull(newResolver(shell = shell).resolve())
    }

    // --- caching ------------------------------------------------------------

    @Test
    fun `evaluates the shell only once`() = runBlocking {
        val invocations = tempDir.resolve("invocations.log").toFile()
        val shell = shellScript {
            """
            printf 'x\n' >> '${invocations.absolutePath}'
            ${printMarkers("/from/shell")}
            """.trimIndent()
        }
        val resolver = newResolver(shell = shell)

        repeat(3) { assertEquals("/from/shell", resolver.resolve()) }

        assertEquals(1, invocations.readLines().size)
    }

    @Test
    fun `evaluates the shell only once for concurrent callers`() = runBlocking {
        val invocations = tempDir.resolve("invocations.log").toFile()
        val shell = shellScript {
            """
            printf 'x\n' >> '${invocations.absolutePath}'
            ${printMarkers("/from/shell")}
            """.trimIndent()
        }
        val resolver = newResolver(shell = shell)

        val results = (1..16)
            .map { async(Dispatchers.Default) { resolver.resolve() } }
            .awaitAll()

        assertTrue(results.all { it == "/from/shell" }, results.toString())
        assertEquals(1, invocations.readLines().size)
    }

    // --- helpers ------------------------------------------------------------

    private fun newResolver(
        env: Map<String, String> = emptyMap(),
        home: String = tempDir.resolve("home").toString(),
        shell: String = tempDir.resolve("no-such-shell").toString(),
        shellTimeout: Duration = 5.seconds,
        drainTimeout: Duration = 1.seconds
    ) = KubeconfigResolver(
        logger = logger,
        environment = env,
        userHome = home,
        shell = UserShell(
            logger = logger,
            executable = shell,
            shellTimeout = shellTimeout,
            drainTimeout = drainTimeout
        )
    )

    private fun existingFile(name: String): File =
        tempDir.resolve(name).toFile().apply { createNewFile() }

    private fun shellScript(body: () -> String): String {
        val script = Files.createTempFile(tempDir, "fake-shell", ".sh")
        script.toFile().writeText("#!/bin/sh\n${body()}\n")
        assertTrue(script.toFile().setExecutable(true), "could not make $script executable")
        return script.toString()
    }

    private fun printMarkers(value: String): String =
        "printf '%s%s%s' '$MARKER_BEGIN' '$value' '$MARKER_END'"

    private companion object {
        const val KUBECONFIG = "KUBECONFIG"
        const val MARKER_BEGIN = "__DEVSPACES_SHELL_VALUE_BEGIN__"
        const val MARKER_END = "__DEVSPACES_SHELL_VALUE_END__"
    }
}

private class RecordingLogger : Logger {
    val debugMessages = mutableListOf<String>()
    val infoMessages = mutableListOf<String>()
    val warnMessages = mutableListOf<String>()
    val errorMessages = mutableListOf<String>()
    val traceMessages = mutableListOf<String>()

    override fun debug(exception: Throwable, message: () -> String) {
        debugMessages += message()
    }

    override fun debug(exception: Throwable, message: String) {
        debugMessages += message
    }

    override fun debug(message: () -> String) {
        debugMessages += message()
    }

    override fun debug(message: String) {
        debugMessages += message
    }

    override fun info(exception: Throwable, message: () -> String) {
        infoMessages += message()
    }

    override fun info(exception: Throwable, message: String) {
        infoMessages += message
    }

    override fun info(message: () -> String) {
        infoMessages += message()
    }

    override fun info(message: String) {
        infoMessages += message
    }

    override fun warn(exception: Throwable, message: () -> String) {
        warnMessages += message()
    }

    override fun warn(exception: Throwable, message: String) {
        warnMessages += message
    }

    override fun warn(message: () -> String) {
        warnMessages += message()
    }

    override fun warn(message: String) {
        warnMessages += message
    }

    override fun error(exception: Throwable, message: () -> String) {
        errorMessages += message()
    }

    override fun error(exception: Throwable, message: String) {
        errorMessages += message
    }

    override fun error(message: () -> String) {
        errorMessages += message()
    }

    override fun error(message: String) {
        errorMessages += message
    }

    @Suppress("DEPRECATION_ERROR", "OVERRIDE_DEPRECATION")
    override fun trace(exception: Throwable, message: () -> String) {
        traceMessages += message()
    }

    @Suppress("DEPRECATION_ERROR", "OVERRIDE_DEPRECATION")
    override fun trace(exception: Throwable, message: String) {
        traceMessages += message
    }

    override fun trace(message: () -> String) {
        traceMessages += message()
    }

    override fun trace(message: String) {
        traceMessages += message
    }
}
