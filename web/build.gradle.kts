import java.time.Duration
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
    bundledModule("intellij.platform.smRunner")
    bundledModule("intellij.platform.testRunner")
    bundledModule("intellij.libraries.teamcity.service.messages")
    bundledPlugin("org.jetbrains.plugins.textmate")
    localPlugin(project(":core"))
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
    id = "dev.restudio.web"
    name = "ReStudio Web"
    version = project.version.toString()
    ideaVersion {
      sinceBuild = "263"
      untilBuild = provider { null }
    }
  }
}

// Starts the local fork build with this plugin and LSP4IJ.
val forkIdePath = providers.gradleProperty("restudio.forkIdePath")
  .orElse("${System.getProperty("user.home")}/.restudio-dev/ide/IntelliJ IDEA OSS.app/Contents")

intellijPlatformTesting.runIde.register("runFork") {
  localPath = file(forkIdePath.get())
  plugins {
    plugin("com.redhat.devtools.lsp4ij", providers.gradleProperty("restudio.lsp4ijVersion").get())
  }
}

// The IDE-level quality runner (LspQualityIdeTest) is shared by the language modules.
sourceSets.test {
  kotlin.srcDir(rootProject.file("tools/quality/ide/kotlin"))
}

tasks.test {
  // A platform test can wait for a language server forever. Stop it early.
  timeout.set(Duration.ofMinutes(15))
  // -Prestudio.quality=true runs WebQualityIdeTest (LspQualityIdeTest) against the real project in testdata/real.
  systemProperty("restudio.quality", providers.gradleProperty("restudio.quality").getOrElse("false"))
}

tasks.prepareTestSandbox {
  // The tests run on the unified IntelliJ IDEA distribution. The fork build has none of these plugins:
  // - JavaScript and CSS give *.ts, *.js and *.css their own languages. In the fork they go to TextMate or to the
  //   built-in custom file types, and the tests must see the same languages.
  // - The Java EE web plugin fails to create its facet type in the test project.
  disabledPlugins.addAll("JavaScript", "com.intellij.css", "com.intellij.javaee.web")
}
