using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Threading;

namespace ScamShield.WindowsBridge;

/// <summary>
/// Draws a click-through warning frame over the exact foreground window that
/// produced a ScamShield warning. It never activates or takes input from that window.
/// </summary>
internal static class WarningOverlay
{
    private const int GwlExStyle = -20;
    private const long WsExTransparent = 0x00000020L;
    private const long WsExToolWindow = 0x00000080L;
    private const long WsExNoActivate = 0x08000000L;
    private const uint SwpNoActivate = 0x0010;
    private const uint SwpShowWindow = 0x0040;
    private static readonly nint HwndTopmost = new(-1);

    private static readonly object Gate = new();
    private static string _targetProcess = "";
    private static string _targetTitle = "";
    private static int _level;
    private static int _score;
    private static Thread? _thread;
    private static Window? _window;
    private static Border? _frame;

    public static void Start()
    {
        lock (Gate)
        {
            if (_thread?.IsAlive == true)
                return;

            _thread = new Thread(Run)
            {
                IsBackground = true,
                Name = "ScamShield-WindowsWarningOverlay"
            };
            _thread.SetApartmentState(ApartmentState.STA);
            _thread.Start();
        }
    }

    public static void SetAlert(int level, int score, string processName, string windowTitle)
    {
        lock (Gate)
        {
            _level = Math.Clamp(level, 1, 2);
            _score = Math.Clamp(score, 0, 100);
            _targetProcess = processName.Trim();
            _targetTitle = windowTitle.Trim();
        }
    }

    public static void Clear()
    {
        lock (Gate)
        {
            _level = 0;
            _score = 0;
            _targetProcess = "";
            _targetTitle = "";
        }
    }

    private static void Run()
    {
        var frame = new Border
        {
            BorderBrush = new SolidColorBrush(Color.FromArgb(248, 255, 42, 42)),
            BorderThickness = new Thickness(5),
            CornerRadius = new CornerRadius(7),
            Background = Brushes.Transparent,
            IsHitTestVisible = false
        };

        var window = new Window
        {
            WindowStyle = WindowStyle.None,
            ResizeMode = ResizeMode.NoResize,
            AllowsTransparency = true,
            Background = Brushes.Transparent,
            ShowInTaskbar = false,
            ShowActivated = false,
            Topmost = true,
            IsHitTestVisible = false,
            Content = frame,
            Width = 160,
            Height = 100
        };

        window.SourceInitialized += (_, _) =>
        {
            var handle = new WindowInteropHelper(window).Handle;
            var style = GetWindowLongPtr(handle, GwlExStyle).ToInt64();
            style |= WsExTransparent | WsExToolWindow | WsExNoActivate;
            SetWindowLongPtr(handle, GwlExStyle, new nint(style));
        };

        _window = window;
        _frame = frame;
        window.Show();
        window.Hide();

        var timer = new DispatcherTimer(DispatcherPriority.Background)
        {
            Interval = TimeSpan.FromMilliseconds(120)
        };
        timer.Tick += (_, _) => RefreshFrame();
        timer.Start();

        Dispatcher.Run();
    }

    private static void RefreshFrame()
    {
        var window = _window;
        var frame = _frame;
        if (window is null || frame is null)
            return;

        string targetProcess;
        string targetTitle;
        int level;
        int score;
        lock (Gate)
        {
            targetProcess = _targetProcess;
            targetTitle = _targetTitle;
            level = _level;
            score = _score;
        }

        if (level <= 0 || string.IsNullOrWhiteSpace(targetProcess) ||
            string.IsNullOrWhiteSpace(targetTitle) ||
            !TryGetForegroundWindow(out var currentProcess, out var currentTitle, out var bounds) ||
            !string.Equals(currentProcess, targetProcess, StringComparison.OrdinalIgnoreCase) ||
            !string.Equals(currentTitle, targetTitle, StringComparison.Ordinal))
        {
            if (window.IsVisible)
                window.Hide();
            return;
        }

        // Amber for suspicious content, red for high-risk content.
        frame.BorderBrush = level >= 2
            ? new SolidColorBrush(Color.FromArgb(250, 255, 36, 36))
            : new SolidColorBrush(Color.FromArgb(250, 255, 174, 0));

        var width = Math.Max(80, bounds.Right - bounds.Left);
        var height = Math.Max(60, bounds.Bottom - bounds.Top);
        window.Left = bounds.Left;
        window.Top = bounds.Top;
        window.Width = width;
        window.Height = height;

        var handle = new WindowInteropHelper(window).Handle;
        if (!window.IsVisible)
            window.Show();

        // Keep the frame above the target without activating it or intercepting clicks.
        SetWindowPos(handle, HwndTopmost, bounds.Left, bounds.Top, width, height,
            SwpNoActivate | SwpShowWindow);
    }

    private static bool TryGetForegroundWindow(out string processName, out string title, out NativeRect bounds)
    {
        processName = "";
        title = "";
        bounds = default;

        try
        {
            var handle = GetForegroundWindow();
            if (handle == 0)
                return false;

            var titleBuilder = new System.Text.StringBuilder(512);
            GetWindowText(handle, titleBuilder, titleBuilder.Capacity);
            title = titleBuilder.ToString().Trim();
            GetWindowThreadProcessId(handle, out var processId);
            processName = Process.GetProcessById((int)processId).ProcessName;

            var lower = processName.ToLowerInvariant();
            if (string.IsNullOrWhiteSpace(title) ||
                lower.Contains("scamshield.windowsbridge") ||
                lower is "hd-player" or "bluestacks" or "bluestacksappplayer" or "bstksvc" or "hd-agent")
                return false;

            return GetWindowRect(handle, out bounds) &&
                   bounds.Right > bounds.Left && bounds.Bottom > bounds.Top;
        }
        catch
        {
            return false;
        }
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct NativeRect
    {
        public int Left;
        public int Top;
        public int Right;
        public int Bottom;
    }

    [DllImport("user32.dll")]
    private static extern nint GetForegroundWindow();

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetWindowText(nint hWnd, System.Text.StringBuilder text, int count);

    [DllImport("user32.dll")]
    private static extern uint GetWindowThreadProcessId(nint hWnd, out uint processId);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetWindowRect(nint hWnd, out NativeRect rect);

    [DllImport("user32.dll", EntryPoint = "GetWindowLongPtrW")]
    private static extern nint GetWindowLongPtr(nint hWnd, int index);

    [DllImport("user32.dll", EntryPoint = "SetWindowLongPtrW")]
    private static extern nint SetWindowLongPtr(nint hWnd, int index, nint value);

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetWindowPos(
        nint hWnd, nint insertAfter, int x, int y, int width, int height, uint flags);
}
