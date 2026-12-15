package dev.restudio.uitest

import com.intellij.driver.client.Driver
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.ui.components.common.JEditorUiComponent
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.waitForProjectOpen
import dev.restudio.data.ui.UiTestIde
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The tools of a project: the test runners, the linters, the formatters and the live templates. */
class ToolsUiTest {
  @Test
  fun web() {
    val project = UiTestIde.newProject("tools-web").writeFiles(mapOf(
      "package.json" to """{ "name": "shop", "private": true, "type": "module",
        "devDependencies": { "vitest": "^4.0.0", "prettier": "^3.6.0", "eslint": "^9.30.0", "typescript": "^5.9.0" } }""",
      ".prettierrc" to "{ \"semi\": false, \"singleQuote\": true }",
      "eslint.config.js" to "export default [{ files: ['**/*.js'], rules: { eqeqeq: 'error' } }]",
      "src/compare.js" to "export function same(a, b) {\n  return a == b\n}",
      "src/ugly.ts" to "export const name   =  \"ada\";\nexport function   hello( who:string ){return \"hi \"+who;}",
      "src/sum.ts" to "export function sum(a: number, b: number): number {\n  return a + b\n}",
      "src/sum.test.ts" to "import { expect, test } from 'vitest'\nimport { sum } from './sum'\n\ntest('adds', () => {\n  expect(sum(1, 2)).toBe(3)\n})\n\ntest('is wrong', () => {\n  expect(sum(1, 2)).toBe(4)\n})",
    ))
    project.run("npm", "install", "--no-audit", "--no-fund")
    UiTestIde.run("tools-web", project) {
      waitForProjectOpen(3.minutes)
      checks("tools-web") {
        check("a Vitest test that passes") { runTest("src/sum.test.ts", "test('adds'", "1 test passed") }
        check("a Vitest test that fails") { runTest("src/sum.test.ts", "test('is wrong'", "1 test failed") }
        check("ESLint shows its problem") { waitForProblem(open("src/compare.js"), "===") }
        check("reformat code uses the Prettier of the project") {
          reformat("src/ugly.ts", "export const name = 'ada'\n", "function hello(who: string) {\n")
        }
        paintWindows("tools-web")
      }
    }
  }

  @Test
  fun php() {
    val project = UiTestIde.newProject("tools-php").writeFiles(mapOf(
      "composer.json" to """{ "name": "restudio/shop", "require-dev": { "phpunit/phpunit": "^12.0", "friendsofphp/php-cs-fixer": "^3.90" },
        "autoload": { "psr-4": { "App\\": "src/" } }, "autoload-dev": { "psr-4": { "Tests\\": "tests/" } } }""",
      "phpunit.xml" to "<phpunit bootstrap=\"vendor/autoload.php\"><testsuites><testsuite name=\"all\"><directory>tests</directory></testsuite></testsuites></phpunit>",
      "phpstan.neon" to "parameters:\n    level: 6\n    paths:\n        - src",
      ".php-cs-fixer.php" to "<?php\n\nreturn (new PhpCsFixer\\Config())->setUnsupportedPhpVersionAllowed(true)->setRules(['@PSR12' => true, 'single_quote' => true]);",
      "examples/Ugly.php" to "<?php\n\nnamespace App;\n\nclass Ugly{\n  function hello(\$who){ return \"hi\"; }\n}",
      "src/Price.php" to "<?php\n\nnamespace App;\n\nclass Price\n{\n    public function total(int \$value): int\n    {\n        return \$value + 1;\n    }\n\n    public function name(): string\n    {\n        return 42;\n    }\n}",
      // This file is not in the paths of PHPStan. A syntax error hides the problems of the other files.
      "examples/Loop.php" to "<?php\n\nnamespace App;\n\nclass Loop\n{\n    public function run(): void\n    {\n        fore\n    }\n}",
      "tests/PriceTest.php" to "<?php\n\nnamespace Tests;\n\nuse App\\Price;\nuse PHPUnit\\Framework\\TestCase;\n\nclass PriceTest extends TestCase\n{\n    public function testTotal(): void\n    {\n        \$this->assertSame(2, (new Price())->total(1));\n    }\n\n    public function testWrong(): void\n    {\n        \$this->assertSame(3, (new Price())->total(1));\n    }\n}",
    ))
    project.run("composer", "install", "--no-interaction", "--quiet")
    UiTestIde.run("tools-php", project) {
      waitForProjectOpen(3.minutes)
      checks("tools-php") {
        check("a PHPUnit test that passes") { runTest("tests/PriceTest.php", "function testTotal", "1 test passed") }
        check("a PHPUnit test that fails") { runTest("tests/PriceTest.php", "function testWrong", "1 test failed") }
        check("PHPStan shows its problem") {
          val editor = open("src/Price.php")
          editor.action("RestudioPhp.RunPhpStan")
          waitForProblem(editor, "PHPStan:")
        }
        check("reformat code uses the PHP CS Fixer of the project") { reformat("examples/Ugly.php", "class Ugly\n{\n", "return 'hi';") }
        check("a live template writes a loop") { expandTemplate("examples/Loop.php", "fore", "foreach (") }
        paintWindows("tools-php")
      }
    }
  }

  @Test
  fun pest() {
    val project = UiTestIde.newProject("tools-pest").writeFiles(mapOf(
      "composer.json" to """{ "name": "restudio/pest", "require-dev": { "pestphp/pest": "^4.0" },
        "config": { "allow-plugins": { "pestphp/pest-plugin": true } } }""",
      "phpunit.xml" to "<phpunit bootstrap=\"vendor/autoload.php\"><testsuites><testsuite name=\"all\"><directory>tests</directory></testsuite></testsuites></phpunit>",
      "tests/SumTest.php" to "<?php\n\ntest('adds', function () {\n    expect(1 + 2)->toBe(3);\n});\n\nit('is wrong', function () {\n    expect(1 + 2)->toBe(4);\n});",
    ))
    project.run("composer", "install", "--no-interaction", "--quiet")
    UiTestIde.run("tools-pest", project) {
      waitForProjectOpen(3.minutes)
      checks("tools-pest") {
        check("a Pest test that passes") { runTest("tests/SumTest.php", "test('adds'", "1 test passed") }
        check("a Pest test that fails") { runTest("tests/SumTest.php", "it('is wrong'", "1 test failed") }
        paintWindows("tools-pest")
      }
    }
  }

  @Test
  fun jestAndVue() {
    val project = UiTestIde.newProject("tools-vue").writeFiles(mapOf(
      "package.json" to """{ "name": "shop-vue", "private": true,
        "dependencies": { "vue": "^3.5.0" }, "devDependencies": { "jest": "^30.0.0", "typescript": "^5.9.0" } }""",
      "tsconfig.json" to """{ "compilerOptions": { "strict": true, "target": "ES2022", "module": "ESNext", "moduleResolution": "bundler", "lib": ["ES2022", "DOM"] }, "include": ["src"] }""",
      "src/price.ts" to "export function withTax(value: number): number {\n  return value * 1.2\n}",
      "src/Price.vue" to "<script setup lang=\"ts\">\nimport { withTax } from './price'\n\nconst total: string = withTax(10)\n</script>\n\n<template>\n  <b>{{ total }}</b>\n</template>",
      "sum.js" to "module.exports = (a, b) => a + b",
      "sum.test.js" to "const sum = require('./sum')\n\ntest('adds', () => {\n  expect(sum(1, 2)).toBe(3)\n})\n\ntest('is wrong', () => {\n  expect(sum(1, 2)).toBe(4)\n})",
    ))
    project.run("npm", "install", "--no-audit", "--no-fund")
    UiTestIde.run("tools-vue", project) {
      waitForProjectOpen(3.minutes)
      checks("tools-vue") {
        check("a Jest test that passes") { runTest("sum.test.js", "test('adds'", "1 test passed") }
        check("a Jest test that fails") { runTest("sum.test.js", "test('is wrong'", "1 test failed") }
        check("a type error in a Vue file is a problem") { waitForProblem(open("src/Price.vue"), "not assignable") }
        check("go to declaration leaves the Vue file") { waitForServer("src/Price.vue", "= withTax(10)", "withTax", Place("price.ts", 1)) }
        paintWindows("tools-vue")
      }
    }
  }

  @Test
  fun go() {
    val project = UiTestIde.newProject("tools-go").writeFiles(mapOf(
      "go.mod" to "module example.com/shop\n\ngo 1.24",
      // The run after a save is off by default.
      ".idea/restudio-go.xml" to """<project version="4"><component name="RestudioGoSettings"><option name="golangciLintOnSave" value="true" /></component></project>""",
      ".golangci.yml" to "version: \"2\"\nlinters:\n  default: none\n  enable:\n    - errcheck",
      "main.go" to "package main\n\nimport \"os\"\n\nfunc main() {\n\tos.Remove(\"old.txt\")\n}",
      "ugly.go" to "package main\n\nfunc hello( who string )string{\nreturn \"hi \"+who\n}",
      "loop.go" to "package main\n\nfunc loop() {\n\tfori\n}",
    ))
    UiTestIde.run("tools-go", project) {
      waitForProjectOpen(3.minutes)
      checks("tools-go") {
        check("reformat code uses the Go style") {
          waitForServerProblem("loop.go", "fori")
          reformat("ugly.go", "func hello(who string) string {\n\treturn \"hi \" + who\n}")
        }
        check("a live template writes a loop") { expandTemplate("loop.go", "fori", "for i := 0; i < ") }
        check("golangci-lint shows its problem after a save") {
          val editor = open("main.go")
          editor.text = editor.text.replace("old.txt", "older.txt")
          invokeAction("SaveAll", now = false)
          waitForProblem(editor, "errcheck")
        }
        paintWindows("tools-go")
      }
    }
  }

  private fun Driver.runTest(path: String, declaration: String, result: String) {
    clickRunIcon(open(path).getLineNumber(declaration), "Run")
    waitForText("//div[@class='InternalDecoratorImpl']", result, timeout = 2.minutes)
  }

  /** Waits for a problem with [text]. The first run of a tool can download it. */
  private fun Driver.waitForProblem(editor: JEditorUiComponent, text: String) {
    waitFor("A problem has '$text'", 3.minutes, interval = 1.seconds, getter = { problems(editor) }) { found -> found.any { text in it } }
  }

  private fun Driver.waitForServerProblem(path: String, text: String) = waitForProblem(open(path), text)

  /** Expands the live template after the only use of [abbreviation] in the file, as the Tab key does. */
  private fun Driver.expandTemplate(path: String, abbreviation: String, expected: String) {
    val editor = open(path)
    val original = editor.text
    editor.moveCaretToOffset(original.lastIndexOf(abbreviation) + abbreviation.length)
    editor.action("ExpandLiveTemplateByTab")
    waitFor("The editor has '$expected'", 20.seconds, getter = { editor.text }) { expected in it }
    editor.escape()
    editor.text = original.replace(abbreviation, "")
  }

  /** Reformats the file until it has the [expected] texts. The language server can need a moment to read a file that just opened. */
  private fun Driver.reformat(path: String, vararg expected: String) {
    val editor = open(path)
    waitFor("The code has the new style", 60.seconds, interval = 5.seconds, getter = {
      editor.action("ReformatCode")
      Thread.sleep(1000)
      editor.text
    }) { text -> expected.all { it in text } }
  }

  private fun Path.run(vararg command: String) {
    val process = ProcessBuilder(*command).directory(toFile()).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    check(process.waitFor() == 0) { "${command.toList()}: $output" }
  }
}
