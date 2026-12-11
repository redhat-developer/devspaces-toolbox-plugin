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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * Locates the `KUBECONFIG` value the process should use.
 *
 * Values exported by shell startup files (`~/.zprofile`, ...) may be missing because Toolbox is
 * launched by the OS, not a shell; [UserShell] evaluates the variable when the process environment
 * does not have a usable one. Null means the caller should use its defaults.
 */
class KubeconfigResolver(
    private val logger: Logger,
    // Injectable for tests: the defaults mirror the real process environment.
    private val environment: Map<String, String> = System.getenv(),
    private val userHome: String = System.getProperty("user.home").orEmpty(),
    private val shell: UserShell = UserShell(logger)
) {

    // Shell evaluation spawns a process → resolve once per process.
    // `oc login` only rewrites files, so the path list stays valid and caching is safe.
    private val mutex = Mutex()

    @Volatile
    private var resolved = false

    @Volatile
    private var cached: String? = null

    /**
     * Returns the KUBECONFIG value to use, or null if it could not be determined.
     *
     * Concurrent callers are serialized, so the shell is evaluated at most once.
     */
    suspend fun resolve(): String? {
        if (resolved) return cached
        return mutex.withLock {
            if (!resolved) {
                cached = doResolve()
                resolved = true
            }
            cached
        }
    }

    private suspend fun doResolve(): String? {
        resolveFromEnv()?.let { return it }
        resolveFromShell()?.let { return it }

        logger.debug(
            "KUBECONFIG is not set in the process environment and could not be resolved from the user's shell; " +
                "falling back to the default kubeconfig (~/.kube/config)"
        )
        return null
    }

    /**
     * Returns the normalized `KUBECONFIG` from the process environment, or null if it is unset,
     * blank or unusable.
     */
    private fun resolveFromEnv(): String? {
        val value = environment[KUBECONFIG_ENV_VAR]
        if (value.isNullOrBlank()) return null
        normalize(value)?.let {
            logger.debug("Using KUBECONFIG from the process environment")
            return it
        }
        logger.debug("KUBECONFIG from the process environment could not be used; trying the user's shell")
        return null
    }

    /**
     * Reads `KUBECONFIG` from the user's shell and returns the normalized value, or null if the
     * shell yielded no usable one.
     */
    private suspend fun resolveFromShell(): String? {
        val value = shell.evaluate(KUBECONFIG_ENV_VAR) ?: return null
        normalize(value)?.let {
            logger.info("Resolved KUBECONFIG from the user's shell")
            return it
        }
        return null
    }

    /**
     * Trims entries, expands a leading `~` and drops empty entries, since consumers
     * generally do not expand `~` themselves.
     */
    private fun normalize(value: String): String? {
        val home = userHome
        val paths = value.split(File.pathSeparator)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map {
                when {
                    it == "~" ->
                        home
                    it.startsWith("~${File.separator}") ->
                        home + it.substring(1)
                    else ->
                        it
                }
            }
        if (paths.isEmpty()) return null
        logMissingFiles(paths)
        return paths.joinToString(File.pathSeparator)
    }

    private fun logMissingFiles(paths: List<String>) {
        val missing = paths.filterNot { File(it).isFile }
        if (missing.isNotEmpty()) {
            logger.warn(
                "KUBECONFIG references files that do not exist: " +
                    missing.joinToString(File.pathSeparator)
            )
        }
    }

    private companion object {
        private const val KUBECONFIG_ENV_VAR = "KUBECONFIG"
    }
}
