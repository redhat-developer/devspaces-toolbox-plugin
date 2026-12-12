package com.redhat.devtools.toolbox.openshift

import com.jetbrains.toolbox.api.core.diagnostics.Logger
import io.fabric8.kubernetes.client.Config
import io.fabric8.kubernetes.client.KubernetesClientBuilder
import io.fabric8.openshift.client.OpenShiftClient

class OpenShiftClientFactory(
    private val logger: Logger
) {

    // Kept for the factory's lifetime: KubeconfigResolver caches its result, so the shell runs at most once.
    private val kubeconfigResolver = KubeconfigResolver(logger)

    suspend fun create(): OpenShiftClient {
        publishKubeconfigToFabric8(logger, kubeconfigResolver)
        return try {
            KubernetesClientBuilder().build().adapt(OpenShiftClient::class.java)
        } catch (e: Exception) {
            logger.debug("Failed to build OpenShift client: ${e.message}")
            throw e
        }
    }
}

/**
 * Publishes the kubeconfig located by [resolver] into Fabric8's configuration lookup.
 *
 * Fabric8 resolves its kubeconfig via the `kubeconfig` system property and falls back to the
 * `KUBECONFIG` environment var itself. Since Toolbox is a GUI app that may miss shell exports,
 * the value is resolved from the shell instead and then exposed through Fabric8's supported
 * lookup key. Values already configured for Fabric8 always win.
 */
private suspend fun publishKubeconfigToFabric8(logger: Logger, resolver: KubeconfigResolver) {
    if (!System.getProperty(KUBECONFIG_PROPERTY).isNullOrBlank()) {
        logger.debug("Fabric8 kubeconfig is already configured via '$KUBECONFIG_PROPERTY'; keeping it")
        return
    }

    val kubeconfig = resolver.resolve() ?: return
    System.setProperty(KUBECONFIG_PROPERTY, kubeconfig)
    logger.debug("Published the resolved KUBECONFIG to Fabric8 via '$KUBECONFIG_PROPERTY'")
}

/** Fabric8's own lookup key: system property first, then the KUBECONFIG environment var. */
private const val KUBECONFIG_PROPERTY = Config.KUBERNETES_KUBECONFIG_FILE
