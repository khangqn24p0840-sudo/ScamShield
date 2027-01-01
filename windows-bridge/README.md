# ScamShield Windows Host Bridge (prototype 0.1)

This helper makes the Android ScamShield app inside BlueStacks able to receive text from the active Windows desktop window. It does not provide a second ScamShield UI.

## Current scope

- Reads the foreground Windows window only.
- Uses Windows UI Automation to read visible text-like controls.
- Intentionally skips edit controls and password fields.
- Ignores BlueStacks and its own process.
- Does not click, type, or control Windows applications.
- When ScamDetector reports suspicious content, draws a red warning frame (high risk) or amber frame (suspicious) around that exact foreground window. The overlay is click-through and does not take keyboard or mouse focus.
- The Android app sends only verdict metadata (severity, score, process and window title) to the helper; captured message text is not sent back to Windows or to the cloud.
- The warning frame disappears when the content is cleared, the foreground window changes, monitoring stops, or the Android heartbeat times out.
- Does not capture screenshots or send text to the cloud.
- Listens on Windows loopback only at 127.0.0.1:47655.
- Stops scanning when ScamShield stops polling for 10 seconds.

Some apps (custom-drawn chat clients, canvas/video surfaces, protected windows) do not expose text through UI Automation. They will return little or no text in this first prototype. OCR/Windows Graphics Capture is not included yet.

## Run on Windows

1. Download and extract the Windows Bridge package.
2. Run `Start-ScamShieldBridge.ps1` in PowerShell. It starts the helper hidden and prints a one-time pairing key. The key is stored under `%LOCALAPPDATA%\ScamShieldVN\WindowsBridge\bridge.key`.
3. In ScamShield inside BlueStacks, enter host `10.0.2.2` and the pairing key, then enable **Đọc cửa sổ Windows**.
4. Open a Windows app outside BlueStacks. ScamShield should receive text exposed by that foreground window and run the existing on-device ScamDetector pipeline.
5. Minimize BlueStacks/ScamShield and leave another Windows app in the foreground. The session should continue. Turn the feature off or close the BlueStacks task to stop capture.

## Test endpoints

From Windows PowerShell:
```powershell
Invoke-RestMethod http://127.0.0.1:47655/health
```

The authenticated session endpoints are intended for the Android companion only. The helper binds to loopback; it does not expose a LAN listener.

## Build

Open `ScamShield.WindowsBridge.csproj` with .NET 8 SDK on Windows, or run:
```powershell
dotnet publish .\windows-bridge\ScamShield.WindowsBridge\ScamShield.WindowsBridge.csproj -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -o .\windows-bridge\publish
```

Run `Stop-ScamShieldBridge.ps1` to close the idle helper manually. ScamShield can stop the capture session, but the helper process remains idle until stopped or Windows shuts down.

This is an experimental host-side helper, not a signed production installer. The current prototype is not yet validated against all BlueStacks network modes or all Windows applications.
