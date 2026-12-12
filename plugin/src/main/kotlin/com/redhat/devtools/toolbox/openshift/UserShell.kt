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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Reads environment variables the way the user's shell sees them.
 *
 * Toolbox is launched by the OS, not a shell, so it may miss startup exports (`~/.zprofile`, ...).
 * IntelliJ has `EnvironmentUtil`; the Toolbox API has no equivalent → evaluate the variable in the
 * login shell, falling back to an interactive shell.
 *
 * This class only knows how to run a shell and capture a value; what the value means is up to the
 * caller.
 */
class UserShell(
    private val logger: Logger,
    // Injectable for tests: the default mirrors the real process environment.
    private val executable: String = defaultUserShell(),
    private val shellTimeout: Duration = SHELL_TIMEOUT,
    private val drainTimeout: Duration = DRAIN_TIMEOUT
) {

    /**
     * Returns the value of [variable] as exported by the user's login shell, or by an interactive
     * shell if the login shell did not yield a value, or null if neither did.
     */
    suspend fun evaluate(variable: String): String? =
        read(login = true, variable) ?: read(login = false, variable)

    private suspend fun read(login: Boolean, variable: String): String? {
        val flags = if (login) LOGIN_SHELL_FLAGS else INTERACTIVE_SHELL_FLAGS
        val command = buildList {
            add(executable)
            addAll(flags)
            add(printCommand(variable))
        }
        var process: Process? = null
        // Detached on purpose: a grandchild inheriting the pipe must not block the caller.
        val readers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        return try {
            // Pipes are blocking IO: keep them off the plugin's threads
            withContext(Dispatchers.IO) {
                val proc = ProcessBuilder(command)
                    // Merge stderr: a full stderr pipe would block the shell. Markers delimit the value.
                    .redirectErrorStream(true)
                    .start()
                process = proc

                // Drain while waiting: lots of noise would fill the pipe buffer and deadlock us
                val reader = readers.async { proc.inputStream.readBytes() }

                // CompletableFuture-backed: no thread of its own, cancellable
                if (withTimeoutOrNull(shellTimeout) { proc.onExit().await() } == null) {
                    logger.debug("Timed out evaluating $variable in '$executable ${flags.joinToString(" ")}'")
                    return@withContext null
                }
                withTimeoutOrNull(drainTimeout) { reader.await() }
                    ?.toString(Charsets.UTF_8)
                    ?.let { extractMarkedValue(it) }
            }
        } catch (e: CancellationException) {
            // Structured concurrency: do not let the catch below swallow cancellation
            throw e
        } catch (e: Exception) {
            // e.toString(), not e.message: TimeoutException has no message
            logger.debug("Could not evaluate $variable in '$executable ${flags.joinToString(" ")}': $e")
            null
        } finally {
            readers.cancel()
            // Covers timeout, cancellation, IOException; no-op if the shell already exited
            process?.let { if (it.isAlive) it.destroyForcibly() }
        }
    }

    /**
     * Shells may print arbitrary noise, so the value is requested between unique markers.
     */
    private fun extractMarkedValue(output: String): String? {
        // With `set -x` the shell echoes the command, so markers repeat; the value is the last one.
        val begin = output.lastIndexOf(MARKER_BEGIN)
        if (begin == -1) return null
        val valueStart = begin + MARKER_BEGIN.length
        val end = output.indexOf(MARKER_END, valueStart)
        if (end == -1) return null
        return output.substring(valueStart, end).trim().takeIf { it.isNotEmpty() }
    }

    private fun printCommand(variable: String): String =
        "printf '$MARKER_BEGIN%s$MARKER_END' \"\$$variable\""

    companion object {
        private val LOGIN_SHELL_FLAGS = listOf("-l", "-c")
        private val INTERACTIVE_SHELL_FLAGS = listOf("-i", "-c")
        private val SHELL_TIMEOUT = 10.seconds

        // Bounds the drain only; once the shell exits the data is already buffered
        private val DRAIN_TIMEOUT = 1.seconds

        private const val MARKER_BEGIN = "__DEVSPACES_SHELL_VALUE_BEGIN__"
        private const val MARKER_END = "__DEVSPACES_SHELL_VALUE_END__"

        private fun defaultUserShell(): String {
            System.getenv("SHELL")?.takeIf {
                it.isNotBlank()
                    && File(it).exists()
            }?.let { return it }
            for (candidate in listOf("/bin/zsh", "/bin/bash", "/bin/sh")) {
                if (File(candidate).exists()) return candidate
            }
            return "/bin/sh"
        }
    }
}
