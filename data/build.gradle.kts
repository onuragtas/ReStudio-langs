import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
  id("org.jetbrains.kotlin.jvm")
  id("org.jetbrains.intellij.platform")
}

version = providers.gradleProperty("restudio.version").get()

// The legacy MongoDB driver (3.12) for MongoDB 3.x servers. It has the same package names as the modern driver, so it
// does not go on the plugin class path. The small Java bridge and the driver go into `lib/mongo-legacy/`, and the
// plugin loads them in a separate class loader (LegacyMongoClient).
val mongoLegacy: SourceSet by sourceSets.creating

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
    bundledPlugin("org.jetbrains.plugins.textmate")
    // The MCP tools of GitLab use the GitLab accounts of the IDE. The dependency is optional.
    bundledPlugin("org.jetbrains.plugins.gitlab")
    // The agent tool code_search uses the GitHub account of the IDE. The dependency is optional.
    bundledPlugin("org.jetbrains.plugins.github")
    // The agent reads the test results of a run configuration from the Test Runner plugin. The dependency is optional.
    bundledPlugin("com.intellij.platform.testRunner")
    bundledModule("intellij.platform.collaborationTools")
    testFramework(TestFrameworkType.Platform)
  }
  // The JDBC drivers. Their licenses permit bundling: BSD-2-Clause (PostgreSQL), LGPL-2.1 (MariaDB), Apache-2.0 (SQLite).
  // The MariaDB driver also connects to MySQL. The MySQL driver (GPL) is not bundled.
  implementation("org.postgresql:postgresql:42.7.15")
  implementation("org.mariadb.jdbc:mariadb-java-client:3.5.11")
  implementation("org.xerial:sqlite-jdbc:3.55.0.0")
  // Oracle: Oracle Free Use Terms and Conditions (redistribution of the unchanged driver is allowed). SQL Server: MIT.
  implementation("com.oracle.database.jdbc:ojdbc11:23.26.4.0.0")
  implementation("com.microsoft.sqlserver:mssql-jdbc:13.6.3.jre11")
  // Apache-2.0. The shaded driver has its own Netty and Guava, so it does not meet the IDE copies.
  implementation("org.apache.cassandra:java-driver-core-shaded:4.19.4") { exclude(group = "org.slf4j") }
  // MIT (Jedis) and Apache-2.0 (MongoDB).
  // The IDE has its own SLF4J.
  implementation("redis.clients:jedis:8.1.0") { exclude(group = "org.slf4j") }
  implementation("org.mongodb:mongodb-driver-sync:5.17.0")
  // Apache-2.0. The compression libraries read compressed messages.
  implementation("org.apache.kafka:kafka-clients:4.4.0") { exclude(group = "org.slf4j") }
  // Apache-2.0. The Elasticsearch adapter reads and writes JSON with it.
  implementation("com.google.code.gson:gson:2.15.0")
  // SSH tunnels. BSD-3-Clause, no dependencies.
  implementation("com.github.mwiede:jsch:2.28.9")
  testImplementation("junit:junit:4.13.2")
  // Apache-2.0. Only the bridge compiles against it.
  "mongoLegacyImplementation"("org.mongodb:mongo-java-driver:3.12.14")
}

val mongoLegacyJar by tasks.registering(Jar::class) {
  archiveFileName = "restudio-mongo-legacy-bridge.jar"
  from(mongoLegacy.output)
}

/** The bridge and the legacy driver, as the plugin gets them in `lib/mongo-legacy/`. */
val mongoLegacyLibs by tasks.registering(Sync::class) {
  from(mongoLegacyJar)
  from(configurations.named("mongoLegacyRuntimeClasspath"))
  into(layout.buildDirectory.dir("mongo-legacy"))
}

tasks.prepareSandbox {
  from(mongoLegacyLibs) {
    into(pluginName.map { "$it/lib/mongo-legacy" })
  }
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
    id = "dev.restudio.data"
    name = "ReStudio Data"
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

tasks.test {
  // -Prestudio.data.docker=true also runs the tests against PostgreSQL and MySQL in Docker (DockerDatabasesTest).
  systemProperty("restudio.data.docker", providers.gradleProperty("restudio.data.docker").getOrElse("false"))
  // -Prestudio.agent.llm=http://127.0.0.1:8080/v1 also runs the agent against a real OpenAI-compatible server (AgentLiveTest).
  systemProperty("restudio.agent.llm", providers.gradleProperty("restudio.agent.llm").getOrElse(""))
  systemProperty("restudio.agent.model", providers.gradleProperty("restudio.agent.model").getOrElse(""))
  dependsOn(mongoLegacyLibs)
  systemProperty("restudio.data.mongoLegacyDir", layout.buildDirectory.dir("mongo-legacy").get().asFile.absolutePath)
}

// UI tests. They start a separate IDE with the built plugin through IDE Starter and UI Driver.
// The IDE has its own config and system folders, so it does not touch the dev IDE. Run: ./gradlew :data:uiTest.
// The normal test task does not run them. See src/uiTest/README.md.
val uiTestSourceSet: SourceSet = sourceSets.create("uiTest")

dependencies {
  intellijPlatform {
    testFramework(TestFrameworkType.Starter, configurationName = "uiTestImplementation")
  }
  "uiTestImplementation"("org.junit.jupiter:junit-jupiter:5.13.4")
  "uiTestImplementation"("org.jetbrains.kotlin:kotlin-stdlib:2.4.20")
  "uiTestImplementation"("org.xerial:sqlite-jdbc:3.55.0.0")
  // Starter needs the IntelliJ build of kotlinx.coroutines.
  "uiTestImplementation"("org.jetbrains.intellij.deps.kotlinx:kotlinx-coroutines-core-jvm:1.11.0-intellij-1")
  "uiTestRuntimeOnly"("org.junit.platform:junit-platform-launcher:1.13.4")
}

val uiTest by tasks.registering(Test::class) {
  description = "Starts an IDE with the data plugin and drives its UI (IDE Starter and UI Driver)."
  group = "verification"
  testClassesDirs = uiTestSourceSet.output.classesDirs
  classpath = uiTestSourceSet.runtimeClasspath
  useJUnitPlatform {
    excludeEngines("junit-vintage")
  }
  dependsOn(tasks.buildPlugin)
  // The tests run one IDE at a time.
  maxParallelForks = 1
  // CI runs the tests in parts at the same time (-Prestudio.uiTest.shard=1, 2 or 3). Each part takes about 10 minutes.
  // The last part runs all other classes, so a new test class always runs.
  providers.gradleProperty("restudio.uiTest.shard").orNull?.let { shard ->
    val parts = listOf(
      listOf("AgentUiTest", "TreeBulkUiTest", "ConsulUiTest", "ShortcutUiTest", "TypesUiTest", "RedisUiTest", "SearchUiTest", "SafetyUiTest"),
      listOf("LogsUiTest", "DailyWorkUiTest", "FilterAndLogUiTest", "ServerToolsUiTest", "DiscoverUiTest", "ConsoleUiTest"),
    )
    when (shard) {
      "1", "2" -> filter { parts[shard.toInt() - 1].forEach { includeTestsMatching("dev.restudio.data.ui.$it") } }
      "3" -> filter { parts.flatten().forEach { excludeTestsMatching("dev.restudio.data.ui.$it") } }
      else -> throw GradleException("restudio.uiTest.shard must be 1, 2 or 3, not $shard")
    }
  }
  outputs.upToDateWhen { false }
  val pluginArchive = tasks.buildPlugin.flatMap { it.archiveFile }
  val uiOut = layout.buildDirectory.dir("ui-test")
  val docker = providers.gradleProperty("restudio.data.docker").orElse("false")
  val idePath = providers.gradleProperty("restudio.uiTest.idePath").orElse(forkIdePath.map { file(it).parentFile.absolutePath })
  doFirst {
    systemProperty("path.to.build.plugin", pluginArchive.get().asFile.absolutePath)
    systemProperty("restudio.uiTest.out", uiOut.get().asFile.absolutePath)
    systemProperty("restudio.data.docker", docker.get())
    systemProperty("restudio.uiTest.idePath", idePath.get())
  }
  testLogging {
    events("passed", "failed", "skipped")
    showStandardStreams = true
    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
  }
}
