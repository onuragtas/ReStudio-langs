package dev.restudio.php

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.indexing.FileBasedIndex
import dev.restudio.php.include.IncludedDeclarations
import dev.restudio.php.include.IncludedScope
import dev.restudio.php.include.IncludedVariablesBridge
import dev.restudio.php.include.PhpIncludeIndex
import dev.restudio.php.include.PhpIncludedVariables
import dev.restudio.php.include.PhpProjectFiles
import dev.restudio.php.include.PhpSourceFile
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.NotificationMessage
import org.eclipse.lsp4j.jsonrpc.messages.ResponseMessage

/** In the sources of these tests, `%` stands for `$`. */
class IncludedVariablesTest : BasePlatformTestCase() {
  private fun php(text: String) = text.trimIndent().replace('%', '$')

  private class Files(sources: Map<String, String>) : PhpProjectFiles {
    val files = sources.mapValues { (path, text) -> PhpSourceFile(path, text) }
    override fun file(path: String) = files[path]
    override fun possibleIncluders(path: String): Collection<PhpSourceFile> =
      files.values.filter { file -> PhpIncludeIndex.includers(path).any { it in PhpIncludeIndex.keys(file) } }
    override fun constant(name: String) = files.values.firstOrNull { PhpIncludeIndex.constant(name) in PhpIncludeIndex.keys(it) }
  }

  private fun scope(target: String, vararg sources: Pair<String, String>): IncludedScope =
    PhpIncludedVariables(Files(sources.associate { (path, text) -> "/p/$path" to php(text) })).availableIn("/p/$target")

  private fun declarations(target: String, vararg sources: Pair<String, String>): Map<String, String> =
    scope(target, *sources).variables.mapValues { it.value.declaration }

  fun `test a glob loop gives the route files the app`() {
    val scope = scope("app/routes/integrations/checkout.php", "public/index.php" to """
      <?php
      use Slim\Slim;
      require __DIR__ . '/../vendor/autoload.php';
      %app = new Slim(['debug' => true]);
      foreach (glob(__DIR__ . '/../app/routes/*/*.php') as %file) {
          require_once %file;
      }
      %later = 1;
    """)
    val app = scope.variables.getValue("app")
    assertEquals("\$app = new \\Slim\\Slim();", app.declaration)
    assertEquals(listOf("/p/public/index.php", 3, 0), listOf(app.path, app.line, app.character))
    assertTrue("file" in scope.variables)
    assertFalse("later" in scope.variables)
  }

  fun `test the forms of an include path`() {
    for (include in listOf(
      "require 'routes/a.php';",
      "include_once('./routes/a.php');",
      "require __DIR__ . '/routes/a.php';",
      "require __DIR__ . DIRECTORY_SEPARATOR . 'routes' . DIRECTORY_SEPARATOR . 'a.php';",
      "require dirname(__FILE__) . '/routes/a.php';",
      "require dirname(__DIR__) . '/p/routes/a.php';",
      "require \"{%base}/routes/a.php\";",
      "require \"%base/routes/a.php\";",
      "require ROOT . '/routes/a.php';",
      "require UNKNOWN . 'routes/a.php';",
      "require base_path('routes/a.php');",
      "require sprintf('@s/routes/@s.php', __DIR__, %name);",
      "foreach (['a', 'b'] as %f) require \"routes/%f.php\";",
      "%all = ['x' => 'a', 'y' => 'b']; foreach (%all as %k => %f) { require __DIR__ . '/routes/' . %f . '.php'; }",
      "foreach (array_merge(glob(ROOT . '/x/*.php'), glob(ROOT . '/{routes,y}/*.php', GLOB_BRACE)) as %f) require %f;",
      "foreach (scandir(__DIR__ . '/routes') as %f) require __DIR__ . '/routes/' . %f;",
      "foreach (new DirectoryIterator(__DIR__ . '/routes') as %f) { if (%f->isFile()) require %f->getPathname(); }",
      "foreach (new RecursiveIteratorIterator(new RecursiveDirectoryIterator(ROOT)) as %f) require_once %f->getPathname();",
      "%load = function () use (%app) { require 'routes/a.php'; };",
    )) {
      val source = "<?php define('ROOT', __DIR__); %base = __DIR__; %app = new App(); $include"
      val text = source.replace('%', '$').replace('@', '%')
      val files = Files(mapOf("/p/index.php" to text, "/p/routes/a.php" to "<?php"))
      assertEquals(include, "\$app = new \\App();", PhpIncludedVariables(files).availableIn("/p/routes/a.php").variables["app"]?.declaration)
    }
  }

  fun `test an include of a different file gives nothing`() {
    for (include in listOf(
      "require 'other/a.php';", "require __DIR__ . '/a.php';", "require %unknown;", "require %dir . %class . '.php';",
      "foreach (glob(__DIR__ . '/routes/*.inc') as %f) require %f;", "// require 'routes/a.php';", "echo \"require 'routes/a.php'\";",
    )) {
      val sources = mapOf("/p/index.php" to "<?php %app = new App(); $include".replace('%', '$'))
      assertEquals(include, emptyMap<String, Any>(), PhpIncludedVariables(Files(sources)).availableIn("/p/routes/a.php").variables)
    }
  }

  fun `test a variable goes through more than one file`() {
    assertEquals(
      mapOf("app" to "\$app = \\Slim\\Factory\\AppFactory::create();", "db" to "\$db = new \\App\\Db();"),
      declarations(
        "routes/orders/list.php",
        "index.php" to "<?php\nrequire 'bootstrap.php';\nrequire 'routes.php';",
        "bootstrap.php" to "<?php\nnamespace App;\nuse Slim\\Factory\\AppFactory;\n%app = AppFactory::create(%container);\n%db = new Db();",
        "routes.php" to "<?php\nrequire __DIR__ . '/routes/orders/list.php';",
      ),
    )
  }

  fun `test files that include each other`() {
    val result = declarations("a.php", "a.php" to "<?php %x = new X(); require 'b.php';", "b.php" to "<?php %y = new Y(); require 'a.php';")
    assertEquals("\$y = new \\Y();", result["y"])
  }

  fun `test the types of the values`() {
    val result = declarations("view.php", "index.php" to """
      <?php
      namespace Shop;
      use Lib\{Http\Request, Container as Box};
      /** @var Box<Request> %documented */
      %documented = make();
      %box = new Box(%options);
      %request = %box->get(Request::class);
      %user = %box->users()->first(1, 2);
      %clone = %box;
      %items = %documented->items(1);
      %made = (new Box())->build();
      %config = require 'config.php';
      %kernel = require 'kernel.php';
      [%a, 'b' => %b] = pair();
      list(%c) = pair();
      %list['x'] = 1;
      %title = 'Home';
      %count = 3;
      %choice = %count ? new Box() : null;
      foreach (%rows as %key => %row) {
          try { run(); } catch (Box | Request %e) {}
      }
      include 'view.php';
    """, "config.php" to "<?php return ['a' => 1];", "kernel.php" to "<?php %k = new \\App\\Kernel(1); return %k;")
    fun check(name: String, declaration: String) = assertEquals(declaration.replace('%', '$'), result[name])
    check("documented", "/** @var \\Lib\\Container<\\Lib\\Http\\Request> %documented */ %documented = null;")
    check("box", "%box = new \\Lib\\Container();")
    check("request", "%request = (new \\Lib\\Container())->get(\\Lib\\Http\\Request::class);")
    check("user", "%user = (new \\Lib\\Container())->users()->first();")
    check("clone", "%clone = (new \\Lib\\Container());")
    check("items", "/** @var \\Lib\\Container<\\Lib\\Http\\Request> %documented */ %documented = null; %items = %documented->items();")
    check("made", "%made = (new \\Lib\\Container())->build();")
    check("config", "%config = [];")
    check("kernel", "%kernel = (new \\App\\Kernel());")
    check("title", "%title = '';")
    check("count", "%count = 0;")
    for (name in listOf("a", "b", "c", "choice", "key", "row")) check(name, "/** @var mixed %$name */ %$name = null;")
    check("list", "/** @var array %list */ %list = null;")
    check("e", "/** @var \\Lib\\Container|\\Lib\\Http\\Request %e */ %e = null;")
  }

  fun `test a function gives a view its own variables`() {
    val scope = scope("views/cart.php", "index.php" to "<?php %global = 1;", "src/View.php" to """
      <?php
      namespace App;
      class View {
          private %field = 1;
          public function cart(Cart %cart, ?string %title = null): void {
              %total = 0;
              include __DIR__ . '/../views/cart.php';
          }
          public function other(%hidden) {}
      }
    """)
    assertEquals(setOf("this", "cart", "title", "total"), scope.variables.keys)
    assertEquals("/** @var \\App\\Cart \$cart */ \$cart = null;", scope.variables.getValue("cart").declaration)
    assertEquals("/** @var \\App\\View \$this */;", scope.variables.getValue("this").declaration)
    assertNull(scope.dynamicSource)
  }

  fun `test extract makes each variable possible`() {
    val scope = scope("views/cart.php", "src/View.php" to "<?php function render(%name, %data) { extract(%data); require \"views/%name.php\"; }")
    assertNotNull(scope.dynamicSource)
    val text = IncludedDeclarations.add(php("<?php\necho %anything;"), scope).text
    assertEquals("<?php /** @var mixed \$anything */ \$anything = null;\necho \$anything;", text)
  }

  private val app = scope("a.php", "index.php" to "<?php\n%app = new App();\n%db = new Db();\nrequire 'a.php';")

  fun `test the declarations do not change the lines`() {
    val declaration = " \$app = new \\App();"
    for ((source, expected) in listOf(
      "<?php\n\n%app->run();" to "<?php$declaration\n\n%app->run();",
      "<?php\r\n%app->run();" to "<?php$declaration\r\n%app->run();",
      "<?php\ndeclare(strict_types=1);\n\nnamespace A;\nuse B;\n%app->run();" to "<?php\ndeclare(strict_types=1);\n\nnamespace A;$declaration\nuse B;\n%app->run();",
      "<?php declare(strict_types=1);\n%app->run();" to "<?php declare(strict_types=1);$declaration\n%app->run();",
      "<?php // text\nuse B;\n%app->run();" to "<?php // text\nuse B;$declaration\n%app->run();",
      "<html>\n<?= %app->name ?>" to "<html><?php$declaration ?>\n<?= %app->name ?>",
      "<?php\n%f = function () use (%app) {};" to "<?php$declaration\n%f = function () use (%app) {};",
    )) {
      assertEquals(expected.replace('%', '$'), IncludedDeclarations.add(source.replace('%', '$'), app).text)
    }
  }

  fun `test a file that does not use the variables stays as it is`() {
    for (source in listOf(
      "<?php\necho 1;", "<?php\n%app = 1;\necho %app;", "<?php\nfunction f(%app) { return %app; }", "<?php\nfunction f() { return %app; }",
      "<?php\n/** @var App %app */\n%app->run();", "<?php\nclass A { public %app; }",
    )) {
      val result = IncludedDeclarations.add(source.replace('%', '$'), app)
      assertEquals(source.replace('%', '$'), result.text)
      assertEmpty(result.unplaced)
    }
  }

  fun `test a file without a place for the declarations`() {
    val result = IncludedDeclarations.add("<?php echo \$app; ?>", app)
    assertEquals("<?php echo \$app; ?>", result.text)
    assertEquals(setOf("app"), result.unplaced)
  }

  private fun position(line: Int, character: Int) = Position(line, character)

  fun `test the bridge hides the declarations`() {
    val uri = "file:///p/a.php"
    val bridge = IncludedVariablesBridge { "file://$it" }
    val open = DidOpenTextDocumentParams(TextDocumentItem(uri, "php", 4, "<?php\n\$app->run();\n"))
    assertTrue(bridge.observe(NotificationMessage().apply { method = "textDocument/didOpen"; params = open }))
    assertEquals(listOf("/p/a.php"), bridge.openPaths())

    fun send(params: DidChangeTextDocumentParams) = bridge.observe(NotificationMessage().apply { method = "textDocument/didChange"; this.params = params })
    val update = bridge.update("/p/a.php", app)!!
    assertEquals(4, update.textDocument.version)
    assertFalse(send(update))
    assertEquals("<?php \$app = new \\App();\n\$app->run();\n", update.contentChanges.single().text)
    assertNull(bridge.update("/p/a.php", app))

    // An incremental change of the user goes out as a full text.
    val change = TextDocumentContentChangeEvent(Range(position(1, 6), position(1, 9)), "stop")
    val edit = DidChangeTextDocumentParams(VersionedTextDocumentIdentifier(uri, 5), listOf(change))
    assertTrue(send(edit))
    assertEquals("<?php \$app = new \\App();\n\$app->stop();\n", edit.contentChanges.single().text)
    assertNull(edit.contentChanges.single().range)

    fun answer(result: Any) = ResponseMessage().apply { id = "1"; this.result = result }.also(bridge::answer).result
    val inserted = Location(uri, Range(position(0, 6), position(0, 10)))
    val use = Location(uri, Range(position(1, 0), position(1, 4)))
    val source = Location("file:///p/index.php", Range(position(1, 0), position(1, 4)))
    assertEquals(listOf(source, use), answer(listOf(inserted, use)))
    assertEquals(Either.forLeft<Any, Any>(listOf(source)), answer(Either.forLeft<Any, Any>(listOf(inserted))))
    assertEquals(listOf(null, "x"), answer(listOf(null, "x")))

    val problems = PublishDiagnosticsParams(uri, listOf(Diagnostic(inserted.range, "in the declaration"), Diagnostic(use.range, "real")))
    bridge.answer(NotificationMessage().apply { method = "textDocument/publishDiagnostics"; params = problems })
    assertEquals(listOf(use.range), problems.diagnostics.map { it.range })
  }

  fun `test the index finds the includers`() {
    myFixture.addFileToProject("index.php", "<?php \$app = new App(); define('ROOT', __DIR__); require 'routes/a.php';")
    myFixture.addFileToProject("loop.php", "<?php foreach (glob('routes/*.php') as \$f) require \$f;")
    myFixture.addFileToProject("vendor/x/index.php", "<?php require 'routes/a.php';")
    val scope = com.intellij.psi.search.GlobalSearchScope.projectScope(project)
    fun files(key: String) = FileBasedIndex.getInstance().getContainingFiles(PhpIncludeIndex.NAME, key, scope).map { it.name to it.parent.name }.toSet()
    val found = PhpIncludeIndex.includers("/any/routes/a.php").flatMap { files(it) }
    assertEquals(setOf("index.php", "loop.php"), found.map { it.first }.toSet())
    assertFalse(found.any { it.second == "x" })
    assertEquals(setOf("index.php"), files(PhpIncludeIndex.constant("ROOT")).map { it.first }.toSet())
  }
}
