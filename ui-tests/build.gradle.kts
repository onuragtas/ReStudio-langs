import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
  id("org.jetbrains.kotlin.jvm")
  id("org.jetbrains.intellij.platform.module")
}

repositories {
  mavenCentral {
    // The plugins are in the JetBrains repositories. A request to Maven Central can fail with "too many requests".
    content { excludeGroupByRegex("com\\.jetbrains\\.(plugins|intellij).*|bundled(Module|Plugin)") }
  }
  intellijPlatform {
    defaultRepositories()
  }
}

// The UI tests of the editor and of the language plugins. They start a separate IDE with all the language plugins of this
// commit and drive its UI. Run: ./gradlew :ui-tests:uiTest. The normal test task does not run them.
val uiTestSourceSet: SourceSet = sourceSets.create("uiTest")

// The tests share the IDE start and the page objects with the data plugin.
kotlin.sourceSets.named("uiTest") {
  kotlin.srcDir("../data/src/uiTest/kotlin")
  kotlin.include("dev/restudio/uitest/**", "**/UiTestIde.kt", "**/SeedConnection.kt", "**/Screens.kt", "**/DataUi.kt")
}

dependencies {
  intellijPlatform {
    intellijIdea(providers.gradleProperty("restudio.platformVersion"))
    testFramework(TestFrameworkType.Starter, configurationName = "uiTestImplementation")
  }
  "uiTestImplementation"("org.junit.jupiter:junit-jupiter:5.13.4")
  "uiTestImplementation"("org.jetbrains.kotlin:kotlin-stdlib:2.4.20")
  // Starter needs the IntelliJ build of kotlinx.coroutines.
  "uiTestImplementation"("org.jetbrains.intellij.deps.kotlinx:kotlinx-coroutines-core-jvm:1.11.0-intellij-1")
  "uiTestRuntimeOnly"("org.junit.platform:junit-platform-launcher:1.13.4")
}

kotlin {
  jvmToolchain(25)
  compilerOptions {
    allWarningsAsErrors = true
  }
}

// A ReStudio without its own plugins (restudio-plugins/core, go, ...). It keeps LSP4IJ, Dart and Flutter. tools/ui-test-ide.sh
// makes it from a local build. On macOS, a released build does not work: Gatekeeper stops a signed app after a change of its files.
val defaultIde = "${System.getProperty("user.home")}/.restudio-dev/ui-test-ide/ReStudio.app"
val testedPlugins = listOf("core", "go", "dotnet", "php", "web", "spring", "data")

tasks.register<Test>("uiTest") {
  description = "Starts an IDE with the language plugins and drives its UI (IDE Starter and UI Driver)."
  group = "verification"
  testClassesDirs = uiTestSourceSet.output.classesDirs
  classpath = uiTestSourceSet.runtimeClasspath
  useJUnitPlatform {
    excludeEngines("junit-vintage")
  }
  // The tests run one IDE at a time.
  maxParallelForks = 1
  outputs.upToDateWhen { false }
  val version = providers.gradleProperty("restudio.version").get()
  val archives = testedPlugins.map { rootDir.resolve("$it/build/distributions/$it-$version.zip").absolutePath }
  dependsOn(testedPlugins.map { ":$it:buildPlugin" })
  val uiOut = layout.buildDirectory.dir("ui-test")
  val idePath = providers.gradleProperty("restudio.uiTest.idePath").orElse(defaultIde)
  val testdata = rootDir.resolve("testdata").absolutePath
  doFirst {
    systemProperty("path.to.build.plugin", archives.joinToString(File.pathSeparator))
    systemProperty("restudio.uiTest.out", uiOut.get().asFile.absolutePath)
    systemProperty("restudio.uiTest.idePath", idePath.get())
    systemProperty("restudio.uiTest.testdata", testdata)
  }
  testLogging {
    events("passed", "failed", "skipped")
    showStandardStreams = true
    exceptionFormat = TestExceptionFormat.FULL
  }
}
