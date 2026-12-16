// Compiles an expression of the debugger with the Roslyn of the .NET SDK.
//
// netcoredbg evaluates only a small part of C#. This program makes a class library with one static method that has the
// expression. Its parameters are the locals that the expression uses. The IDE loads the library into the debugged program,
// and netcoredbg then evaluates only a call with names.
//
// netcoredbg finds a method only when the name of each parameter type in the metadata is the name of the type of the value.
// This fails for List<int>, whose metadata name is List`1, and for a value in a variable of its base type. So each
// parameter has a type of its own with exactly the name that netcoredbg expects. C# cannot write such a name, so the
// compiler gets a placeholder of the same length, and the library gets the name after that.
//
// Arguments: the directory of Roslyn. Standard input: one JSON request in a line. Standard output: one JSON answer in a line.
#nullable disable
using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Reflection.PortableExecutable;
using System.Runtime.CompilerServices;
using System.Runtime.Loader;
using System.Text;
using System.Text.Json;
using Microsoft.CodeAnalysis;
using Microsoft.CodeAnalysis.CSharp;
using Microsoft.CodeAnalysis.CSharp.Syntax;
using Microsoft.CodeAnalysis.Text;

static class Start
{
    static void Main(string[] args)
    {
        AssemblyLoadContext.Default.Resolving += (context, name) =>
        {
            var path = Path.Combine(args[0], name.Name + ".dll");
            return File.Exists(path) ? context.LoadFromAssemblyPath(path) : null;
        };
        CultureInfo.DefaultThreadCurrentUICulture = CultureInfo.CurrentUICulture = CultureInfo.InvariantCulture;
        Serve();
    }

    // Roslyn is not on the path of the runtime. So the methods that use it start only after the handler is there.
    [MethodImpl(MethodImplOptions.NoInlining)]
    static void Serve()
    {
        var output = new StreamWriter(Console.OpenStandardOutput(), new UTF8Encoding(false)) { AutoFlush = true };
        var input = new StreamReader(Console.OpenStandardInput(), new UTF8Encoding(false));
        while (input.ReadLine() is { } line)
        {
            Answer answer;
            try
            {
                answer = new Evaluator(JsonSerializer.Deserialize<Request>(line)).Compile();
            }
            catch (Refusal e)
            {
                answer = new Answer { error = e.Message };
            }
            catch (Exception e)
            {
                answer = new Answer { error = e.ToString() };
            }
            output.WriteLine(JsonSerializer.Serialize(answer));
        }
    }
}

class Request
{
    public string source { get; set; }
    public string file { get; set; }
    /// <summary>The line of the frame, from 1.</summary>
    public int line { get; set; }
    public string expression { get; set; }
    /// <summary>The assemblies that the program loaded.</summary>
    public string[] modules { get; set; }
    public string output { get; set; }
    public string name { get; set; }
    /// <summary>The values that an earlier answer asked for.</summary>
    public Dictionary<string, Value> values { get; set; }
}

class Value
{
    /// <summary>The name of the type of the value, as netcoredbg gives it.</summary>
    public string type { get; set; }
    public bool isNull { get; set; }
    /// <summary>The value as netcoredbg shows it.</summary>
    public string text { get; set; }
}

class Answer
{
    /// <summary>The names whose values the next request must have.</summary>
    public string[] needs { get; set; }
    /// <summary>The expression for netcoredbg, with the locals as arguments.</summary>
    public string call { get; set; }
    public string error { get; set; }
}

class Refusal(string message) : Exception(message);

class Evaluator(Request request)
{
    const string This = "__this";

    static readonly Dictionary<string, (DateTime, MetadataReference)> References = new();
    static readonly CSharpParseOptions Parse = new(LanguageVersion.Preview, preprocessorSymbols: ["DEBUG", "TRACE"]);
    static readonly SymbolDisplayFormat Name = SymbolDisplayFormat.FullyQualifiedFormat;

    /// <summary>The names that the expression uses, with their types in the code of the frame.</summary>
    readonly Dictionary<string, ITypeSymbol> used = new();
    readonly List<int> places = new();
    List<(string path, MetadataReference reference)> references;
    SemanticModel model;
    INamedTypeSymbol type;

    public Answer Compile()
    {
        references = FindReferences();
        var tree = CSharpSyntaxTree.ParseText(request.source, Parse, request.file);
        var globals = GlobalUsings();
        var options = Options(OutputKind.ConsoleApplication);
        var program = CSharpCompilation.Create("frame", globals.Append(tree), references.Select(r => r.reference), options);
        model = program.GetSemanticModel(tree);
        FindPlaces(tree);
        type = Enclosing();

        var expression = SyntaxFactory.ParseExpression(request.expression.TrimEnd().TrimEnd(';'), options: Parse);
        var mistake = expression.GetDiagnostics().FirstOrDefault(d => d.Severity == DiagnosticSeverity.Error);
        if (mistake != null) throw new Refusal(Text(mistake));
        var code = Rewrite(expression);
        var missing = used.Keys.Where(name => request.values?.ContainsKey(name) != true).ToArray();
        if (missing.Length > 0) return new Answer { needs = missing };

        var first = Wrap(tree, globals, options, "object", $"return {code};");
        var result = first.model.GetTypeInfo(first.body.DescendantNodes().OfType<ReturnStatementSyntax>().Last().Expression).Type;
        string returns = "object", body = $"return {code};";
        if (result == null || result is IErrorTypeSymbol) returns = "object";
        else if (result.SpecialType == SpecialType.System_Void) body = $"{code}; return null;";
        else
        {
            // A query runs only when somebody reads it. The user wants its values, not the fields of the iterator.
            if (result is INamedTypeSymbol { TypeKind: TypeKind.Interface, Name: "IEnumerable" or "IOrderedEnumerable", TypeArguments.Length: 1 } query)
            {
                body = $"return global::System.Linq.Enumerable.ToArray({code});";
                result = program.CreateArrayTypeSymbol(query.TypeArguments[0]);
            }
            // The method cannot have a private type in its signature.
            var hidden = Nameable(result) && IsPrivate(result);
            if (hidden && result.TypeKind == TypeKind.Enum) body = $"return ({code}).ToString();";
            returns = hidden && result.TypeKind == TypeKind.Enum ? "string" : Nameable(result) && !hidden ? result.ToDisplayString(Name) : "object";
        }

        var wrapped = Wrap(tree, globals, options, returns, body);
        var error = wrapped.compilation.GetDiagnostics().FirstOrDefault(d => d.Severity == DiagnosticSeverity.Error);
        if (error != null) throw new Refusal(Text(error));
        var library = new MemoryStream();
        var emitted = wrapped.compilation.Emit(library);
        if (!emitted.Success) throw new Refusal(Text(emitted.Diagnostics.First(d => d.Severity == DiagnosticSeverity.Error)));
        File.WriteAllBytes(Path.Combine(request.output, request.name + ".dll"), Rename(library.ToArray()));
        var space = Namespace();
        return new Answer { call = $"{(space == "" ? "" : space + ".")}{request.name}.Run({string.Join(", ", parameters.Select(p => p.name))})" };
    }

    // The parameters

    /// <summary>The values that go into the method: the name for netcoredbg, the type in the signature, and its final name.</summary>
    readonly List<(string name, string placeholder, string type)> parameters = new();

    static readonly HashSet<string> Simple = ["bool", "char", "sbyte", "byte", "short", "ushort", "int", "uint", "long", "ulong", "float", "double", "string"];

    /// <summary>Writes the locals of the method, and fills <see cref="parameters"/>.</summary>
    (string signature, string locals, string types) Locals()
    {
        parameters.Clear();
        var signature = new List<string>();
        var locals = new StringBuilder();
        var types = new StringBuilder();
        foreach (var (name, declared) in used)
        {
            var value = request.values[name];
            var variable = name == "this" ? This : name;
            // The type of the frame can have type parameters. The type of the value has the real types.
            var of = Nameable(declared) ? declared.ToDisplayString(Name) : IsWritable(value.type) ? value.type : "object";
            if (value.isNull)
            {
                locals.AppendLine($"{of} {variable} = default;");
                continue;
            }
            var parameter = "__p" + parameters.Count;
            if (Simple.Contains(value.type.Replace("[]", "")))
            {
                // For a number in an object, netcoredbg would give the address of the object to a parameter for a number.
                if (declared is not { IsValueType: true } and not ITypeParameterSymbol && value.type != "string" && !value.type.EndsWith("[]"))
                {
                    if (!long.TryParse(value.text, out _) && value.text is not ("true" or "false")) throw new Refusal($"The expression cannot use '{name}', because it is a boxed {value.type}.");
                    locals.AppendLine($"{of} {variable} = ({of})(object)({value.type})({value.text});");
                    continue;
                }
                parameters.Add((name, null, null));
                signature.Add($"{value.type} {parameter}");
                locals.AppendLine($"{of} {variable} = ({of})(object){parameter};");
                continue;
            }
            var element = value.type;
            while (element.EndsWith("[]")) element = element[..^2];
            var suffix = value.type[element.Length..];
            // netcoredbg compares with the long name of these types, but only when they are not in an array.
            if (suffix == "" && element.EndsWith('?')) element = $"System.Nullable<{element[..^1]}>";
            if (suffix == "" && element == "decimal") element = "System.Decimal";
            var length = Encoding.UTF8.GetByteCount(element);
            var placeholder = ("__T" + parameters.Count + "_").PadRight(length, '_');
            if (placeholder.Length != length) throw new Refusal($"The name of the type '{element}' is too short.");
            parameters.Add((name, placeholder, element));
            signature.Add($"{placeholder}{suffix} {parameter}");
            if (declared.IsValueType && suffix == "")
            {
                // The same layout as the value, because the value is the only field.
                // A field cannot have a private type, but the number of a private enum is enough.
                var field = declared is INamedTypeSymbol { TypeKind: TypeKind.Enum } number ? number.EnumUnderlyingType.ToDisplayString(Name) : of;
                types.AppendLine($"struct {placeholder} {{ public {field} value; }}");
                locals.AppendLine($"{of} {variable} = ({of}){parameter}.value;");
            }
            else
            {
                types.AppendLine($"class {placeholder} {{ }}");
                locals.AppendLine($"{of} {variable} = global::System.Runtime.CompilerServices.Unsafe.As<{of}>({parameter});");
            }
        }
        return (string.Join(", ", signature), locals.ToString(), types.ToString());
    }

    /// <summary>The compiler knows the name that netcoredbg gives, for example `System.Collections.Generic.List&lt;int&gt;`.</summary>
    bool IsWritable(string name)
    {
        var parsed = SyntaxFactory.ParseTypeName(name, options: Parse);
        return !parsed.ContainsDiagnostics && parsed.ToFullString() == name
            && model.GetSpeculativeTypeInfo(places[0], parsed, SpeculativeBindingOption.BindAsTypeOrNamespace).Type is { } found && Nameable(found);
    }

    static bool IsPrivate(ITypeSymbol of) => of switch
    {
        IArrayTypeSymbol array => IsPrivate(array.ElementType),
        INamedTypeSymbol named => named.DeclaredAccessibility is Accessibility.Private or Accessibility.Protected or Accessibility.ProtectedAndInternal
            || named.TypeArguments.Any(IsPrivate) || (named.ContainingType != null && IsPrivate(named.ContainingType)),
        _ => false,
    };

    byte[] Rename(byte[] library)
    {
        foreach (var (_, placeholder, type) in parameters.Where(p => p.placeholder != null))
        {
            // The names are in the string table, each with a zero at its end.
            var from = Encoding.UTF8.GetBytes(placeholder + "\0");
            var at = library.AsSpan().IndexOf(from);
            if (at < 0) throw new Refusal($"The library has no type for '{type}'.");
            Encoding.UTF8.GetBytes(type).CopyTo(library, at);
        }
        return library;
    }

    static string Text(Diagnostic diagnostic) => $"{diagnostic.Id}: {diagnostic.GetMessage()}";

    // The program

    /// <summary>The loaded assemblies, and the assemblies next to them. The program loads an assembly only when it uses it.</summary>
    List<(string, MetadataReference)> FindReferences()
    {
        var loaded = request.modules.Where(File.Exists).ToList();
        var around = loaded.Select(Path.GetDirectoryName).Distinct().Where(d => d != request.output).SelectMany(d => Directory.GetFiles(d, "*.dll"));
        return loaded.Concat(around).Where(p => Path.GetDirectoryName(p) != request.output)
            .DistinctBy(p => Path.GetFileNameWithoutExtension(p), StringComparer.OrdinalIgnoreCase)
            .Select(p => (p, Reference(p))).Where(r => r.Item2 != null).ToList();
    }

    static MetadataReference Reference(string path)
    {
        var time = File.GetLastWriteTimeUtc(path);
        if (References.TryGetValue(path, out var known) && known.Item1 == time) return known.Item2;
        MetadataReference reference = null;
        try
        {
            using var reader = new PEReader(File.OpenRead(path));
            if (reader.HasMetadata) reference = MetadataReference.CreateFromFile(path);
        }
        catch (BadImageFormatException)
        {
        }
        References[path] = (time, reference);
        return reference;
    }

    /// <summary>The `global using` lines of the project: the ones of the SDK in `obj`, and the ones of the user.</summary>
    List<SyntaxTree> GlobalUsings()
    {
        var project = Path.GetDirectoryName(request.file);
        while (project != null && !(Directory.Exists(project) && Directory.EnumerateFiles(project, "*.csproj").Any())) project = Path.GetDirectoryName(project);
        if (project == null) return [];
        var made = Directory.Exists(Path.Combine(project, "obj"))
            ? Directory.GetFiles(Path.Combine(project, "obj"), "*.GlobalUsings.g.cs", SearchOption.AllDirectories).OrderByDescending(File.GetLastWriteTimeUtc).Take(1)
            : [];
        var skipped = new EnumerationOptions { RecurseSubdirectories = true, IgnoreInaccessible = true };
        var written = Directory.EnumerateFiles(project, "*.cs", skipped)
            .Where(f => f != request.file && !Path.GetRelativePath(project, f).Split(Path.DirectorySeparatorChar)[..^1].Any(d => d is "obj" or "bin" or "node_modules"))
            .Where(f => File.ReadLines(f).Any(l => l.StartsWith("global using ")));
        return made.Concat(written).Select(f =>
        {
            var root = CSharpSyntaxTree.ParseText(File.ReadAllText(f), Parse).GetCompilationUnitRoot();
            return CSharpSyntaxTree.ParseText(string.Concat(root.Usings.Where(u => u.GlobalKeyword != default).Select(u => u.ToFullString())), Parse);
        }).ToList();
    }

    // The frame

    /// <summary>The places where a name can have its meaning: the statement of the line, then the lambdas in it.</summary>
    void FindPlaces(SyntaxTree tree)
    {
        var text = tree.GetText();
        var line = text.Lines[Math.Clamp(request.line - 1, 0, text.Lines.Count - 1)];
        var start = line.Start + line.ToString().TakeWhile(char.IsWhiteSpace).Count();
        if (start < line.End && text[start] == '{') start++;
        var arrow = tree.GetRoot().DescendantNodes().OfType<ArrowExpressionClauseSyntax>().FirstOrDefault(a => a.Span.IntersectsWith(line.Span));
        places.Add(arrow != null && arrow.Expression.SpanStart > start ? arrow.Expression.SpanStart : start);
        places.AddRange(tree.GetRoot().DescendantNodes().OfType<LambdaExpressionSyntax>().Where(l => l.Span.IntersectsWith(line.Span)).Select(l => l.Body.SpanStart));
    }

    INamedTypeSymbol Enclosing()
    {
        for (var symbol = model.GetEnclosingSymbol(places[0]); symbol != null; symbol = symbol.ContainingSymbol)
            if (symbol is INamedTypeSymbol found) return found;
        return null;
    }

    string Namespace() => type?.ContainingNamespace is { IsGlobalNamespace: false } space ? space.ToDisplayString() : "";

    // The expression

    /// <summary>
    /// Gives the code of the expression for a static method in an other class: a local is a parameter, and a member of the
    /// class of the frame gets its receiver.
    /// </summary>
    string Rewrite(ExpressionSyntax expression)
    {
        var own = expression.DescendantNodesAndSelf().Select(node => node switch
        {
            ParameterSyntax p => p.Identifier.ValueText,
            SingleVariableDesignationSyntax v => v.Identifier.ValueText,
            FromClauseSyntax f => f.Identifier.ValueText,
            LetClauseSyntax l => l.Identifier.ValueText,
            JoinClauseSyntax j => j.Identifier.ValueText,
            JoinIntoClauseSyntax i => i.Identifier.ValueText,
            QueryContinuationSyntax q => q.Identifier.ValueText,
            _ => null,
        }).Where(name => name != null).ToHashSet();
        var changes = new List<TextChange>();
        foreach (var node in expression.DescendantNodesAndSelf())
        {
            if (node is ThisExpressionSyntax or BaseExpressionSyntax) changes.Add(new TextChange(node.Span, Receiver()));
            if (node is not SimpleNameSyntax name || own.Contains(name.Identifier.ValueText) || !IsFree(name)) continue;
            var replacement = Meaning(name);
            if (replacement != null) changes.Add(new TextChange(name.Identifier.Span, replacement));
        }
        return SourceText.From(expression.ToFullString()).WithChanges(changes.OrderBy(c => c.Span.Start)).ToString().Trim();
    }

    /// <summary>Not the name after a point, the name of an argument, or a member in an initializer.</summary>
    static bool IsFree(SimpleNameSyntax name) => name.Parent switch
    {
        MemberAccessExpressionSyntax access => access.Expression == name,
        MemberBindingExpressionSyntax => false,
        QualifiedNameSyntax qualified => qualified.Left == name,
        AliasQualifiedNameSyntax => false,
        NameColonSyntax or NameEqualsSyntax => false,
        AssignmentExpressionSyntax { Parent: InitializerExpressionSyntax } assignment => assignment.Left != name,
        _ => true,
    };

    string Receiver()
    {
        if (type == null) throw new Refusal("The frame has no 'this'.");
        used["this"] = type;
        return This;
    }

    string Meaning(SimpleNameSyntax name)
    {
        var text = name.Identifier.ValueText;
        foreach (var place in places)
        {
            var symbol = model.LookupSymbols(place, name: text).FirstOrDefault();
            switch (symbol)
            {
                case ILocalSymbol { HasConstantValue: true } constant when Nameable(constant.Type):
                    return $"(({constant.Type.ToDisplayString(Name)}){SymbolDisplay.FormatPrimitive(constant.ConstantValue, true, false) ?? "null"})";
                case ILocalSymbol local:
                    return Local(name, local.Type);
                case IParameterSymbol { ContainingSymbol: IMethodSymbol { MethodKind: MethodKind.Constructor } } parameter when IsPrimary(parameter):
                    var owner = Nameable(parameter.ContainingType) ? $"typeof({parameter.ContainingType.ToDisplayString(Name)})" : Receiver() + ".GetType()";
                    var field = $"{owner}.GetField(\"<{text}>P\", (global::System.Reflection.BindingFlags)36)";
                    return $"(({(Nameable(parameter.Type) ? parameter.Type.ToDisplayString(Name) : "object")}){field}.GetValue({Receiver()}))";
                case IParameterSymbol parameter:
                    return Local(name, parameter.Type);
                case IMethodSymbol { MethodKind: MethodKind.LocalFunction }:
                    throw new Refusal($"The expression cannot call the local function '{text}'.");
                case INamedTypeSymbol { ContainingType: { } outer } when Nameable(outer):
                    return $"{outer.ToDisplayString(Name)}.{name.Identifier.Text}";
                case IFieldSymbol or IPropertySymbol or IMethodSymbol or IEventSymbol:
                    return Member(name, symbol);
                case not null:
                    return null;
            }
        }
        // The class can have more parts in other files. They are only in the assembly.
        var part = Bases(Compiled(type)).SelectMany(t => t.GetMembers(text)).FirstOrDefault(m => m is IFieldSymbol or IPropertySymbol or IMethodSymbol or IEventSymbol);
        return part == null ? null : Member(name, part);
    }

    string Local(SimpleNameSyntax name, ITypeSymbol of)
    {
        // The method gets a copy of the value. So a change would have no effect, and the user would not see this.
        SyntaxNode top = name;
        var changes = top.Parent is AssignmentExpressionSyntax assignment && assignment.Left == top
            || top.Parent is PostfixUnaryExpressionSyntax { RawKind: (int)SyntaxKind.PostIncrementExpression or (int)SyntaxKind.PostDecrementExpression }
            || top.Parent is PrefixUnaryExpressionSyntax { RawKind: (int)SyntaxKind.PreIncrementExpression or (int)SyntaxKind.PreDecrementExpression }
            || top.Parent is ArgumentSyntax { RefKindKeyword.RawKind: (int)SyntaxKind.RefKeyword or (int)SyntaxKind.OutKeyword };
        if (changes) throw new Refusal($"The expression cannot change the variable '{name.Identifier.ValueText}'. Use 'Set Value' in the Variables view.");
        used[name.Identifier.Text] = of;
        return name.Identifier.Text;
    }

    string Member(SimpleNameSyntax name, ISymbol member)
    {
        if (!member.IsStatic) return $"{Receiver()}.{name.Identifier.Text}";
        // A `using static` of the file is also in the new class.
        return Bases(type).Any(t => SymbolEqualityComparer.Default.Equals(t.OriginalDefinition, member.ContainingType.OriginalDefinition)) || part(member)
            ? $"{member.ContainingType.ToDisplayString(Name)}.{name.Identifier.Text}"
            : null;

        bool part(ISymbol symbol) => Bases(Compiled(type)).Contains(symbol.ContainingType, SymbolEqualityComparer.Default);
    }

    static bool IsPrimary(IParameterSymbol parameter) =>
        parameter.ContainingSymbol.DeclaringSyntaxReferences.FirstOrDefault()?.GetSyntax() is TypeDeclarationSyntax;

    static IEnumerable<INamedTypeSymbol> Bases(INamedTypeSymbol of)
    {
        for (var t = of; t != null; t = t.BaseType) yield return t;
    }

    INamedTypeSymbol Compiled(INamedTypeSymbol of)
    {
        if (of == null) return null;
        var name = of.MetadataName;
        for (var outer = of.ContainingType; outer != null; outer = outer.ContainingType) name = outer.MetadataName + "+" + name;
        if (Namespace() != "") name = Namespace() + "." + name;
        return references.Select(r => (model.Compilation.GetAssemblyOrModuleSymbol(r.reference) as IAssemblySymbol)?.GetTypeByMetadataName(name)).FirstOrDefault(t => t != null);
    }

    /// <summary>The compiler can write the type in the code of an other method.</summary>
    static bool Nameable(ITypeSymbol of) => of switch
    {
        null or ITypeParameterSymbol or IErrorTypeSymbol => false,
        IArrayTypeSymbol array => Nameable(array.ElementType),
        IPointerTypeSymbol pointer => Nameable(pointer.PointedAtType),
        INamedTypeSymbol named => !named.IsAnonymousType && named.TypeArguments.All(Nameable) && (named.ContainingType == null || Nameable(named.ContainingType)),
        _ => true,
    };

    // The library

    (CSharpCompilation compilation, SemanticModel model, SyntaxNode body) Wrap(SyntaxTree tree, List<SyntaxTree> globals, CSharpCompilationOptions options, string returns, string body)
    {
        var root = tree.GetCompilationUnitRoot();
        var code = new StringBuilder();
        foreach (var alias in root.Externs) code.Append(alias.ToFullString());
        foreach (var use in root.Usings.Where(u => u.GlobalKeyword != default).Concat(root.Usings.Where(u => u.GlobalKeyword == default)))
            code.AppendLine(use.WithoutTrivia().ToFullString());
        var framework = references.Where(r => Path.GetFileName(r.path) == "System.Private.CoreLib.dll").Select(r => Path.GetDirectoryName(r.path)).FirstOrDefault();
        foreach (var (path, reference) in references.Where(r => Path.GetDirectoryName(r.path) != framework))
            if (model.Compilation.GetAssemblyOrModuleSymbol(reference) is IAssemblySymbol assembly)
                code.AppendLine($"[assembly: System.Runtime.CompilerServices.IgnoresAccessChecksTo({SymbolDisplay.FormatLiteral(assembly.Name, true)})]");
        // The runtime reads this attribute by its name. The program can then use the internal and the private members.
        code.AppendLine("namespace System.Runtime.CompilerServices { [System.AttributeUsage(System.AttributeTargets.Assembly, AllowMultiple = true)] sealed class IgnoresAccessChecksToAttribute : System.Attribute { public IgnoresAccessChecksToAttribute(string name) { } } }");
        var space = Namespace();
        if (space != "") code.AppendLine($"namespace {space} {{");
        foreach (var inner in root.DescendantNodes().OfType<BaseNamespaceDeclarationSyntax>().Where(n => n.Span.Contains(places[0]) || n is FileScopedNamespaceDeclarationSyntax))
            foreach (var use in inner.Usings) code.AppendLine(use.WithoutTrivia().ToFullString());
        code.AppendLine($"static unsafe class {request.name} {{");
        var (signature, locals, types) = Locals();
        code.AppendLine($"internal static {returns} Run({signature}) {{");
        code.AppendLine(locals);
        code.AppendLine(body);
        code.AppendLine(space == "" ? "} }" : "} } }");
        code.AppendLine(types);
        var made = CSharpSyntaxTree.ParseText(code.ToString(), Parse);
        var compilation = CSharpCompilation.Create(request.name, globals.Append(made), references.Select(r => r.reference), options.WithOutputKind(OutputKind.DynamicallyLinkedLibrary));
        var method = made.GetRoot().DescendantNodes().OfType<MethodDeclarationSyntax>().Last(m => m.Identifier.ValueText == "Run");
        return (compilation, compilation.GetSemanticModel(made), method.Body);
    }

    static CSharpCompilationOptions Options(OutputKind kind)
    {
        var options = new CSharpCompilationOptions(kind, allowUnsafe: true, metadataImportOptions: MetadataImportOptions.All, assemblyIdentityComparer: DesktopAssemblyIdentityComparer.Default);
        // The compiler has no public option for the access to private members. The scripting tools set this one too.
        var flags = typeof(CSharpCompilationOptions).GetProperty("TopLevelBinderFlags", BindingFlags.Instance | BindingFlags.NonPublic);
        if (flags != null) flags.SetValue(options, Enum.Parse(flags.PropertyType, "IgnoreAccessibility"));
        return options;
    }
}
