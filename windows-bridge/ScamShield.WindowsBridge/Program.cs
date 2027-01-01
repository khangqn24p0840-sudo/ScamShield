using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Windows.Automation;

namespace ScamShield.WindowsBridge;

internal static class Program
{
    private const int Port = 47655;
    private const int HeartbeatTimeoutSeconds = 10;
    private static readonly object StateLock = new();
    private static readonly string DataDirectory = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "ScamShieldVN", "WindowsBridge");
    private static readonly string KeyPath = Path.Combine(DataDirectory, "bridge.key");
    private static readonly string LogPath = Path.Combine(DataDirectory, "bridge.log");
    private static readonly string BridgeKey = LoadOrCreateKey();

    private static bool _sessionActive;
    private static DateTime _lastHeartbeatUtc = DateTime.MinValue;
    private static long _sequence;
    private static WindowSnapshot _snapshot = WindowSnapshot.Empty;

    [STAThread]
    private static async Task Main()
    {
        Directory.CreateDirectory(DataDirectory);
        Log("Bridge starting. Listener is restricted to 127.0.0.1.");

        using var listener = new TcpListener(IPAddress.Loopback, Port);
        try
        {
            listener.Start(8);
        }
        catch (Exception ex)
        {
            Log("Could not bind local bridge port: " + ex.Message);
            return;
        }

        WarningOverlay.Start();
        _ = CaptureLoopAsync();
        Log($"Listening on http://127.0.0.1:{Port}/");

        while (true)
        {
            TcpClient client;
            try
            {
                client = await listener.AcceptTcpClientAsync();
            }
            catch (Exception ex)
            {
                Log("Listener stopped: " + ex.Message);
                break;
            }

            _ = Task.Run(() => HandleClientAsync(client));
        }
    }

    private static async Task HandleClientAsync(TcpClient client)
    {
        using (client)
        {
            client.NoDelay = true;
            try
            {
                var stream = client.GetStream();
                using var reader = new StreamReader(stream, Encoding.ASCII, false, 4096, leaveOpen: true);
                var requestLine = await reader.ReadLineAsync();
                if (string.IsNullOrWhiteSpace(requestLine))
                    return;

                var firstSpace = requestLine.IndexOf(' ');
                var secondSpace = requestLine.IndexOf(' ', firstSpace + 1);
                if (firstSpace <= 0 || secondSpace <= firstSpace)
                {
                    await WriteResponseAsync(stream, 400, new { error = "Bad request" });
                    return;
                }

                string httpMethod = requestLine.Substring(0, firstSpace).Trim().ToUpperInvariant();
                string rawPath = requestLine.Substring(firstSpace + 1, secondSpace - firstSpace - 1).Trim();
                string requestPath = rawPath.Split('?', 2)[0];
                var query = ParseQuery(rawPath);
                var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
                string? headerLine;
                while (!string.IsNullOrEmpty(headerLine = await reader.ReadLineAsync()))
                {
                    var colon = headerLine.IndexOf(':');
                    if (colon > 0)
                        headers[headerLine[..colon].Trim()] = headerLine[(colon + 1)..].Trim();
                }

                // Only compare the local route path; never use query parameters for routing.
                
                if (requestPath.Equals("/health", StringComparison.Ordinal) && httpMethod.Equals("GET", StringComparison.Ordinal))
                {
                    await WriteResponseAsync(stream, 200, new { ok = true, service = "ScamShield Windows Bridge", version = 1 });
                    return;
                }

                if (!headers.TryGetValue("X-ScamShield-Key", out var suppliedKey) ||
                    !CryptographicOperations.FixedTimeEquals(
                        Encoding.UTF8.GetBytes(suppliedKey),
                        Encoding.UTF8.GetBytes(BridgeKey)))
                {
                    await WriteResponseAsync(stream, 401, new { error = "Pairing key is missing or invalid" });
                    return;
                }

                if (requestPath.Equals("/alert", StringComparison.Ordinal) && httpMethod.Equals("POST", StringComparison.Ordinal))
                {
                    var isActive = query.TryGetValue("active", out var activeValue) && activeValue == "1";
                    var level = query.TryGetValue("level", out var levelValue) && int.TryParse(levelValue, out var parsedLevel)
                        ? Math.Clamp(parsedLevel, 0, 2) : 0;
                    var score = query.TryGetValue("score", out var scoreValue) && int.TryParse(scoreValue, out var parsedScore)
                        ? Math.Clamp(parsedScore, 0, 100) : 0;
                    var processName = query.GetValueOrDefault("process", "");
                    var windowTitle = query.GetValueOrDefault("title", "");
                    if (isActive && level > 0 && !string.IsNullOrWhiteSpace(processName) && !string.IsNullOrWhiteSpace(windowTitle))
                    {
                        WarningOverlay.SetAlert(level, score, processName, windowTitle);
                        Log($"Windows warning border enabled for {processName} (level {level}, score {score}).");
                    }
                    else
                    {
                        WarningOverlay.Clear();
                    }

                    await WriteResponseAsync(stream, 200, new { visible = isActive && level > 0 });
                    return;
                }

                if (requestPath.Equals("/session/start", StringComparison.Ordinal) && httpMethod.Equals("POST", StringComparison.Ordinal))
                {
                    lock (StateLock)
                    {
                        _sessionActive = true;
                        _lastHeartbeatUtc = DateTime.UtcNow;
                    }
                    Log("Android client started a monitoring session.");
                    await WriteResponseAsync(stream, 200, new { running = true });
                    return;
                }

                if (requestPath.Equals("/session/stop", StringComparison.Ordinal) && httpMethod.Equals("POST", StringComparison.Ordinal))
                {
                    lock (StateLock)
                    {
                        _sessionActive = false;
                        _snapshot = WindowSnapshot.Empty with { Sequence = ++_sequence };
                    }
                    WarningOverlay.Clear();
                    Log("Android client stopped the monitoring session.");
                    await WriteResponseAsync(stream, 200, new { running = false });
                    return;
                }

                if (requestPath.Equals("/latest", StringComparison.Ordinal) && httpMethod.Equals("GET", StringComparison.Ordinal))
                {
                    WindowSnapshot snapshot;
                    bool active;
                    lock (StateLock)
                    {
                        _lastHeartbeatUtc = DateTime.UtcNow;
                        active = _sessionActive;
                        snapshot = _snapshot;
                    }

                    await WriteResponseAsync(stream, 200, new
                    {
                        running = active,
                        sequence = snapshot.Sequence,
                        windowTitle = snapshot.WindowTitle,
                        processName = snapshot.ProcessName,
                        text = snapshot.Text,
                        capturedAtUtc = snapshot.CapturedAtUtc
                    });
                    return;
                }

                await WriteResponseAsync(stream, 404, new { error = "Not found" });
            }
            catch (Exception ex)
            {
                Log("Request error: " + ex.GetType().Name + ": " + ex.Message);
                try { await WriteResponseAsync(client.GetStream(), 500, new { error = "Bridge request failed" }); }
                catch { }
            }
        }
    }

    private static async Task WriteResponseAsync<T>(NetworkStream stream, int status, T body)
    {
        var json = JsonSerializer.Serialize(body);
        var payload = Encoding.UTF8.GetBytes(json);
        var reason = status switch
        {
            200 => "OK",
            400 => "Bad Request",
            401 => "Unauthorized",
            404 => "Not Found",
            _ => "Internal Server Error"
        };
        var header = Encoding.ASCII.GetBytes(
            $"HTTP/1.1 {status} {reason}\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            $"Content-Length: {payload.Length}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n");
        await stream.WriteAsync(header);
        await stream.WriteAsync(payload);
        await stream.FlushAsync();
    }

    private static async Task CaptureLoopAsync()
    {
        while (true)
        {
            await Task.Delay(1_200);
            bool active;
            DateTime heartbeat;
            lock (StateLock)
            {
                active = _sessionActive;
                heartbeat = _lastHeartbeatUtc;
            }

            if (!active)
                continue;

            if ((DateTime.UtcNow - heartbeat).TotalSeconds > HeartbeatTimeoutSeconds)
            {
                lock (StateLock)
                {
                    _sessionActive = false;
                    _snapshot = WindowSnapshot.Empty with { Sequence = ++_sequence };
                }
                WarningOverlay.Clear();
                Log("Monitoring stopped because the Android heartbeat timed out.");
                continue;
            }

            var next = ForegroundWindowReader.Read();
            lock (StateLock)
            {
                if (!_sessionActive)
                    continue;

                if (next.WindowTitle != _snapshot.WindowTitle ||
                    next.ProcessName != _snapshot.ProcessName ||
                    next.Text != _snapshot.Text)
                {
                    _snapshot = next with
                    {
                        Sequence = ++_sequence,
                        CapturedAtUtc = DateTime.UtcNow.ToString("O")
                    };
                }
            }
        }
    }

    private static Dictionary<string, string> ParseQuery(string rawPath)
    {
        var result = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        var queryStart = rawPath.IndexOf('?');
        if (queryStart < 0 || queryStart == rawPath.Length - 1)
            return result;

        foreach (var item in rawPath[(queryStart + 1)..].Split('&', StringSplitOptions.RemoveEmptyEntries))
        {
            var separator = item.IndexOf('=');
            var rawKey = separator >= 0 ? item[..separator] : item;
            var rawValue = separator >= 0 ? item[(separator + 1)..] : "";
            var key = Uri.UnescapeDataString(rawKey.Replace('+', ' '));
            var value = Uri.UnescapeDataString(rawValue.Replace('+', ' '));
            if (!string.IsNullOrWhiteSpace(key))
                result[key] = value;
        }
        return result;
    }

    private static string LoadOrCreateKey()
    {
        Directory.CreateDirectory(DataDirectory);
        if (File.Exists(KeyPath))
        {
            var existing = File.ReadAllText(KeyPath).Trim();
            if (existing.Length >= 32)
                return existing;
        }

        var key = Convert.ToBase64String(RandomNumberGenerator.GetBytes(32))
            .TrimEnd('=').Replace('+', '-').Replace('/', '_');
        File.WriteAllText(KeyPath, key, new UTF8Encoding(false));
        return key;
    }

    private static void Log(string message)
    {
        try
        {
            Directory.CreateDirectory(DataDirectory);
            File.AppendAllText(LogPath,
                $"[{DateTime.Now:yyyy-MM-dd HH:mm:ss}] {message}{Environment.NewLine}",
                new UTF8Encoding(false));
        }
        catch { }
    }
}

internal sealed record WindowSnapshot(
    long Sequence,
    string WindowTitle,
    string ProcessName,
    string Text,
    string CapturedAtUtc)
{
    public static WindowSnapshot Empty { get; } = new(0, "", "", "", "");
}

internal static class ForegroundWindowReader
{
    private const int MaxElements = 700;
    private const int MaxTextLength = 14_000;

    [DllImport("user32.dll")]
    private static extern nint GetForegroundWindow();

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetWindowText(nint hWnd, StringBuilder text, int count);

    [DllImport("user32.dll")]
    private static extern uint GetWindowThreadProcessId(nint hWnd, out uint processId);

    public static WindowSnapshot Read()
    {
        try
        {
            var handle = GetForegroundWindow();
            if (handle == 0)
                return WindowSnapshot.Empty;

            var titleBuilder = new StringBuilder(512);
            GetWindowText(handle, titleBuilder, titleBuilder.Capacity);
            var title = titleBuilder.ToString().Trim();
            GetWindowThreadProcessId(handle, out var processId);
            var processName = GetProcessName(processId);

            if (string.IsNullOrWhiteSpace(title) || IsExcludedProcess(processName))
                return WindowSnapshot.Empty;

            var root = AutomationElement.FromHandle(handle);
            if (root is null)
                return new WindowSnapshot(0, title, processName, "", "");

            var parts = new List<string>();
            var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            var length = 0;

            // Read only text-like, visible UIA nodes. Edit/password fields are intentionally omitted.
            var descendants = root.FindAll(TreeScope.Descendants, Condition.TrueCondition);
            var count = Math.Min(descendants.Count, MaxElements);
            for (var index = 0; index < count && length < MaxTextLength; index++)
            {
                try
                {
                    var element = descendants[index];
                    var current = element.Current;
                    if (current.IsOffscreen || current.IsPassword)
                        continue;

                    var controlType = current.ControlType;
                    var candidate = "";

                    if (controlType == ControlType.Document &&
                        element.TryGetCurrentPattern(TextPattern.Pattern, out var patternObject))
                    {
                        candidate = ((TextPattern)patternObject)
                            .DocumentRange.GetText(Math.Min(5_000, MaxTextLength - length));
                    }
                    else if (controlType == ControlType.Text ||
                             controlType == ControlType.DataItem ||
                             controlType == ControlType.ListItem ||
                             controlType == ControlType.TreeItem ||
                             controlType == ControlType.Hyperlink)
                    {
                        candidate = current.Name;
                    }

                    candidate = Normalize(candidate);
                    if (candidate.Length < 2 || !seen.Add(candidate))
                        continue;

                    if (length + candidate.Length > MaxTextLength)
                        candidate = candidate[..(MaxTextLength - length)];
                    parts.Add(candidate);
                    length += candidate.Length + 1;
                }
                catch (ElementNotAvailableException) { }
                catch (InvalidOperationException) { }
                catch (COMException) { }
            }

            return new WindowSnapshot(0, title, processName, string.Join("\n", parts), "");
        }
        catch (Exception ex)
        {
            return new WindowSnapshot(0, "", "UIAutomationError", "", "");
        }
    }

    private static string GetProcessName(uint processId)
    {
        try { return Process.GetProcessById((int)processId).ProcessName; }
        catch { return ""; }
    }

    private static bool IsExcludedProcess(string processName)
    {
        var name = processName.ToLowerInvariant();
        return name.Contains("scamshield.windowsbridge") ||
               name is "hd-player" or "bluestacks" or "bluestacksappplayer" or "bstksvc" or "hd-agent";
    }

    private static string Normalize(string value) =>
        string.Join(" ", value.Replace('\r', ' ').Replace('\n', ' ')
            .Split(' ', StringSplitOptions.RemoveEmptyEntries)).Trim();
}
