import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
  id("org.jetbrains.kotlin.jvm")
  id("org.jetbrains.intellij.platform")
}

version = providers.gradleProperty("restudio.version").get()

repositories {
  mavenCentral {
    // The plugins are in the JetBrains repositories. A request to Maven Central can fail with "too many requests".
    content { excludeGroupByRegex("com\\.jetbrains\\.(plugins|intellij).*|bundled(Module|Plugin)") }
  }
  intellijPlatform {
    defaultRepositories()
  }
}

dependencies {
  intellijPlatform {
    intellijIdea(providers.gradleProperty("restudio.platformVersion"))
    plugin("com.redhat.devtools.lsp4ij", providers.gradleProperty("restudio.lsp4ijVersion").get())
    // The fork bundles Dart and Flutter. Core uses them only through an optional dependency (restudio-flutter.xml).
    plugin("Dart", providers.gradleProperty("restudio.dartVersion").get())
    plugin("io.flutter", providers.gradleProperty("restudio.flutterVersion").get())
    bundledPlugin("com.intellij.problemsView")
    bundledModule("intellij.platform.smRunner")
    bundledModule("intellij.platform.testRunner")
    bundledModule("intellij.libraries.teamcity.service.messages")
    bundledModule("intellij.platform.debugger")
    bundledModule("intellij.platform.debugger.impl")
    bundledModule("intellij.platform.debugger.impl.shared")
    bundledModule("intellij.platform.debugger.impl.rpc")
    bundledModule("intellij.platform.debugger.impl.ui")
    testBundledPlugin("org.editorconfig.editorconfigjetbrains")
    testFramework(TestFrameworkType.Platform)
  }
  testImplementation("junit:junit:4.13.2")
}

kotlin {
  jvmToolchain(25)
  compilerOptions {
    allWarningsAsErrors = true
  }
}

intellijPlatform {
  buildSearchableOptions = false
  pluginConfiguration {
    id = "dev.restudio.core"
    name = "ReStudio Core"
    version = project.version.toString()
    ideaVersion {
      sinceBuild = "263"
      untilBuild = provider { null }
    }
  }
}
