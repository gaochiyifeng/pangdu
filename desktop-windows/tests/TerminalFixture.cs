using System;
using System.Text;

// A literal echo fixture. This program has no interpreter and never executes input.
internal static class TerminalFixture
{
    public static void Main()
    {
        Console.OutputEncoding = new UTF8Encoding(false);
        Console.WriteLine("PANGDU_FIXTURE_READY");
        string line;
        int count = 0;
        while ((line = Console.ReadLine()) != null)
        {
            if (line == "fixture-local") Console.WriteLine("本机回显_OK");
            if (line == "fixture-peer") Console.WriteLine("PEER_OK_" + (++count));
        }
    }
}
