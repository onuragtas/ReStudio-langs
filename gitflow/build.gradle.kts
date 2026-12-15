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
    bundledPlugin("Git4Idea")
    bundledModule("intellij.platform.vcs")
    bundledModule("intellij.platform.vcs.core")
    bundledModule("intellij.platform.vcs.impl")
    bundledModule("intellij.platform.vcs.impl.shared")
    bundledModule("intellij.platform.vcs.dvcs")
    bundledModule("intellij.platform.vcs.dvcs.impl")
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
    id = "dev.restudio.gitflow"
    name = "ReStudio Gitflow"
    version = project.version.toString()
    ideaVersion {
      sinceBuild = "263"
      untilBuild = provider { null }
    }
  }
}

// Starts the local fork build with this plugin.
val forkIdePath = providers.gradleProperty("restudio.forkIdePath")
  .orElse("${System.getProperty("user.home")}/.restudio-dev/ide/IntelliJ IDEA OSS.app/Contents")

intellijPlatformTesting.runIde.register("runFork") {
  localPath = file(forkIdePath.get())
}

// The UI tests start a separate IDE with the built plugin. Run: ./gradlew :gitflow:uiTest. The normal test task does not run them.
val uiTestSourceSet: SourceSet = sourceSets.create("uiTest")

// The tests share the IDE start and the page objects with the data plugin.
kotlin.sourceSets.named("uiTest") {
  kotlin.srcDir("../data/src/uiTest/kotlin")
  kotlin.include("dev/restudio/gitflow/**", "**/UiTestIde.kt", "**/SeedConnection.kt", "**/Screens.kt", "**/DataUi.kt")
}

dependencies {
  intellijPlatform {
    testFramework(TestFrameworkType.Starter, configurationName = "uiTestImplementation")
  }
  "uiTestImplementation"("org.junit.jupiter:junit-jupiter:5.13.4")
  "uiTestImplementation"("org.jetbrains.kotlin:kotlin-stdlib:2.4.20")
  // Starter needs the IntelliJ build of kotlinx.coroutines.
  "uiTestImplementation"("org.jetbrains.intellij.deps.kotlinx:kotlinx-coroutines-core-jvm:1.11.0-intellij-1")
  "uiTestRuntimeOnly"("org.junit.platform:junit-platform-launcher:1.13.4")
}

val uiTest by tasks.registering(Test::class) {
  description = "Starts an IDE with the gitflow plugin and drives its UI (IDE Starter and UI Driver)."
  group = "verification"
  testClassesDirs = uiTestSourceSet.output.classesDirs
  classpath = uiTestSourceSet.runtimeClasspath
  useJUnitPlatform {
    excludeEngines("junit-vintage")
  }
  dependsOn(tasks.buildPlugin)
  // The tests run one IDE at a time.
  maxParallelForks = 1
  outputs.upToDateWhen { false }
  val pluginArchive = tasks.buildPlugin.flatMap { it.archiveFile }
  val uiOut = layout.buildDirectory.dir("ui-test")
  val docker = providers.gradleProperty("restudio.data.docker").orElse("false")
  val idePath = providers.gradleProperty("restudio.uiTest.idePath").orElse(forkIdePath.map { file(it).parentFile.absolutePath })
  // The URL of an empty GitHub repository. Without it, the tests use a repository in a local folder.
  val flowRemote = providers.gradleProperty("restudio.gitflow.remote").orElse("")
  doFirst {
    systemProperty("path.to.build.plugin", pluginArchive.get().asFile.absolutePath)
    systemProperty("restudio.uiTest.out", uiOut.get().asFile.absolutePath)
    systemProperty("restudio.data.docker", docker.get())
    systemProperty("restudio.uiTest.idePath", idePath.get())
    systemProperty("restudio.gitflow.remote", flowRemote.get())
  }
  testLogging {
    events("passed", "failed", "skipped")
    showStandardStreams = true
    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
  }
}
