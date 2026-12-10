namespace Shop.Domain.Tests;

// The IDE plugin tests use this file. Each line gives one diagnostic of a NuGet analyzer (xunit.analyzers)
// or of the .NET SDK analyzers. The .editorconfig file in this directory changes the severities.
public class AnalyzerSamples
{
    private readonly int _scale = 1;

    [Fact]
    public void BooleanEqual()
    {
        Assert.Equal(true, _scale == 1);
    }

    [Fact]
    public void NullEqual()
    {
        string? text = null;
        Assert.Equal(null, text);
    }

    public int Twice(int value) => value * 2;
}
