using System;
using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using Microsoft.Win32.SafeHandles;

namespace LeafDropAI
{
    /// <summary>Runs the bundled Python desktop application and records its diagnostics.</summary>
    internal static class Launcher
    {
        private static readonly string[] ForeignEnvironment = {
            "PYTHONHOME", "PYTHONPATH", "PYTHONSTARTUP", "VIRTUAL_ENV", "CONDA_PREFIX",
            "CONDA_DEFAULT_ENV", "PYTHONUSERBASE"
        };

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        private static extern int MessageBox(IntPtr window, string text, string caption, uint type);

        [STAThread]
        private static int Main(string[] args)
        {
            bool smoke = Array.IndexOf(args, "--smoke-test") >= 0;
            RuntimePaths paths = null;
            var transcript = new StringBuilder();
            string failure = null;
            int exitCode = 1;
            try
            {
                paths = new RuntimePaths(smoke);
                paths.CreateDirectories();
                transcript.AppendLine("[" + DateTimeOffset.Now.ToString("o") + "] " +
                    (smoke ? "Starting offscreen Qt smoke test." : "Starting Qt desktop application."));
                exitCode = RunPython(paths, smoke, transcript);
                if (exitCode != 0)
                    failure = "内置 Python 异常退出，退出代码 " + exitCode + "。";
            }
            catch (Exception error)
            {
                failure = error.Message;
                transcript.AppendLine(error.ToString());
            }

            if (paths != null)
            {
                transcript.AppendLine("Python exit code: " + exitCode);
                try
                {
                    WriteLog(paths.LogFile, transcript.ToString(), smoke);
                }
                catch (Exception error)
                {
                    failure = (failure == null ? "" : failure + "\r\n") + "无法写入运行日志。" + error.Message;
                    if (exitCode == 0)
                        exitCode = 1;
                }
            }
            if (exitCode != 0 && !smoke)
                MessageBox(IntPtr.Zero, "LeafDrop AI 启动或运行失败。\r\n" + failure +
                    (paths == null ? "" : "\r\n\r\n日志文件：\r\n" + paths.LogFile), "LeafDrop AI", 0x10);
            return exitCode;
        }

        private static int RunPython(RuntimePaths paths, bool smoke, StringBuilder transcript)
        {
            string runtime = Path.Combine(paths.AppDirectory, "runtime");
            string python = Path.Combine(runtime, "python.exe");
            string runner = Path.Combine(paths.AppDirectory, "packaging", "runtime_runner.py");
            foreach (string required in new[] { python, runner, Path.Combine(paths.AppDirectory, "desktop_app.py") })
                if (!File.Exists(required))
                    throw new FileNotFoundException("安装文件缺失：" + required, required);

            var start = new ProcessStartInfo
            {
                FileName = python,
                Arguments = "-I -B -X utf8 " + QuotePath(runner) +
                    (smoke ? " --smoke-test" : " --gui") + " --app-dir " + QuotePath(paths.AppDirectory),
                WorkingDirectory = paths.DataDirectory,
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                StandardOutputEncoding = Encoding.UTF8,
                StandardErrorEncoding = Encoding.UTF8
            };
            foreach (string key in ForeignEnvironment)
                start.EnvironmentVariables.Remove(key);

            string inheritedPath = start.EnvironmentVariables["PATH"];
            start.EnvironmentVariables["PATH"] = runtime + ";" + Path.Combine(runtime, "DLLs") +
                (String.IsNullOrEmpty(inheritedPath) ? "" : ";" + inheritedPath);
            start.EnvironmentVariables["PYTHONUTF8"] = "1";
            start.EnvironmentVariables["PYTHONIOENCODING"] = "utf-8";
            start.EnvironmentVariables["MPLCONFIGDIR"] = Path.Combine(paths.DataDirectory, "matplotlib");
            start.EnvironmentVariables["XDG_CACHE_HOME"] = Path.Combine(paths.DataDirectory, "cache");
            start.EnvironmentVariables["QT_ENABLE_HIGHDPI_SCALING"] = "1";
            if (smoke)
                start.EnvironmentVariables["QT_QPA_PLATFORM"] = "offscreen";

            using (var child = new Process { StartInfo = start })
            {
                using (var job = new KillOnCloseJob())
                {
                    child.OutputDataReceived += delegate(object sender, DataReceivedEventArgs line)
                    {
                        AppendLine(transcript, line.Data);
                    };
                    child.ErrorDataReceived += delegate(object sender, DataReceivedEventArgs line)
                    {
                        AppendLine(transcript, line.Data);
                    };
                    if (!child.Start())
                        throw new InvalidOperationException("无法启动内置 Python。");
                    try
                    {
                        job.Assign(child);
                        child.BeginOutputReadLine();
                        child.BeginErrorReadLine();
                        // Wait for Python itself. Descendants can hold the redirected streams open.
                        while (!child.WaitForExit(Int32.MaxValue))
                        {
                        }
                    }
                    catch
                    {
                        if (!child.HasExited)
                        {
                            try { child.Kill(); }
                            catch (InvalidOperationException) { if (!child.HasExited) throw; }
                        }
                        throw;
                    }
                }
                child.WaitForExit(); // The job has closed. Drain both redirected streams.
                return child.ExitCode;
            }
        }

        private static void AppendLine(StringBuilder transcript, string line)
        {
            if (line != null)
                lock (transcript)
                    transcript.AppendLine(line);
        }

        private static void WriteLog(string path, string contents, bool overwrite)
        {
            using (var writerLock = new Mutex(false, @"Local\LeafDropAI.LogWriter"))
            {
                try { writerLock.WaitOne(); }
                catch (AbandonedMutexException) { /* The previous owner exited; this process owns the mutex. */ }
                try
                {
                    using (var writer = new StreamWriter(path, !overwrite, new UTF8Encoding(false)))
                        writer.Write(contents);
                }
                finally
                {
                    writerLock.ReleaseMutex();
                }
            }
        }

        private static string QuotePath(string path)
        {
            int trailingSlashes = path.Length - path.TrimEnd('\\').Length;
            return "\"" + path + new string('\\', trailingSlashes) + "\"";
        }
    }

    /// <summary>Resolves the installed application and per-user runtime paths.</summary>
    internal sealed class RuntimePaths
    {
        internal readonly string AppDirectory;
        internal readonly string DataDirectory;
        internal readonly string LogFile;

        internal RuntimePaths(bool smoke)
        {
            AppDirectory = AppDomain.CurrentDomain.BaseDirectory;
            string local = Environment.GetEnvironmentVariable("LOCALAPPDATA");
            string profile = Environment.GetEnvironmentVariable("USERPROFILE");
            if (String.IsNullOrEmpty(profile))
                profile = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
            DataDirectory = Path.GetFullPath(String.IsNullOrEmpty(local)
                ? Path.Combine(profile, ".leafdrop_ai")
                : Path.Combine(local, "LeafDropAI"));
            LogFile = Path.Combine(DataDirectory, "logs", smoke ? "smoke_test.log" : "runtime.log");
        }

        internal void CreateDirectories()
        {
            foreach (string name in new[] { "logs", "matplotlib", "cache" })
                Directory.CreateDirectory(Path.Combine(DataDirectory, name));
        }
    }

    /// <summary>Terminates the Python process tree when the launcher releases its job handle.</summary>
    internal sealed class KillOnCloseJob : IDisposable
    {
        private const int JobObjectExtendedLimitInformation = 9;
        private const uint JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x2000;
        private readonly SafeFileHandle handle;

        [StructLayout(LayoutKind.Sequential)]
        private struct BasicLimits
        {
            public long PerProcessUserTimeLimit, PerJobUserTimeLimit;
            public uint LimitFlags;
            public UIntPtr MinimumWorkingSetSize, MaximumWorkingSetSize;
            public uint ActiveProcessLimit;
            public UIntPtr Affinity;
            public uint PriorityClass, SchedulingClass;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct IoCounters
        {
            public ulong ReadOperationCount, WriteOperationCount, OtherOperationCount;
            public ulong ReadTransferCount, WriteTransferCount, OtherTransferCount;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct ExtendedLimits
        {
            public BasicLimits BasicLimitInformation;
            public IoCounters IoInfo;
            public UIntPtr ProcessMemoryLimit, JobMemoryLimit, PeakProcessMemoryUsed, PeakJobMemoryUsed;
        }

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern SafeFileHandle CreateJobObject(IntPtr attributes, string name);

        [DllImport("kernel32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool SetInformationJobObject(
            SafeFileHandle job, int infoClass, ref ExtendedLimits info, uint length);

        [DllImport("kernel32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool AssignProcessToJobObject(SafeFileHandle job, IntPtr process);

        internal KillOnCloseJob()
        {
            handle = CreateJobObject(IntPtr.Zero, null);
            if (handle.IsInvalid)
                throw new Win32Exception(Marshal.GetLastWin32Error(), "无法创建 Windows Job Object。");
            var limits = new ExtendedLimits();
            limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            if (!SetInformationJobObject(handle, JobObjectExtendedLimitInformation, ref limits, (uint)Marshal.SizeOf(limits)))
            {
                int error = Marshal.GetLastWin32Error();
                handle.Dispose();
                throw new Win32Exception(error, "无法配置 Windows Job Object。");
            }
        }

        internal void Assign(Process process)
        {
            if (!AssignProcessToJobObject(handle, process.Handle))
                throw new Win32Exception(Marshal.GetLastWin32Error(), "无法将内置 Python 加入 Windows Job Object。");
        }

        /// <summary>Release the handle and terminate any processes left in the job.</summary>
        public void Dispose()
        {
            handle.Dispose();
        }
    }
}
