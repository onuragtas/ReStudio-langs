package dev.restudio.core.flutter

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import dev.restudio.core.sdk.SdkTools
import dev.restudio.core.sdk.install.ToolInstaller
import io.flutter.sdk.FlutterSdk
import io.flutter.sdk.FlutterSdkUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Gives the Flutter SDK to a Flutter project that has no Flutter SDK in the Flutter plugin.
 *
 * The SDK is the one that [SdkTools.FLUTTER] finds. When this computer has no Flutter SDK, the pinned SDK installs in the
 * background, and the project gets it after the install. The Flutter plugin only reads `flutter` from the PATH of the
 * IDE, and an IDE that starts from the Dock does not have the PATH of the login shell.
 */
class FlutterSdkActivity : ProjectActivity {
  override suspend fun execute(project: Project) {
    if (!readAction { FlutterSdkUtil.hasFlutterModules(project) }) return
    if (readAction { FlutterSdk.getFlutterSdk(project) } != null) return
    ToolInstaller.findOrInstall(project, SdkTools.FLUTTER) { configure(project) } ?: return
    withContext(Dispatchers.EDT) { configure(project) }
  }

  /** Sets the Flutter SDK of [project] and enables the Dart SDK in its Flutter modules. Call it on the EDT. */
  private fun configure(project: Project) {
    if (project.isDisposed || FlutterSdk.getFlutterSdk(project) != null) return
    val root = SdkTools.flutterSdkRoot()?.toString() ?: return
    if (!FlutterSdkUtil.isFlutterSdkHome(root)) return
    FlutterSdkUtil.setFlutterSdkPath(project, root)
    runWriteAction { FlutterSdkUtil.enableDartSdk(project) }
  }
}
