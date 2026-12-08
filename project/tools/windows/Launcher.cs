using System;
using System.ComponentModel;
using System.Diagnostics;
using System.IO;

internal static class Launcher
{
    private static int Run(string program, string arguments)
    {
        Console.WriteLine("\n> {0} {1}", program, arguments);
        var start = new ProcessStartInfo(program, arguments) { UseShellExecute = false };
        using (var process = Process.Start(start))
        {
            process.WaitForExit();
            return process.ExitCode;
        }
    }

    private static int RunWorkflow(bool interactive)
    {
        int result = Run("docker.exe", "info --format \"{{.OSType}}\"");
        if (result != 0)
        {
            Console.Error.WriteLine("Start Docker Desktop with the Linux engine, then try again.");
            return result;
        }

#if RUN
        result = Run("docker.exe", "compose -f compose.yaml up --no-build -d --wait frontend worker");
        if (result != 0)
        {
            Console.Error.WriteLine("If an application image is missing, run Build LedgerLog.exe first.");
            return result;
        }
        var portQuery = new ProcessStartInfo("docker.exe", "compose -f compose.yaml port frontend 8080")
        {
            UseShellExecute = false, RedirectStandardOutput = true
        };
        using (var query = Process.Start(portQuery))
        {
            string address = query.StandardOutput.ReadToEnd().Trim();
            query.WaitForExit();
            if (query.ExitCode != 0) return query.ExitCode;
            Uri consoleUrl;
            if (!Uri.TryCreate("http://" + address, UriKind.Absolute, out consoleUrl) || !consoleUrl.IsLoopback)
            {
                Console.Error.WriteLine("Could not identify the local console address: " + address);
                return 1;
            }
            Console.WriteLine("LedgerLog is ready at " + consoleUrl);
            if (interactive) Process.Start(new ProcessStartInfo(consoleUrl.AbsoluteUri) { UseShellExecute = true });
        }
        return 0;
#else
        string commandShell = Path.Combine(Environment.SystemDirectory, "cmd.exe");
#if BUILD
        result = Run(commandShell, "/d /c mvn.cmd -B -ntp -DskipTests package");
        if (result != 0) return result;
        return Run("docker.exe", "compose -f compose.yaml --profile demo build");
#else
        result = Run(commandShell, "/d /c mvn.cmd -B -ntp \"-Dtest=*Test,PostgresRegistrationIT\" verify");
        if (result != 0) return result;

        // Only this invocation owns the project cleaned up below.
        string project = "ledgerlog-suite-" + Guid.NewGuid().ToString("N").Substring(0, 12);
        string compose = "compose -p " + project + " -f compose.test.yaml ";
        try
        {
            result = Run("docker.exe", compose + "run --build --rm -T test-suite");
        }
        finally
        {
            int cleanup = Run("docker.exe", compose + "down --volumes --rmi local");
            if (result == 0) result = cleanup;
        }
        Console.WriteLine("Docker reports: " + Path.GetFullPath("../test-results"));
        return result;
#endif
#endif
    }

    private static int Main(string[] args)
    {
        int result = 1;
        bool interactive = Array.IndexOf(args, "--no-pause") < 0 && !Console.IsInputRedirected;
        try
        {
            Directory.SetCurrentDirectory(Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "project"));
            result = RunWorkflow(interactive);
        }
        catch (DirectoryNotFoundException)
        {
            Console.Error.WriteLine("Keep this launcher beside the project folder.");
        }
        catch (Win32Exception error)
        {
            Console.Error.WriteLine("Could not start a required program: " + error.Message);
        }

        Console.WriteLine(result == 0 ? "\nSUCCESS" : "\nFAILED (exit " + result + ")");
        if (interactive)
        {
            Console.WriteLine("Press any key to close.");
            Console.ReadKey(true);
        }
        return result;
    }
}
