package dev.restudio.uitest

/** A word and the code around it. The context makes the place unique. */
class Word(val context: String, val word: String)

/** A small project of one language, and the places of the checks in it. */
class EditorSample(
  val name: String,
  val files: Map<String, String>,
  /** The file of the checks. It has the use of a function of another file. */
  val file: String,
  val use: Word,
  val declaration: Place,
  /** The words for the double click. */
  val words: List<Word>,
  /** A function with more than one use, and the code of its uses. */
  val declared: Word,
  val usages: List<String>,
  /** The number of the rendered comments in the file. */
  val comments: Int,
  /** A line in a long block, and the names that the breadcrumbs show for it. */
  val inBlock: String,
  val crumbs: List<String>,
  /** The code to write after [Edit.after], and the completion item or the problem that shows for it. */
  val completion: Edit,
  val problem: Edit,
  /** A text of the comment of [use], for the quick documentation. */
  val documentation: String,
  /** A line with a wrong indent, and the same line after "Reformat Code". */
  val unformatted: Edit?,
  /** The files with a path in a text, the text to click, and the name of the file that opens. */
  val paths: List<PathLink>,
)

class PathLink(val file: String, val text: Word, val target: String)

/** Writes [code] after the line that contains [after]. [expected] is the result. */
class Edit(val after: String, val code: String, val expected: String)

object EditorSamples {
  private fun body(line: (Int) -> String) = (1..60).joinToString("\n", transform = line)

  val go = EditorSample(
    name = "go",
    files = mapOf(
      "cities.go" to """
package main

import (
	"os"
	"path/filepath"
)

func cities() ([]byte, error) {
	if text, err := os.ReadFile("data/cities.json"); err == nil {
		return text, nil
	}
	return os.ReadFile(filepath.Join("data", "cities.json"))
}
""",
      "data/cities.json" to """["Ankara"]""",
      "go.mod" to "module example.com/shop\n\ngo 1.25",
      "catalog.go" to """
package main

// Catalog has the products.
type Catalog struct {
	version string
}

// Version returns the version of the catalog.
func (c Catalog) Version() string {
	return c.version
}

const (
	DisclosureTR = "tr"
	DisclosureEN = "en"
)
""",
      "main.go" to """
package main

import "fmt"

// Sum adds the numbers to the start value.
//
// The result is never negative.
func Sum(start int) int {
	total := start // a short comment here
${body { "\ttotal += $it" }}
	if total > 10 {
		total = total - 1
	}
	return total
}

func main() {
	catalog := Catalog{version: "1"}
	fmt.Println(catalog.Version(), DisclosureTR, Sum(1))
	fmt.Println("hello big world", DisclosureTR, Sum(2))
}
""",
    ),
    file = "main.go",
    use = Word("catalog.Version()", "Version"),
    declaration = Place("catalog.go", 9),
    words = listOf(
      Word("func Sum(start", "Sum"), Word("func Sum(start", "func"), Word("total := start", "total"), Word("a short comment", "short"),
      Word("catalog.Version()", "Version"), Word("hello big world", "big"),
    ),
    declared = Word("func Sum(start", "Sum"),
    usages = listOf("DisclosureTR, Sum(1)", "DisclosureTR, Sum(2)"),
    comments = 1,
    inBlock = "total += 40",
    crumbs = listOf("Sum"),
    completion = Edit("catalog := Catalog", "\tcatalog.Ver", "Version"),
    problem = Edit("catalog := Catalog", "\tcatalog.Missing()", "Missing"),
    documentation = "Version returns the version of the catalog",
    unformatted = Edit("catalog := Catalog", "fmt.Println(  1  )", "\tfmt.Println(1)"),
    paths = listOf(
      PathLink("cities.go", Word("ReadFile(\"data/cities.json", "cities"), "cities.json"),
      PathLink("cities.go", Word("Join(\"data\", \"cities.json", "cities"), "cities.json"),
    ),
  )

  /** index.php makes `$app` and includes routes.php. The file of the checks uses a variable of the file that includes it. */
  val php = EditorSample(
    name = "php",
    files = mapOf(
      "config.catalog.php" to "<?php\n\nreturn ['version' => '1'];",
      "bootstrap.php" to """
<?php

define('ROOT', __DIR__);
include __DIR__ . '/config.catalog.php';
echo file_get_contents(ROOT . '/data/cities.json');
""",
      "data/cities.json" to """["Ankara"]""",
      "composer.json" to """{"name": "example/shop", "autoload": {"psr-4": {"Shop\\": "src/"}}}""",
      "src/Catalog.php" to """
<?php

namespace Shop;

/** The products of the shop. */
class Catalog
{
    /**
     * Returns the version of the catalog.
     */
    public function version(): string
    {
        return '1';
    }
}
""",
      "index.php" to """
<?php

use Shop\Catalog;

${'$'}app = new Catalog();

require __DIR__ . '/routes.php';
""",
      "routes.php" to """
<?php

/**
 * Adds the numbers to the start value.
 *
 * @param int ${'$'}start the start value
 */
function sumAll(int ${'$'}start): int
{
    ${'$'}total = ${'$'}start; // a short comment here
${body { "    \$total += $it;" }}
    if (${'$'}total > 10) {
        ${'$'}total = ${'$'}total - 1;
    }
    return ${'$'}total;
}

echo ${'$'}app->version();
echo 'hello big world', sumAll(1);
echo sumAll(2);
""",
    ),
    file = "routes.php",
    use = Word("app->version()", "version"),
    declaration = Place("Catalog.php", 11),
    words = listOf(
      Word("function sumAll(int", "sumAll"), Word("function sumAll(int", "function"), Word("\$total = \$start;", "\$total"),
      Word("a short comment", "short"), Word("echo \$app->version()", "version"), Word("echo \$app->version()", "\$app"), Word("hello big world", "big"),
    ),
    declared = Word("function sumAll(int", "sumAll"),
    usages = listOf("sumAll(1)", "sumAll(2)"),
    comments = 1,
    inBlock = "total += 40",
    crumbs = listOf("sumAll"),
    completion = Edit("echo \$app->version()", "echo \$app->ver", "version"),
    problem = Edit("echo \$app->version()", "echo \$missing;", "missing"),
    documentation = "Returns the version of the catalog",
    unformatted = null,
    paths = listOf(
      PathLink("bootstrap.php", Word("/config.catalog.php", "catalog"), "config.catalog.php"),
      PathLink("bootstrap.php", Word("/data/cities.json", "cities"), "cities.json"),
    ),
  )

  val typescript = EditorSample(
    name = "typescript",
    files = mapOf(
      "src/cities.js" to """
import { readFileSync } from 'node:fs'

export const local = readFileSync('data/cities.json', 'utf8')
export const other = readFileSync(`${'$'}{import.meta.dirname}/../data/cities.json`, 'utf8')
""",
      "data/cities.json" to """["Ankara"]""",
      "package.json" to """{"name": "shop", "private": true, "type": "module"}""",
      // Reformat Code uses the code style and not the indent of the file, as in each IDE of the platform.
      ".editorconfig" to "root = true\n\n[*]\nindent_style = space\nindent_size = 2",
      "tsconfig.json" to """{"compilerOptions": {"target": "ES2022", "module": "ESNext", "moduleResolution": "bundler", "strict": true}, "include": ["src"]}""",
      "src/catalog.ts" to """
/** The products of the shop. */
export class Catalog {
  /** Returns the version of the catalog. */
  version(): string {
    return '1'
  }
}
""",
      "src/main.ts" to """
import { Catalog } from './catalog'

/**
 * Adds the numbers to the start value.
 *
 * @param start the start value
 */
function sumAll(start: number): number {
  let total = start // a short comment here
${body { "  total += $it" }}
  if (total > 10) {
    total = total - 1
  }
  return total
}

const catalog = new Catalog()
console.log(catalog.version(), 'hello big world', sumAll(1))
console.log(sumAll(2))
""",
    ),
    file = "src/main.ts",
    use = Word("catalog.version()", "version"),
    declaration = Place("catalog.ts", 4),
    words = listOf(
      Word("function sumAll(start", "sumAll"), Word("function sumAll(start", "function"), Word("let total = start", "total"),
      Word("a short comment", "short"), Word("catalog.version()", "version"), Word("hello big world", "big"),
    ),
    declared = Word("function sumAll(start", "sumAll"),
    usages = listOf("sumAll(1)", "sumAll(2)"),
    comments = 1,
    inBlock = "total += 40",
    crumbs = listOf("sumAll"),
    completion = Edit("const catalog = new", "catalog.ver", "version"),
    problem = Edit("const catalog = new", "catalog.missing()", "missing"),
    documentation = "Returns the version of the catalog",
    unformatted = Edit("let total = start", "      console.log(  1  )", "  console.log(1)"),
    paths = listOf(
      PathLink("src/cities.js", Word("'data/cities.json'", "cities"), "cities.json"),
      PathLink("src/cities.js", Word("/../data/cities.json", "cities"), "cities.json"),
    ),
  )

  val csharp = EditorSample(
    name = "csharp",
    files = mapOf(
      "Cities.cs" to """
namespace Shop;

public static class Cities
{
    public static string Read() => File.ReadAllText("data/cities.json");
    public static string Join() => File.ReadAllText(Path.Combine("data", "cities.json"));
}
""",
      "data/cities.json" to """["Ankara"]""",
      "Shop.csproj" to """
<Project Sdk="Microsoft.NET.Sdk">
  <PropertyGroup>
    <OutputType>Exe</OutputType>
    <TargetFramework>net10.0</TargetFramework>
    <Nullable>enable</Nullable>
    <ImplicitUsings>enable</ImplicitUsings>
  </PropertyGroup>
</Project>
""",
      "Catalog.cs" to """
namespace Shop;

/// <summary>The products of the shop.</summary>
public class Catalog
{
    /// <summary>Returns the version of the catalog.</summary>
    public string Version()
    {
        return "1";
    }
}
""",
      "Program.cs" to """
namespace Shop;

public static class Program
{
    /// <summary>Adds the numbers to the start value.</summary>
    /// <param name="start">The start value.</param>
    public static int SumAll(int start)
    {
        var total = start; // a short comment here
${body { "        total += $it;" }}
        if (total > 10)
        {
            total = total - 1;
        }
        return total;
    }

    public static void Main()
    {
        var catalog = new Catalog();
        Console.WriteLine(catalog.Version() + "hello big world" + SumAll(1));
        Console.WriteLine(SumAll(2));
    }
}
""",
    ),
    file = "Program.cs",
    use = Word("catalog.Version()", "Version"),
    declaration = Place("Catalog.cs", 7),
    words = listOf(
      Word("static int SumAll(int", "SumAll"), Word("public static int", "static"), Word("var total = start", "total"),
      Word("a short comment", "short"), Word("catalog.Version()", "Version"), Word("hello big world", "big"),
    ),
    declared = Word("static int SumAll(int", "SumAll"),
    usages = listOf("SumAll(1)", "SumAll(2)"),
    comments = 1,
    inBlock = "total += 40",
    crumbs = listOf("Program", "SumAll"),
    completion = Edit("var catalog = new", "        catalog.Ver", "Version"),
    problem = Edit("var catalog = new", "        catalog.Missing();", "Missing"),
    documentation = "Returns the version of the catalog",
    unformatted = Edit("var catalog = new", "   Console.WriteLine(  1  );", "        Console.WriteLine(1);"),
    paths = listOf(
      PathLink("Cities.cs", Word("(\"data/cities.json", "cities"), "cities.json"),
      PathLink("Cities.cs", Word("\"data\", \"cities.json", "cities"), "cities.json"),
    ),
  )
}
