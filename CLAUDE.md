# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

JetBrains Toolbox plugin that enables local IntelliJ IDEs to connect to Red Hat OpenShift Dev Spaces (Eclipse Che) workspaces via SSH.

## Build & Install Commands

```bash
# Build the plugin JAR
./gradlew build

# Build and install to JetBrains Toolbox
./gradlew installPlugin

# Clean build artifacts
./gradlew clean
```

After installing, restart the Toolbox App to load the plugin.

## Architecture

```
DataSource → EnvironmentConfig → Repository → RemoteEnvironment → Provider → Toolbox UI
```

**Key components in `plugin/src/main/kotlin/com/redhat/devtools/toolbox/`:**

- **DevSpacesRemoteDevExtension** (`DevSpacesPlugin.kt`): Entry point implementing `RemoteDevExtension`. Creates the provider and repository, wires up the data source.

- **DevSpacesRemoteProvider** (`DevSpacesRemoteProvider.kt`): `RemoteProvider` implementation. Handles URI callbacks (`jetbrains://gateway/com.redhat.devtools.toolbox?...`) from Dev Spaces Dashboard, triggering environment refresh and connection requests.

- **EnvironmentRepository** (`EnvironmentRepository.kt`): Manages environment lifecycle - fetches configs from data source, caches `RemoteEnvironment` instances, exposes reactive state via `MutableStateFlow`.

- **EnvironmentDataSource** (`datasource/`): Interface for fetching environment configs. `DevWorkspacesDataSource` is the real implementation.

- **DevSpacesRemoteEnvironment** (`environment/`): Wraps `EnvironmentConfig` with Toolbox API reactive properties (state, description, connection requests).

- **SshEnvironmentContentsViewFactory** (`environment/`): Creates SSH connection views. Current limitation: hardcoded local port 2022, supports only one active connection.

## Technical Notes

- Toolbox runs as a GUI app launched by the OS, not by a shell, so it may not see `KUBECONFIG` exported in shell startup files (e.g. `~/.zprofile`). This is mainly a macOS problem (launchd never sources shell files); on Linux the desktop session often imports login-shell vars already. `KubeconfigResolver` (used by `OpenShiftClientFactory`) is a best-effort fallback: when `KUBECONFIG` is missing from the process environment it evaluates it in the user's login shell (interactive shell as fallback) and sets it as the `kubeconfig` system property that Fabric8 reads. The Toolbox plugin API has no equivalent of the IntelliJ Platform's `EnvironmentUtil`.

- The `group` value in `plugin/build.gradle.kts` (`com.redhat.devtools.toolbox`) is the provider ID used in URI handling.
- Plugin requires Java 21 (configured via `jvmToolchain(21)`).
- Uses JetBrains Toolbox Plugin API version defined in `gradle/libs.versions.toml`.
- Periodic environment polling is currently disabled to preserve environments received via external URLs (see TODO in `EnvironmentRepository.kt:61-67`).