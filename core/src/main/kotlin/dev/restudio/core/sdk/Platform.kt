package dev.restudio.core.sdk

import com.intellij.openapi.util.SystemInfoRt
import com.intellij.util.system.CpuArch

/**
 * An operating system and a CPU that ReStudio has an installer for.
 *
 * A download recipe can differ for each platform. [CURRENT] selects the recipe for this computer.
 */
enum class Platform {
  MAC_ARM64,
  MAC_X64,
  LINUX_ARM64,
  LINUX_X64;

  companion object {
    /** The platform of this computer, or `null` when ReStudio has no installer for it, for example Windows. */
    val CURRENT: Platform? = of(SystemInfoRt.isMac, SystemInfoRt.isLinux, CpuArch.fromString(System.getProperty("os.arch")))

    /** Returns the platform for the operating system and [cpu], or `null` when ReStudio does not support it. */
    fun of(mac: Boolean, linux: Boolean, cpu: CpuArch): Platform? = when {
      mac && cpu == CpuArch.ARM64 -> MAC_ARM64
      mac && cpu == CpuArch.X86_64 -> MAC_X64
      linux && cpu == CpuArch.ARM64 -> LINUX_ARM64
      linux && cpu == CpuArch.X86_64 -> LINUX_X64
      else -> null
    }
  }
}
