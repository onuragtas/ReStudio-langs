// Takes the files of Maven Central from the mirror of Google. Maven Central limits the downloads of an address, and the
// runners of GitHub share their addresses. .github/gradle.sh uses this script.
val central = "https://repo.maven.apache.org/maven2"
val mirror = "https://maven-central.storage-download.googleapis.com/maven2/"

fun RepositoryHandler.useMirror() {
  withType<MavenArtifactRepository>().configureEach {
    if (url.toString().startsWith(central)) setUrl(mirror)
  }
}

beforeSettings {
  // The plugin portal sends Gradle to Maven Central for the files that it does not have. So the mirror comes first.
  pluginManagement.repositories.maven(mirror)
  pluginManagement.repositories.useMirror()
  dependencyResolutionManagement.repositories.useMirror()
}
allprojects {
  buildscript.repositories.useMirror()
  repositories.useMirror()
}
