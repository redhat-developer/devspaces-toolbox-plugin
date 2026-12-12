plugins {
  alias(libs.plugins.kotlin.jvm)
//  `kotlin-dsl`
  id("com.redhat.devtools.toolbox.packaging")
  id("com.redhat.devtools.toolbox.install")
  id("com.redhat.devtools.toolbox.dev")
  id("com.redhat.devtools.toolbox.publish")
  `java-library`
}

// Note, the `group` value is used as a provider ID
// when handling the URLs like `jetbrains://gateway/provider.ID`
group = "com.redhat.devtools.toolbox"
version = "0.0.6"

extra["vendor"] = "Red-Hat"

configurations.named("runtimeClasspath") {
  exclude(group = "org.jetbrains.kotlin")
  exclude(group = "org.jetbrains.kotlinx")
}

kotlin {
  jvmToolchain(21)
}

dependencies {
  compileOnly(libs.bundles.toolbox.plugin.api)
  compileOnly(libs.coroutines.core)
  implementation("io.fabric8:openshift-client:7.6.1") {
    exclude(group = "org.slf4j")
  }

  testImplementation(kotlin("test"))
  testImplementation(libs.toolbox.core.api)
  testImplementation(libs.coroutines.core)
  testImplementation(platform("org.junit:junit-bom:5.11.4"))
  testImplementation("org.junit.jupiter:junit-jupiter")
  testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
  useJUnitPlatform()
}

// Known issue with kotlin 2.1.0 when using MutableStateFlow, please remove
// once https://youtrack.jetbrains.com/issue/KT-73951 is released and you upgrade version.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
  compilerOptions {
    freeCompilerArgs.add("-Xdisable-phases=ConstEvaluationLowering")
  }
}
