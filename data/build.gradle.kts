import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
  id("org.jetbrains.kotlin.jvm")
  id("org.jetbrains.intellij.platform")
}

version = providers.gradleProperty("restudio.version").get()

repositories {
  mavenCentral()
  intellijPlatform {
    defaultRepositories()
  }
}

dependencies {
  intellijPlatform {
    intellijIdea(providers.gradleProperty("restudio.platformVersion"))
    bundledPlugin("org.jetbrains.plugins.textmate")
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
}
