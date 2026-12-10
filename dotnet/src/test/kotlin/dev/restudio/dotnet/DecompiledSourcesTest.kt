package dev.restudio.dotnet

import dev.restudio.dotnet.lsp.DecompiledSources
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The paths come from the definition results of Roslyn LS 5.13 (LSP probe, case roslyn-library). */
class DecompiledSourcesTest {
  @Test
  fun `a decompiled NuGet or BCL type is read-only`() {
    assertTrue(DecompiledSources.isDecompiled(
      "/var/folders/10/n_vhmglx1q5gd8dl64stjrjr0000gn/T/MetadataAsSource/6c910e62d84b45aebd692c06c22006ed/" +
        "DecompilationMetadataAsSourceFileProvider/a6af4282f72e4f5c81b6ffa997d6fbf2/BackgroundService.cs",
    ))
    assertTrue(DecompiledSources.isDecompiled("C:\\Users\\dev\\AppData\\Local\\Temp\\MetadataAsSource\\abc\\Task.cs"))
  }

  @Test
  fun `a project file is not read-only`() {
    assertFalse(DecompiledSources.isDecompiled("/Users/dev/shop/src/Shop.Domain/Product.cs"))
    assertFalse(DecompiledSources.isDecompiled("/Users/dev/MetadataAsSource/Product.cs"))
    assertFalse(DecompiledSources.isDecompiled("/tmp/MetadataAsSource/abc/notes.txt"))
  }
}
