using System;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.IO;
using System.Net.WebSockets;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace WinBridge;

internal static class NativeWin32
{
    public const int SM_XVIRTUALSCREEN = 76;
    public const int SM_YVIRTUALSCREEN = 77;
    public const int SM_CXVIRTUALSCREEN = 78;
    public const int SM_CYVIRTUALSCREEN = 79;

    public const int CURSOR_SHOWING = 0x00000001;
    public const int DI_NORMAL = 0x0003;

    public const uint INPUT_MOUSE = 0;
    public const uint INPUT_KEYBOARD = 1;

    public const uint MOUSEEVENTF_MOVE = 0x0001;
    public const uint MOUSEEVENTF_LEFTDOWN = 0x0002;
    public const uint MOUSEEVENTF_LEFTUP = 0x0004;
    public const uint MOUSEEVENTF_RIGHTDOWN = 0x0008;
    public const uint MOUSEEVENTF_RIGHTUP = 0x0010;
    public const uint MOUSEEVENTF_MIDDLEDOWN = 0x0020;
    public const uint MOUSEEVENTF_MIDDLEUP = 0x0040;
    public const uint MOUSEEVENTF_WHEEL = 0x0800;
    public const uint MOUSEEVENTF_ABSOLUTE = 0x8000;
    public const uint MOUSEEVENTF_VIRTUALDESK = 0x4000;

    public const uint KEYEVENTF_EXTENDEDKEY = 0x0001;
    public const uint KEYEVENTF_KEYUP = 0x0002;
    public const uint KEYEVENTF_UNICODE = 0x0004;

    [DllImport("user32.dll")]
    public static extern bool SetProcessDpiAwarenessContext(IntPtr dpiContext);

    [DllImport("user32.dll")]
    public static extern int GetSystemMetrics(int nIndex);

    [DllImport("user32.dll", SetLastError = true)]
    public static extern uint SendInput(uint nInputs, INPUT[] pInputs, int cbSize);

    [DllImport("user32.dll")]
    public static extern bool GetCursorInfo(ref CURSORINFO pci);

    [DllImport("user32.dll")]
    public static extern bool GetIconInfo(IntPtr hIcon, out ICONINFO piconinfo);

    [DllImport("user32.dll")]
    public static extern bool DrawIconEx(
        IntPtr hdc, int xLeft, int yTop, IntPtr hIcon,
        int cxWidth, int cyHeight, int istepIfAniCur, IntPtr hbrFlickerFreeDraw, int diFlags);

    [DllImport("gdi32.dll")]
    public static extern bool DeleteObject(IntPtr hObject);

    // --- DDC/CI Physical Monitor Power Control (dxva2.dll) ---
    public const uint MONITOR_DEFAULTTONEAREST = 2;

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    public struct PHYSICAL_MONITOR
    {
        public IntPtr hPhysicalMonitor;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)]
        public string szPhysicalMonitorDescription;
    }

    [DllImport("user32.dll")]
    public static extern IntPtr MonitorFromPoint(POINT pt, uint dwFlags);

    [DllImport("dxva2.dll", SetLastError = true)]
    public static extern bool GetNumberOfPhysicalMonitorsFromHMONITOR(IntPtr hMonitor, out uint pdwNumberOfPhysicalMonitors);

    [DllImport("dxva2.dll", SetLastError = true)]
    public static extern bool GetPhysicalMonitorsFromHMONITOR(
        IntPtr hMonitor, uint dwPhysicalMonitorArraySize, [Out] PHYSICAL_MONITOR[] pPhysicalMonitorArray);

    [DllImport("dxva2.dll", SetLastError = true)]
    public static extern bool DestroyPhysicalMonitors(uint dwPhysicalMonitorArraySize, PHYSICAL_MONITOR[] pPhysicalMonitorArray);

    [DllImport("dxva2.dll", SetLastError = true)]
    public static extern bool GetVCPFeatureAndVCPFeatureReply(
        IntPtr hMonitor, byte bVCPCode, out int pvct, out uint pdwCurrentValue, out uint pdwMaximumValue);

    [DllImport("dxva2.dll", SetLastError = true)]
    public static extern bool SetVCPFeature(IntPtr hMonitor, byte bVCPCode, uint dwNewValue);

    [StructLayout(LayoutKind.Sequential)]
    public struct POINT { public int x, y; }

    [StructLayout(LayoutKind.Sequential)]
    public struct CURSORINFO
    {
        public int cbSize;
        public int flags;
        public IntPtr hCursor;
        public POINT ptScreenPos;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct ICONINFO
    {
        public bool fIcon;
        public int xHotspot;
        public int yHotspot;
        public IntPtr hbmMask;
        public IntPtr hbmColor;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct INPUT
    {
        public uint type;
        public InputUnion U;
    }

    [StructLayout(LayoutKind.Explicit)]
    public struct InputUnion
    {
        [FieldOffset(0)] public MOUSEINPUT mi;
        [FieldOffset(0)] public KEYBDINPUT ki;
        [FieldOffset(0)] public HARDWAREINPUT hi;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct MOUSEINPUT
    {
        public int dx;
        public int dy;
        public uint mouseData;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct KEYBDINPUT
    {
        public ushort wVk;
        public ushort wScan;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct HARDWAREINPUT
    {
        public uint uMsg;
        public ushort wParamL;
        public ushort wParamH;
    }

    // --- Windows WaveOut Audio ---
    public const int CALLBACK_NULL = 0;
    public const int WAVE_FORMAT_PCM = 1;
    public const uint WHDR_DONE = 0x00000001;

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Auto)]
    public struct WAVEOUTCAPS
    {
        public ushort wMid, wPid;
        public uint vDriverVersion;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)]
        public string szPname;
        public uint dwFormats;
        public ushort wChannels, wReserved1;
        public uint dwSupport;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct WAVEFORMATEX
    {
        public ushort wFormatTag;
        public ushort nChannels;
        public uint nSamplesPerSec;
        public uint nAvgBytesPerSec;
        public ushort nBlockAlign;
        public ushort wBitsPerSample;
        public ushort cbSize;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct WAVEHDR
    {
        public IntPtr lpData;
        public uint dwBufferLength;
        public uint dwBytesRecorded;
        public IntPtr dwUser;
        public uint dwFlags;
        public uint dwLoops;
        public IntPtr lpNext;
        public IntPtr reserved;
    }

    [DllImport("winmm.dll", CharSet = CharSet.Auto)]
    public static extern uint waveOutGetNumDevs();

    [DllImport("winmm.dll", CharSet = CharSet.Auto)]
    public static extern int waveOutGetDevCaps(uint uDeviceID, out WAVEOUTCAPS pwoc, uint cbwoc);

    [DllImport("winmm.dll")]
    public static extern int waveOutOpen(
        out IntPtr phwo, uint uDeviceID, ref WAVEFORMATEX pwfx,
        IntPtr dwCallback, IntPtr dwInstance, int fdwOpen);

    [DllImport("winmm.dll")]
    public static extern int waveOutPrepareHeader(IntPtr hwo, IntPtr pwh, uint cbwh);

    [DllImport("winmm.dll")]
    public static extern int waveOutUnprepareHeader(IntPtr hwo, IntPtr pwh, uint cbwh);

    [DllImport("winmm.dll")]
    public static extern int waveOutWrite(IntPtr hwo, IntPtr pwh, uint cbwh);

    [DllImport("winmm.dll")]
    public static extern int waveOutReset(IntPtr hwo);

    [DllImport("winmm.dll")]
    public static extern int waveOutClose(IntPtr hwo);

    [DllImport("ole32.dll")]
    public static extern int CoInitializeEx(IntPtr pvReserved, uint dwCoInit);

    // --- Windows Core Audio / WASAPI COM ---
    public const int eRender = 0;
    public const int eCapture = 1;
    public const int eAll = 2;
    public const int eConsole = 0;
    public const int eMultimedia = 1;
    public const int eCommunications = 2;
    public const int DEVICE_STATE_ACTIVE = 1;

    public const int AUDCLNT_SHAREMODE_SHARED = 0;
    public const uint AUDCLNT_STREAMFLAGS_LOOPBACK = 0x00020000;
    public const uint AUDCLNT_BUFFERFLAGS_SILENT = 0x00000002;
    public const int AUDCLNT_E_DEVICE_INVALIDATED = unchecked((int)0x88890004);

    public static readonly Guid CLSID_MMDeviceEnumerator = new("BCDE0395-E52F-467C-8E3D-C4579291692E");
    public static readonly Guid IID_IAudioClient = new("1CB9AD4C-DBFA-4c32-B178-C2F568A703B2");
    public static readonly Guid IID_IAudioCaptureClient = new("C8ADBD64-E71E-48a0-A4DE-185C395CD317");
    public static readonly Guid CLSID_PolicyConfigClient = new("870af99c-171d-4f9e-af0d-e63df40c2bc9");
    public static readonly Guid KSDATAFORMAT_SUBTYPE_PCM = new("00000001-0000-0010-8000-00aa00389b71");
    public static readonly Guid KSDATAFORMAT_SUBTYPE_IEEE_FLOAT = new("00000003-0000-0010-8000-00aa00389b71");

    [StructLayout(LayoutKind.Sequential)]
    public struct PROPERTYKEY
    {
        public Guid fmtid;
        public uint pid;
    }

    [StructLayout(LayoutKind.Explicit)]
    public struct PROPVARIANT
    {
        [FieldOffset(0)] public ushort vt;
        [FieldOffset(8)] public IntPtr ptr;
    }

    public static PROPERTYKEY PKEY_Device_FriendlyName = new()
    {
        fmtid = new Guid("a45c254e-df1c-4efd-8020-67d146a850e0"),
        pid = 14
    };

    [ComImport, Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IMMDeviceEnumerator
    {
        [PreserveSig] int EnumAudioEndpoints(int dataFlow, int dwStateMask, out IMMDeviceCollection ppDevices);
        [PreserveSig] int GetDefaultAudioEndpoint(int dataFlow, int role, out IMMDevice ppEndpoint);
        [PreserveSig] int GetDevice([MarshalAs(UnmanagedType.LPWStr)] string pwstrId, out IMMDevice ppDevice);
        [PreserveSig] int RegisterEndpointNotificationCallback(IntPtr pClient);
        [PreserveSig] int UnregisterEndpointNotificationCallback(IntPtr pClient);
    }

    [ComImport, Guid("0BD7A1BE-7A1A-44DB-8397-CC5392387B5E"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IMMDeviceCollection
    {
        [PreserveSig] int GetCount(out uint pcDevices);
        [PreserveSig] int Item(uint nDevice, out IMMDevice ppDevice);
    }

    [ComImport, Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IMMDevice
    {
        [PreserveSig] int Activate([In] ref Guid iid, int dwClsCtx, IntPtr pActivationParams, [MarshalAs(UnmanagedType.IUnknown)] out object ppInterface);
        [PreserveSig] int OpenPropertyStore(int stgmAccess, out IPropertyStore ppProperties);
        [PreserveSig] int GetId([MarshalAs(UnmanagedType.LPWStr)] out string ppstrId);
        [PreserveSig] int GetState(out uint pdwState);
    }

    [ComImport, Guid("886d8eeb-8cf2-4446-8d02-cdba1dbdcf99"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IPropertyStore
    {
        [PreserveSig] int GetCount(out uint cProps);
        [PreserveSig] int GetAt(uint iProp, out PROPERTYKEY pkey);
        [PreserveSig] int GetValue(ref PROPERTYKEY key, out PROPVARIANT pv);
    }

    [ComImport, Guid("1CB9AD4C-DBFA-4c32-B178-C2F568A703B2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IAudioClient
    {
        [PreserveSig] int Initialize(int shareMode, uint streamFlags, long hnsBufferDuration, long hnsPeriodicity, IntPtr pFormat, [In] ref Guid audioSessionGuid);
        [PreserveSig] int GetBufferSize(out uint pNumBufferFrames);
        [PreserveSig] int GetStreamLatency(out long phnsLatency);
        [PreserveSig] int GetCurrentPadding(out uint pNumPaddingFrames);
        [PreserveSig] int IsFormatSupported(int shareMode, IntPtr pFormat, out IntPtr ppClosestMatch);
        [PreserveSig] int GetMixFormat(out IntPtr ppDeviceFormat);
        [PreserveSig] int GetDevicePeriod(out long phnsDefaultDevicePeriod, out long phnsMinimumDevicePeriod);
        [PreserveSig] int Start();
        [PreserveSig] int Stop();
        [PreserveSig] int Reset();
        [PreserveSig] int SetEventHandle(IntPtr eventHandle);
        [PreserveSig] int GetService([In] ref Guid riid, [MarshalAs(UnmanagedType.IUnknown)] out object ppv);
    }

    [ComImport, Guid("C8ADBD64-E71E-48a0-A4DE-185C395CD317"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IAudioCaptureClient
    {
        [PreserveSig] int GetBuffer(out IntPtr ppData, out uint pNumFramesToRead, out uint pdwFlags, out ulong pu64DevicePosition, out ulong pu64QPCPosition);
        [PreserveSig] int ReleaseBuffer(uint numFramesRead);
        [PreserveSig] int GetNextPacketSize(out uint pNumFramesInNextPacket);
    }

    [ComImport, Guid("f8679f50-850a-41cf-9c72-430f290290c8"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IPolicyConfig
    {
        [PreserveSig] int GetMixFormat([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, out IntPtr ppFormat);
        [PreserveSig] int GetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, int bDefault, out IntPtr ppFormat);
        [PreserveSig] int ResetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName);
        [PreserveSig] int SetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, IntPtr pEndpointFormat, IntPtr mixFormat);
        [PreserveSig] int GetProcessingPeriod([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, int bDefault, out long pmftDefaultPeriod, out long pmftMinimumPeriod);
        [PreserveSig] int SetProcessingPeriod([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, ref long pmftPeriod);
        [PreserveSig] int GetShareMode([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, IntPtr pMode);
        [PreserveSig] int SetShareMode([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, IntPtr mode);
        [PreserveSig] int GetPropertyValue([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, int bFxStore, IntPtr key, out IntPtr pv);
        [PreserveSig] int SetPropertyValue([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, int bFxStore, IntPtr key, IntPtr pv);
        [PreserveSig] int SetDefaultEndpoint([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, int role);
        [PreserveSig] int SetEndpointVisibility([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, int bVisible);
    }
}

internal sealed record AudioEndpointInfo(string id, string name, bool isDefault);

internal sealed class WindowsAudioManager
{
    private readonly object _lock = new();
    private string? _originalDefaultRenderId;
    private string? _originalDefaultCaptureId;
    private bool _questRenderActive;
    private bool _questMicActive;

    public bool QuestRenderActive => _questRenderActive;
    public bool QuestMicActive => _questMicActive;

    private static NativeWin32.IMMDeviceEnumerator? CreateEnumerator()
    {
        var type = Type.GetTypeFromCLSID(NativeWin32.CLSID_MMDeviceEnumerator);
        return type != null ? Activator.CreateInstance(type) as NativeWin32.IMMDeviceEnumerator : null;
    }

    private static NativeWin32.IPolicyConfig? CreatePolicyConfig()
    {
        var type = Type.GetTypeFromCLSID(NativeWin32.CLSID_PolicyConfigClient);
        return type != null ? Activator.CreateInstance(type) as NativeWin32.IPolicyConfig : null;
    }

    public static string GetEndpointName(NativeWin32.IMMDevice dev)
    {
        if (dev.OpenPropertyStore(0, out var ps) == 0 && ps != null)
        {
            if (ps.GetValue(ref NativeWin32.PKEY_Device_FriendlyName, out var pv) == 0 && pv.ptr != IntPtr.Zero)
            {
                return Marshal.PtrToStringUni(pv.ptr) ?? "Audio Device";
            }
        }
        return "Audio Device";
    }

    public static string? GetDefaultEndpointId(int dataFlow)
    {
        var en = CreateEnumerator();
        if (en == null) return null;
        if (en.GetDefaultAudioEndpoint(dataFlow, NativeWin32.eConsole, out var dev) != 0 || dev == null) return null;
        dev.GetId(out var id);
        return id;
    }

    public static string GetDefaultEndpointName(int dataFlow)
    {
        var en = CreateEnumerator();
        if (en == null) return "";
        if (en.GetDefaultAudioEndpoint(dataFlow, NativeWin32.eConsole, out var dev) != 0 || dev == null) return "";
        return GetEndpointName(dev);
    }

    public static List<AudioEndpointInfo> EnumerateEndpoints(int dataFlow)
    {
        var result = new List<AudioEndpointInfo>();
        var en = CreateEnumerator();
        if (en == null) return result;
        string? defId = GetDefaultEndpointId(dataFlow);
        if (en.EnumAudioEndpoints(dataFlow, NativeWin32.DEVICE_STATE_ACTIVE, out var coll) != 0 || coll == null)
            return result;
        coll.GetCount(out uint count);
        for (uint i = 0; i < count; i++)
        {
            if (coll.Item(i, out var dev) == 0 && dev != null)
            {
                dev.GetId(out var id);
                string name = GetEndpointName(dev);
                result.Add(new AudioEndpointInfo(id, name, string.Equals(id, defId, StringComparison.OrdinalIgnoreCase)));
            }
        }
        return result;
    }

    private static bool SetDefaultEndpointAllRoles(string deviceId)
    {
        var pc = CreatePolicyConfig();
        if (pc == null || string.IsNullOrWhiteSpace(deviceId)) return false;
        int r0 = pc.SetDefaultEndpoint(deviceId, NativeWin32.eConsole);
        int r1 = pc.SetDefaultEndpoint(deviceId, NativeWin32.eMultimedia);
        int r2 = pc.SetDefaultEndpoint(deviceId, NativeWin32.eCommunications);
        return r0 == 0 && r1 == 0 && r2 == 0;
    }

    public bool SetQuestOnlyRender(bool enabled)
    {
        lock (_lock)
        {
            if (enabled)
            {
                var renders = EnumerateEndpoints(NativeWin32.eRender);
                var virtualSpeaker = renders.FirstOrDefault(d =>
                    d.name.Contains("Steam Streaming Speakers", StringComparison.OrdinalIgnoreCase))
                    ?? renders.FirstOrDefault(d => d.name.Contains("Oculus Virtual Audio", StringComparison.OrdinalIgnoreCase));
                if (virtualSpeaker == null) return false;

                string? current = GetDefaultEndpointId(NativeWin32.eRender);
                if (!string.IsNullOrWhiteSpace(current) &&
                    !string.Equals(current, virtualSpeaker.id, StringComparison.OrdinalIgnoreCase))
                {
                    _originalDefaultRenderId = current;
                }
                if (SetDefaultEndpointAllRoles(virtualSpeaker.id))
                {
                    _questRenderActive = true;
                    Console.WriteLine($"[WinBridge] Windows Default Playback -> {virtualSpeaker.name}");
                    return true;
                }
                return false;
            }
            else
            {
                _questRenderActive = false;
                if (!string.IsNullOrWhiteSpace(_originalDefaultRenderId))
                {
                    bool ok = SetDefaultEndpointAllRoles(_originalDefaultRenderId);
                    Console.WriteLine($"[WinBridge] Restored Windows Default Playback (ok={ok})");
                    return ok;
                }
                return true;
            }
        }
    }

    public bool SetQuestDefaultMic(bool enabled)
    {
        lock (_lock)
        {
            if (enabled)
            {
                var captures = EnumerateEndpoints(NativeWin32.eCapture);
                var virtualMic = captures.FirstOrDefault(d =>
                    d.name.Contains("Steam Streaming Microphone", StringComparison.OrdinalIgnoreCase))
                    ?? captures.FirstOrDefault(d => d.name.Contains("Oculus Virtual Audio", StringComparison.OrdinalIgnoreCase));
                if (virtualMic == null) return false;

                string? current = GetDefaultEndpointId(NativeWin32.eCapture);
                if (!string.IsNullOrWhiteSpace(current) &&
                    !string.Equals(current, virtualMic.id, StringComparison.OrdinalIgnoreCase))
                {
                    _originalDefaultCaptureId = current;
                }
                if (SetDefaultEndpointAllRoles(virtualMic.id))
                {
                    _questMicActive = true;
                    Console.WriteLine($"[WinBridge] Windows Default Mic -> {virtualMic.name}");
                    return true;
                }
                return false;
            }
            else
            {
                _questMicActive = false;
                if (!string.IsNullOrWhiteSpace(_originalDefaultCaptureId))
                {
                    bool ok = SetDefaultEndpointAllRoles(_originalDefaultCaptureId);
                    Console.WriteLine($"[WinBridge] Restored Windows Default Mic (ok={ok})");
                    return ok;
                }
                return true;
            }
        }
    }

    public void RestoreAllDefaults()
    {
        if (_questRenderActive) SetQuestOnlyRender(false);
        if (_questMicActive) SetQuestDefaultMic(false);
    }
}

internal sealed class WasapiLoopbackStreamer
{
    public static void Run(
        Func<bool> isEnabled,
        Func<string> getSelectedDeviceId,
        Action clearReopenFlag,
        Func<bool> shouldReopen,
        Func<byte[], int, Task> sendAudioFrame,
        CancellationToken ct)
    {
        NativeWin32.CoInitializeEx(IntPtr.Zero, 0 /* COINIT_MULTITHREADED */);

        while (!ct.IsCancellationRequested)
        {
            if (!isEnabled())
            {
                Thread.Sleep(40);
                continue;
            }

            NativeWin32.IAudioClient? audioClient = null;
            NativeWin32.IAudioCaptureClient? captureClient = null;
            IntPtr mixFmtPtr = IntPtr.Zero;

            try
            {
                clearReopenFlag();
                var enType = Type.GetTypeFromCLSID(NativeWin32.CLSID_MMDeviceEnumerator);
                var enumerator = enType != null ? Activator.CreateInstance(enType) as NativeWin32.IMMDeviceEnumerator : null;
                if (enumerator == null) { Thread.Sleep(400); continue; }

                string wanted = getSelectedDeviceId();
                NativeWin32.IMMDevice? dev = null;
                if (string.IsNullOrWhiteSpace(wanted) || wanted == "default")
                {
                    enumerator.GetDefaultAudioEndpoint(NativeWin32.eRender, NativeWin32.eConsole, out dev);
                }
                else
                {
                    enumerator.GetDevice(wanted, out dev);
                }

                if (dev != null)
                {
                    string epName = WindowsAudioManager.GetEndpointName(dev);
                    if (epName.Contains("Steam Streaming Micro", StringComparison.OrdinalIgnoreCase))
                    {
                        dev = null;
                    }
                }

                if (dev == null)
                {
                    var alt = WindowsAudioManager.EnumerateEndpoints(NativeWin32.eRender)
                        .FirstOrDefault(e => !e.name.Contains("Steam Streaming Micro", StringComparison.OrdinalIgnoreCase));
                    if (alt != null) enumerator.GetDevice(alt.id, out dev);
                }

                if (dev == null) { Thread.Sleep(350); continue; }

                dev.GetId(out string activeId);
                string activeName = WindowsAudioManager.GetEndpointName(dev);
                Guid iidClient = NativeWin32.IID_IAudioClient;
                int hrAct = dev.Activate(ref iidClient, 0x17 /* CLSCTX_ALL */, IntPtr.Zero, out object clientObj);
                if (hrAct != 0 || clientObj is not NativeWin32.IAudioClient ac)
                {
                    Thread.Sleep(400);
                    continue;
                }
                audioClient = ac;

                if (audioClient.GetMixFormat(out mixFmtPtr) != 0 || mixFmtPtr == IntPtr.Zero)
                {
                    Thread.Sleep(400);
                    continue;
                }

                ushort wFormatTag = (ushort)Marshal.ReadInt16(mixFmtPtr, 0);
                int srcChannels = Math.Max(1, (int)Marshal.ReadInt16(mixFmtPtr, 2));
                int sampleRate = Marshal.ReadInt32(mixFmtPtr, 4);
                int blockAlign = Math.Max(2, (int)Marshal.ReadInt16(mixFmtPtr, 12));
                int bitsPerSample = Marshal.ReadInt16(mixFmtPtr, 14);
                int cbSize = Marshal.ReadInt16(mixFmtPtr, 16);

                bool isFloat = wFormatTag == 3;
                if (wFormatTag == 0xFFFE && cbSize >= 22)
                {
                    byte[] guidBytes = new byte[16];
                    Marshal.Copy(mixFmtPtr + 24, guidBytes, 0, 16);
                    var sub = new Guid(guidBytes);
                    if (sub == NativeWin32.KSDATAFORMAT_SUBTYPE_IEEE_FLOAT) isFloat = true;
                    else if (sub == NativeWin32.KSDATAFORMAT_SUBTYPE_PCM) isFloat = false;
                }

                Guid sessionGuid = Guid.Empty;
                int hrInit = audioClient.Initialize(
                    NativeWin32.AUDCLNT_SHAREMODE_SHARED,
                    NativeWin32.AUDCLNT_STREAMFLAGS_LOOPBACK,
                    1_000_000,
                    0,
                    mixFmtPtr,
                    ref sessionGuid);
                if (hrInit != 0)
                {
                    Console.Error.WriteLine($"[WinBridge] Loopback Initialize failed 0x{hrInit:X8} on {activeName}");
                    Thread.Sleep(500);
                    continue;
                }

                Guid iidCap = NativeWin32.IID_IAudioCaptureClient;
                int hrSvc = audioClient.GetService(ref iidCap, out object capObj);
                if (hrSvc != 0 || capObj is not NativeWin32.IAudioCaptureClient cap)
                {
                    Thread.Sleep(400);
                    continue;
                }
                captureClient = cap;

                if (audioClient.Start() != 0) { Thread.Sleep(400); continue; }
                Console.WriteLine($"[WinBridge] WASAPI loopback active: {activeName} ({sampleRate} Hz, {srcChannels} ch, {(isFloat ? "f32" : "pcm16")})");

                int targetFrames = Math.Max(256, sampleRate / 50); // ~20ms stereo frames
                int headerLen = 9; // [0x11, 'P', 'C', uint32 sampleRate, uint16 channels]
                byte[] outBuf = new byte[headerLen + targetFrames * 4];
                outBuf[0] = 0x11;
                outBuf[1] = 0x50;
                outBuf[2] = 0x43;
                BitConverter.TryWriteBytes(outBuf.AsSpan(3, 4), (uint)sampleRate);
                BitConverter.TryWriteBytes(outBuf.AsSpan(7, 2), (ushort)2);
                int outFrames = 0;

                long lastDefCheckTick = Environment.TickCount64;
                byte[]? scratch = null;
                bool chunkNonZero = false;
                int silentTailChunks = 0;

                while (!ct.IsCancellationRequested && isEnabled() && !shouldReopen())
                {
                    if (wanted == "default" && Environment.TickCount64 - lastDefCheckTick > 700)
                    {
                        lastDefCheckTick = Environment.TickCount64;
                        string? curDef = WindowsAudioManager.GetDefaultEndpointId(NativeWin32.eRender);
                        if (!string.IsNullOrWhiteSpace(curDef) &&
                            !string.Equals(curDef, activeId, StringComparison.OrdinalIgnoreCase))
                        {
                            string curDefName = WindowsAudioManager.GetDefaultEndpointName(NativeWin32.eRender);
                            if (!curDefName.Contains("Steam Streaming Micro", StringComparison.OrdinalIgnoreCase))
                                break;
                        }
                    }

                    bool hadPacket = false;
                    while (captureClient.GetNextPacketSize(out uint nextFrames) == 0 && nextFrames > 0)
                    {
                        hadPacket = true;
                        int hrBuf = captureClient.GetBuffer(out IntPtr dataPtr, out uint numFrames, out uint flags, out _, out _);
                        if (hrBuf == NativeWin32.AUDCLNT_E_DEVICE_INVALIDATED) goto Reopen;
                        if (hrBuf != 0 || numFrames == 0) break;

                        bool silentFlag = (flags & NativeWin32.AUDCLNT_BUFFERFLAGS_SILENT) != 0;
                        int byteCount = (int)numFrames * blockAlign;

                        if (!silentFlag && dataPtr != IntPtr.Zero)
                        {
                            if (scratch == null || scratch.Length < byteCount)
                                scratch = new byte[byteCount];
                            Marshal.Copy(dataPtr, scratch, 0, byteCount);

                            for (int f = 0; f < numFrames; f++)
                            {
                                float lf, rf;
                                int fOff = f * blockAlign;
                                if (isFloat && bitsPerSample == 32)
                                {
                                    lf = BitConverter.ToSingle(scratch, fOff);
                                    rf = srcChannels > 1 ? BitConverter.ToSingle(scratch, fOff + 4) : lf;
                                }
                                else if (bitsPerSample == 16)
                                {
                                    lf = BitConverter.ToInt16(scratch, fOff) / 32768f;
                                    rf = srcChannels > 1 ? BitConverter.ToInt16(scratch, fOff + 2) / 32768f : lf;
                                }
                                else
                                {
                                    lf = 0f; rf = 0f;
                                }

                                if (Math.Abs(lf) > 1e-5f || Math.Abs(rf) > 1e-5f) chunkNonZero = true;

                                short ls = (short)Math.Clamp((int)MathF.Round(lf * 32767f), -32767, 32767);
                                short rs = (short)Math.Clamp((int)MathF.Round(rf * 32767f), -32767, 32767);

                                int dstOff = headerLen + outFrames * 4;
                                outBuf[dstOff] = (byte)(ls & 0xff);
                                outBuf[dstOff + 1] = (byte)((ls >> 8) & 0xff);
                                outBuf[dstOff + 2] = (byte)(rs & 0xff);
                                outBuf[dstOff + 3] = (byte)((rs >> 8) & 0xff);
                                outFrames++;

                                if (outFrames >= targetFrames)
                                {
                                    if (chunkNonZero) silentTailChunks = 6;
                                    if (chunkNonZero || silentTailChunks-- > 0)
                                    {
                                        sendAudioFrame(outBuf, headerLen + outFrames * 4).GetAwaiter().GetResult();
                                    }
                                    outFrames = 0;
                                    chunkNonZero = false;
                                }
                            }
                        }

                        captureClient.ReleaseBuffer(numFrames);
                    }

                    if (!hadPacket) Thread.Sleep(8);
                }

            Reopen:;
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (Exception ex)
            {
                Console.Error.WriteLine($"[WinBridge] Loopback error: {ex.Message}");
                Thread.Sleep(400);
            }
            finally
            {
                if (audioClient != null)
                {
                    try { audioClient.Stop(); } catch { }
                    try { Marshal.ReleaseComObject(audioClient); } catch { }
                }
                if (captureClient != null)
                {
                    try { Marshal.ReleaseComObject(captureClient); } catch { }
                }
                if (mixFmtPtr != IntPtr.Zero)
                {
                    Marshal.FreeCoTaskMem(mixFmtPtr);
                }
            }
        }
    }
}

internal sealed class WaveOutPlayer : IDisposable
{
    private const int RingSize = 24;
    private readonly object _lock = new();
    private IntPtr _hwo = IntPtr.Zero;
    private int _deviceId = -1;

    private readonly IntPtr[] _hdrPtrs = new IntPtr[RingSize];
    private readonly byte[]?[] _buffers = new byte[RingSize][];
    private readonly GCHandle[] _pins = new GCHandle[RingSize];
    private readonly bool[] _prepared = new bool[RingSize];
    private int _cursor = 0;

    public int CurrentDeviceId => _deviceId;

    public bool Open(int deviceId, int sampleRate = 48000)
    {
        lock (_lock)
        {
            CloseInternal();
            var fmt = new NativeWin32.WAVEFORMATEX
            {
                wFormatTag = NativeWin32.WAVE_FORMAT_PCM,
                nChannels = 1,
                nSamplesPerSec = (uint)sampleRate,
                wBitsPerSample = 16,
                nBlockAlign = 2,
                nAvgBytesPerSec = (uint)(sampleRate * 2),
                cbSize = 0
            };
            int res = NativeWin32.waveOutOpen(
                out _hwo,
                (uint)Math.Max(0, deviceId),
                ref fmt,
                IntPtr.Zero,
                IntPtr.Zero,
                NativeWin32.CALLBACK_NULL);
            if (res != 0 || _hwo == IntPtr.Zero)
            {
                _hwo = IntPtr.Zero;
                _deviceId = -1;
                return false;
            }
            _deviceId = deviceId;
            return true;
        }
    }

    public void EnqueuePcm(byte[] pcmData, int offset, int count)
    {
        if (count <= 0) return;
        lock (_lock)
        {
            if (_hwo == IntPtr.Zero) return;

            int idx = _cursor;
            _cursor = (_cursor + 1) % RingSize;

            ReleaseSlot(idx);

            var copy = new byte[count];
            Buffer.BlockCopy(pcmData, offset, copy, 0, count);
            _buffers[idx] = copy;
            _pins[idx] = GCHandle.Alloc(copy, GCHandleType.Pinned);

            int hdrSize = Marshal.SizeOf<NativeWin32.WAVEHDR>();
            IntPtr hdrPtr = Marshal.AllocHGlobal(hdrSize);
            var hdr = new NativeWin32.WAVEHDR
            {
                lpData = _pins[idx].AddrOfPinnedObject(),
                dwBufferLength = (uint)count,
                dwFlags = 0,
                dwLoops = 0
            };
            Marshal.StructureToPtr(hdr, hdrPtr, false);
            _hdrPtrs[idx] = hdrPtr;

            int prep = NativeWin32.waveOutPrepareHeader(_hwo, hdrPtr, (uint)hdrSize);
            if (prep == 0)
            {
                _prepared[idx] = true;
                NativeWin32.waveOutWrite(_hwo, hdrPtr, (uint)hdrSize);
            }
            else
            {
                ReleaseSlot(idx);
            }
        }
    }

    private void ReleaseSlot(int idx)
    {
        if (_hdrPtrs[idx] != IntPtr.Zero)
        {
            if (_prepared[idx] && _hwo != IntPtr.Zero)
            {
                NativeWin32.waveOutUnprepareHeader(_hwo, _hdrPtrs[idx], (uint)Marshal.SizeOf<NativeWin32.WAVEHDR>());
            }
            Marshal.FreeHGlobal(_hdrPtrs[idx]);
            _hdrPtrs[idx] = IntPtr.Zero;
        }
        _prepared[idx] = false;
        if (_pins[idx].IsAllocated)
        {
            _pins[idx].Free();
        }
        _buffers[idx] = null;
    }

    private void CloseInternal()
    {
        if (_hwo != IntPtr.Zero)
        {
            NativeWin32.waveOutReset(_hwo);
            for (int i = 0; i < RingSize; i++) ReleaseSlot(i);
            NativeWin32.waveOutClose(_hwo);
            _hwo = IntPtr.Zero;
        }
        _deviceId = -1;
    }

    public void Dispose()
    {
        lock (_lock) CloseInternal();
    }
}

internal sealed class MonitorPowerController
{
    private readonly object _lock = new();
    private uint? _savedBrightness;
    private volatile bool _isSleeping;

    public bool IsSleeping => _isSleeping;

    public bool SetSleep(bool sleep, int x, int y)
    {
        lock (_lock)
        {
            IntPtr hMon = NativeWin32.MonitorFromPoint(new NativeWin32.POINT { x = x, y = y }, NativeWin32.MONITOR_DEFAULTTONEAREST);
            if (hMon == IntPtr.Zero) return false;
            if (!NativeWin32.GetNumberOfPhysicalMonitorsFromHMONITOR(hMon, out uint count) || count == 0)
                return false;

            var phys = new NativeWin32.PHYSICAL_MONITOR[count];
            if (!NativeWin32.GetPhysicalMonitorsFromHMONITOR(hMon, count, phys))
                return false;

            bool anyOk = false;
            try
            {
                foreach (var pm in phys)
                {
                    if (sleep)
                    {
                        if (_savedBrightness == null &&
                            NativeWin32.GetVCPFeatureAndVCPFeatureReply(pm.hPhysicalMonitor, 0x10, out _, out uint curB, out _))
                        {
                            _savedBrightness = curB > 0 ? curB : 65u;
                        }
                        NativeWin32.SetVCPFeature(pm.hPhysicalMonitor, 0x10, 0);
                        bool okPower = NativeWin32.SetVCPFeature(pm.hPhysicalMonitor, 0xD6, 4);
                        if (okPower) anyOk = true;
                    }
                    else
                    {
                        bool okPower = NativeWin32.SetVCPFeature(pm.hPhysicalMonitor, 0xD6, 1);
                        uint b = _savedBrightness ?? 65u;
                        NativeWin32.SetVCPFeature(pm.hPhysicalMonitor, 0x10, b);
                        if (okPower) anyOk = true;
                    }
                }
                if (anyOk)
                {
                    _isSleeping = sleep;
                    if (!sleep) _savedBrightness = null;
                    Console.WriteLine($"[WinBridge] Physical monitor DDC/CI sleep={sleep} (ok={anyOk})");
                }
            }
            finally
            {
                NativeWin32.DestroyPhysicalMonitors(count, phys);
            }
            return anyOk;
        }
    }

    public void RestoreIfSleeping(int x, int y)
    {
        if (_isSleeping) SetSleep(false, x, y);
    }
}

internal sealed class Program
{
    private static volatile bool _capturing = true;
    private static volatile int _monitorIndex = 0;
    private static volatile int _maxWidth = 1280;
    private static volatile int _quality = 74;
    private static volatile int _targetFps = 35;

    private static volatile bool _pcAudioEnabled = true;
    private static string _selectedRenderDeviceId = "default";
    private static volatile bool _reopenLoopback = false;

    private static readonly WaveOutPlayer _audioPlayer = new();
    private static readonly WindowsAudioManager _audioManager = new();
    private static readonly MonitorPowerController _monitorPower = new();
    private static readonly SemaphoreSlim _wsSendLock = new(1, 1);

    private static async Task Main(string[] args)
    {
        // Per-Monitor V2 DPI awareness so 1920x1080 screens are never cropped
        NativeWin32.SetProcessDpiAwarenessContext(new IntPtr(-4));

        static void RestoreAllHardware()
        {
            _audioManager.RestoreAllDefaults();
            var m = GetActiveMonitor();
            _monitorPower.RestoreIfSleeping(m.Bounds.X + m.Bounds.Width / 2, m.Bounds.Y + m.Bounds.Height / 2);
        }
        AppDomain.CurrentDomain.ProcessExit += (_, _) => RestoreAllHardware();
        Console.CancelKeyPress += (_, _) => RestoreAllHardware();

        int port = 8765;
        foreach (var a in args)
        {
            if (a.StartsWith("--port=") && int.TryParse(a.Substring(7), out int p))
                port = p;
        }

        var devices = EnumerateWaveOutDevices();
        int preferredId = PickPreferredAudioDevice(devices);
        if (preferredId >= 0)
        {
            _audioPlayer.Open(preferredId, 48000);
        }

        string wsUrl = $"ws://127.0.0.1:{port}/ws/win-bridge";
        Console.WriteLine($"[WinBridge] Connecting to {wsUrl}, waveOutDevice={preferredId}");

        while (true)
        {
            using var ws = new ClientWebSocket();
            ws.Options.KeepAliveInterval = TimeSpan.FromSeconds(15);
            using var cts = new CancellationTokenSource();

            try
            {
                await ws.ConnectAsync(new Uri(wsUrl), cts.Token);
                await SendHelloAsync(ws, devices, _audioPlayer.CurrentDeviceId, cts.Token);

                var recvTask = ReceiveLoopAsync(ws, cts.Token);
                var capTask = CaptureLoopAsync(ws, cts.Token);
                var monTask = MonitorWatcherLoopAsync(ws, cts.Token);
                var loopbackThread = new Thread(() =>
                    WasapiLoopbackStreamer.Run(
                        () => _pcAudioEnabled,
                        () => _selectedRenderDeviceId,
                        () => _reopenLoopback = false,
                        () => _reopenLoopback,
                        (buf, len) => SendBinaryAsync(ws, buf, len, cts.Token),
                        cts.Token))
                {
                    IsBackground = true,
                    Name = "WinBridge-WasapiLoopback"
                };
                loopbackThread.SetApartmentState(ApartmentState.MTA);
                loopbackThread.Start();

                await Task.WhenAny(recvTask, capTask, monTask);
                cts.Cancel();
            }
            catch (Exception ex)
            {
                Console.Error.WriteLine($"[WinBridge] Connection error: {ex.Message}");
            }

            await Task.Delay(1200);
        }
    }

    private static (int id, string name)[] EnumerateWaveOutDevices()
    {
        uint count = NativeWin32.waveOutGetNumDevs();
        var list = new (int, string)[count];
        uint cb = (uint)Marshal.SizeOf<NativeWin32.WAVEOUTCAPS>();
        for (uint i = 0; i < count; i++)
        {
            NativeWin32.waveOutGetDevCaps(i, out var caps, cb);
            list[i] = ((int)i, caps.szPname ?? $"Device {i}");
        }
        return list;
    }

    private static int PickPreferredAudioDevice((int id, string name)[] devices)
    {
        string[] priorities = { "Steam Streaming Micro", "VoicePad", "Oculus Virtual" };
        foreach (var pat in priorities)
        {
            foreach (var d in devices)
            {
                if (d.name.Contains(pat, StringComparison.OrdinalIgnoreCase))
                    return d.id;
            }
        }
        return devices.Length > 0 ? devices[0].id : -1;
    }

    private static object[] BuildMonitorsPayload()
    {
        var screens = Screen.AllScreens;
        var monitors = new object[screens.Length];
        for (int i = 0; i < screens.Length; i++)
        {
            var s = screens[i];
            monitors[i] = new
            {
                index = i,
                deviceName = s.DeviceName,
                primary = s.Primary,
                x = s.Bounds.X,
                y = s.Bounds.Y,
                width = s.Bounds.Width,
                height = s.Bounds.Height
            };
        }
        return monitors;
    }

    private static string GetMonitorsSignature()
    {
        var screens = Screen.AllScreens;
        var sb = new StringBuilder();
        for (int i = 0; i < screens.Length; i++)
        {
            var s = screens[i];
            sb.Append(i).Append(':').Append(s.DeviceName).Append(':')
              .Append(s.Bounds.X).Append(',').Append(s.Bounds.Y).Append(',')
              .Append(s.Bounds.Width).Append('x').Append(s.Bounds.Height).Append(';');
        }
        return sb.ToString();
    }

    private static void SendMonitorsStatus(ClientWebSocket ws, CancellationToken ct)
    {
        _ = SendTextAsync(ws, JsonSerializer.Serialize(new
        {
            type = "monitors.status",
            monitors = BuildMonitorsPayload()
        }), ct);
    }

    private static async Task MonitorWatcherLoopAsync(ClientWebSocket ws, CancellationToken ct)
    {
        string lastSig = GetMonitorsSignature();
        while (ws.State == WebSocketState.Open && !ct.IsCancellationRequested)
        {
            await Task.Delay(1500, ct);
            string curSig = GetMonitorsSignature();
            if (!string.Equals(curSig, lastSig, StringComparison.Ordinal))
            {
                lastSig = curSig;
                SendMonitorsStatus(ws, ct);
            }
        }
    }

    private static async Task SendHelloAsync(
        ClientWebSocket ws,
        (int id, string name)[] audioDevices,
        int selectedAudio,
        CancellationToken ct)
    {
        var monitors = BuildMonitorsPayload();

        var aud = new object[audioDevices.Length];
        for (int i = 0; i < audioDevices.Length; i++)
        {
            aud[i] = new { id = audioDevices[i].id, name = audioDevices[i].name };
        }

        var renderDevices = WindowsAudioManager.EnumerateEndpoints(NativeWin32.eRender)
            .Where(d => !d.name.Contains("Steam Streaming Micro", StringComparison.OrdinalIgnoreCase))
            .ToArray();
        var captureDevices = WindowsAudioManager.EnumerateEndpoints(NativeWin32.eCapture);

        var hello = JsonSerializer.Serialize(new
        {
            type = "hello",
            monitors,
            audioDevices = aud,
            selectedAudioDevice = selectedAudio,
            renderDevices,
            captureDevices,
            pcAudioEnabled = _pcAudioEnabled,
            routeWindowsToQuest = _audioManager.QuestRenderActive,
            selectedRenderDeviceId = _selectedRenderDeviceId,
            defaultRenderName = WindowsAudioManager.GetDefaultEndpointName(NativeWin32.eRender),
            defaultCaptureName = WindowsAudioManager.GetDefaultEndpointName(NativeWin32.eCapture),
            questMicRoutedToWindows = _audioManager.QuestMicActive,
            monitorSleeping = _monitorPower.IsSleeping
        });
        await SendTextAsync(ws, hello, ct);
    }

    private static void SendAudioStatus(ClientWebSocket ws, bool ok, CancellationToken ct)
    {
        var renderDevices = WindowsAudioManager.EnumerateEndpoints(NativeWin32.eRender)
            .Where(d => !d.name.Contains("Steam Streaming Micro", StringComparison.OrdinalIgnoreCase))
            .ToArray();
        var captureDevices = WindowsAudioManager.EnumerateEndpoints(NativeWin32.eCapture);

        _ = SendTextAsync(ws, JsonSerializer.Serialize(new
        {
            type = "audio.status",
            selectedAudioDevice = _audioPlayer.CurrentDeviceId,
            ok,
            renderDevices,
            captureDevices,
            pcAudioEnabled = _pcAudioEnabled,
            routeWindowsToQuest = _audioManager.QuestRenderActive,
            selectedRenderDeviceId = _selectedRenderDeviceId,
            defaultRenderName = WindowsAudioManager.GetDefaultEndpointName(NativeWin32.eRender),
            defaultCaptureName = WindowsAudioManager.GetDefaultEndpointName(NativeWin32.eCapture),
            questMicRoutedToWindows = _audioManager.QuestMicActive
        }), ct);
    }

    private static async Task SendTextAsync(ClientWebSocket ws, string text, CancellationToken ct)
    {
        byte[] bytes = Encoding.UTF8.GetBytes(text);
        await _wsSendLock.WaitAsync(ct);
        try
        {
            if (ws.State == WebSocketState.Open)
                await ws.SendAsync(bytes, WebSocketMessageType.Text, true, ct);
        }
        finally
        {
            _wsSendLock.Release();
        }
    }

    private static async Task SendBinaryAsync(ClientWebSocket ws, byte[] bytes, int length, CancellationToken ct)
    {
        await _wsSendLock.WaitAsync(ct);
        try
        {
            if (ws.State == WebSocketState.Open)
                await ws.SendAsync(new ArraySegment<byte>(bytes, 0, length), WebSocketMessageType.Binary, true, ct);
        }
        finally
        {
            _wsSendLock.Release();
        }
    }

    private static async Task ReceiveLoopAsync(ClientWebSocket ws, CancellationToken ct)
    {
        var buf = new byte[128 * 1024];
        using var ms = new MemoryStream();

        while (ws.State == WebSocketState.Open && !ct.IsCancellationRequested)
        {
            ms.SetLength(0);
            WebSocketReceiveResult res;
            do
            {
                res = await ws.ReceiveAsync(buf, ct);
                if (res.MessageType == WebSocketMessageType.Close) return;
                ms.Write(buf, 0, res.Count);
            } while (!res.EndOfMessage);

            byte[] payload = ms.ToArray();
            if (res.MessageType == WebSocketMessageType.Binary)
            {
                if (payload.Length > 1 && payload[0] == 0x01)
                {
                    _audioPlayer.EnqueuePcm(payload, 1, payload.Length - 1);
                }
            }
            else if (res.MessageType == WebSocketMessageType.Text)
            {
                HandleJsonCommand(ws, Encoding.UTF8.GetString(payload), ct);
            }
        }
    }

    private static void HandleJsonCommand(ClientWebSocket ws, string json, CancellationToken ct)
    {
        try
        {
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            string type = root.TryGetProperty("type", out var tProp) ? (tProp.GetString() ?? "") : "";

            switch (type)
            {
                case "capture.config":
                    if (root.TryGetProperty("enabled", out var en)) _capturing = en.GetBoolean();
                    if (root.TryGetProperty("monitorIndex", out var mi)) _monitorIndex = Math.Max(0, mi.GetInt32());
                    if (root.TryGetProperty("maxWidth", out var mw)) _maxWidth = Math.Clamp(mw.GetInt32(), 640, 2560);
                    if (root.TryGetProperty("quality", out var q)) _quality = Math.Clamp(q.GetInt32(), 30, 95);
                    if (root.TryGetProperty("fps", out var fp)) _targetFps = Math.Clamp(fp.GetInt32(), 5, 90);
                    break;

                case "monitor.sleep":
                {
                    bool sleep = root.TryGetProperty("sleep", out var sl) && sl.GetBoolean();
                    var mon = GetMonitorByIndex(GetOptInt(root, "monitorIndex") ?? 0);
                    int cx = mon.Bounds.X + mon.Bounds.Width / 2;
                    int cy = mon.Bounds.Y + mon.Bounds.Height / 2;
                    bool ok = _monitorPower.SetSleep(sleep, cx, cy);
                    _ = SendTextAsync(ws, JsonSerializer.Serialize(new
                    {
                        type = "monitor.status",
                        monitorSleeping = _monitorPower.IsSleeping,
                        ok
                    }), ct);
                    break;
                }

                case "monitors.refresh":
                    SendMonitorsStatus(ws, ct);
                    break;

                case "audio.setDevice":
                    if (root.TryGetProperty("deviceId", out var did))
                    {
                        int id = did.GetInt32();
                        bool ok = _audioPlayer.Open(id, 48000);
                        SendAudioStatus(ws, ok, ct);
                    }
                    break;

                case "pcAudio.config":
                {
                    bool ok = true;
                    if (root.TryGetProperty("enabled", out var pcEn))
                    {
                        _pcAudioEnabled = pcEn.GetBoolean();
                    }
                    if (root.TryGetProperty("routeWindowsToQuest", out var rqProp))
                    {
                        bool rq = rqProp.GetBoolean();
                        ok = _audioManager.SetQuestOnlyRender(rq);
                        _selectedRenderDeviceId = "default";
                        _reopenLoopback = true;
                    }
                    if (root.TryGetProperty("renderDeviceId", out var rdProp))
                    {
                        string nextId = rdProp.GetString() ?? "default";
                        if (!string.Equals(nextId, _selectedRenderDeviceId, StringComparison.Ordinal))
                        {
                            _selectedRenderDeviceId = nextId;
                            _reopenLoopback = true;
                        }
                    }
                    SendAudioStatus(ws, ok, ct);
                    break;
                }

                case "mic.routeWindows":
                {
                    bool enable = root.TryGetProperty("enabled", out var me) && me.GetBoolean();
                    if (enable)
                    {
                        var devices = EnumerateWaveOutDevices();
                        int cur = _audioPlayer.CurrentDeviceId;
                        string? curName = cur >= 0 && cur < devices.Length ? devices[cur].name : null;
                        bool isVirtualSink = curName != null && (
                            curName.Contains("Steam Streaming Micro", StringComparison.OrdinalIgnoreCase) ||
                            curName.Contains("VoicePad", StringComparison.OrdinalIgnoreCase) ||
                            curName.Contains("Oculus Virtual", StringComparison.OrdinalIgnoreCase));
                        if (!isVirtualSink)
                        {
                            int pref = PickPreferredAudioDevice(devices);
                            if (pref >= 0) _audioPlayer.Open(pref, 48000);
                        }
                    }
                    bool ok = _audioManager.SetQuestDefaultMic(enable);
                    SendAudioStatus(ws, ok, ct);
                    break;
                }

                case "mouse.move":
                    MoveCursor(GetNorm(root, "x"), GetNorm(root, "y"), GetOptInt(root, "monitorIndex"));
                    break;

                case "mouse.down":
                    MoveCursor(GetNorm(root, "x"), GetNorm(root, "y"), GetOptInt(root, "monitorIndex"));
                    MouseButton(GetStr(root, "button", "left"), true);
                    break;

                case "mouse.up":
                    MoveCursor(GetNorm(root, "x"), GetNorm(root, "y"), GetOptInt(root, "monitorIndex"));
                    MouseButton(GetStr(root, "button", "left"), false);
                    break;

                case "mouse.click":
                    MoveCursor(GetNorm(root, "x"), GetNorm(root, "y"), GetOptInt(root, "monitorIndex"));
                    int cnt = root.TryGetProperty("count", out var cProp) ? Math.Clamp(cProp.GetInt32(), 1, 2) : 1;
                    string btn = GetStr(root, "button", "left");
                    for (int i = 0; i < cnt; i++)
                    {
                        MouseButton(btn, true);
                        MouseButton(btn, false);
                    }
                    break;

                case "mouse.wheel":
                    int delta = root.TryGetProperty("delta", out var dProp) ? dProp.GetInt32() : 0;
                    SendMouseWheel(delta);
                    break;

                case "key.text":
                    string text = GetStr(root, "text", "");
                    if (!string.IsNullOrEmpty(text)) SendUnicodeText(text);
                    break;

                case "key.combo":
                    ushort vk = root.TryGetProperty("vk", out var vkProp) ? (ushort)vkProp.GetInt32() : (ushort)0;
                    bool ctrl = root.TryGetProperty("ctrl", out var cP) && cP.GetBoolean();
                    bool alt = root.TryGetProperty("alt", out var aP) && aP.GetBoolean();
                    bool shift = root.TryGetProperty("shift", out var sP) && sP.GetBoolean();
                    bool win = root.TryGetProperty("win", out var wP) && wP.GetBoolean();
                    if (vk != 0) SendKeyCombo(vk, ctrl, alt, shift, win);
                    break;
            }
        }
        catch (Exception ex)
        {
            Console.Error.WriteLine($"[WinBridge] Bad cmd: {ex.Message}");
        }
    }

    private static double GetNorm(JsonElement root, string name) =>
        root.TryGetProperty(name, out var p) ? Math.Clamp(p.GetDouble(), 0.0, 1.0) : 0.5;

    private static string GetStr(JsonElement root, string name, string def) =>
        root.TryGetProperty(name, out var p) ? (p.GetString() ?? def) : def;

    private static int? GetOptInt(JsonElement root, string name) =>
        root.TryGetProperty(name, out var p) && p.ValueKind == JsonValueKind.Number ? p.GetInt32() : null;

    private static Screen GetMonitorByIndex(int? monitorIndex = null)
    {
        var all = Screen.AllScreens;
        if (all.Length == 0) return Screen.PrimaryScreen!;
        int idx = Math.Clamp(monitorIndex ?? _monitorIndex, 0, all.Length - 1);
        return all[idx];
    }

    private static Screen GetActiveMonitor() => GetMonitorByIndex(null);

    private static void MoveCursor(double normX, double normY, int? monitorIndex = null)
    {
        var mon = GetMonitorByIndex(monitorIndex);
        int px = mon.Bounds.X + (int)Math.Round(normX * (mon.Bounds.Width - 1));
        int py = mon.Bounds.Y + (int)Math.Round(normY * (mon.Bounds.Height - 1));

        int vx = NativeWin32.GetSystemMetrics(NativeWin32.SM_XVIRTUALSCREEN);
        int vy = NativeWin32.GetSystemMetrics(NativeWin32.SM_YVIRTUALSCREEN);
        int vw = Math.Max(1, NativeWin32.GetSystemMetrics(NativeWin32.SM_CXVIRTUALSCREEN));
        int vh = Math.Max(1, NativeWin32.GetSystemMetrics(NativeWin32.SM_CYVIRTUALSCREEN));

        int absX = (int)Math.Round(((px - vx) * 65535.0) / Math.Max(1, vw - 1));
        int absY = (int)Math.Round(((py - vy) * 65535.0) / Math.Max(1, vh - 1));

        var inp = new NativeWin32.INPUT
        {
            type = NativeWin32.INPUT_MOUSE,
            U = new NativeWin32.InputUnion
            {
                mi = new NativeWin32.MOUSEINPUT
                {
                    dx = Math.Clamp(absX, 0, 65535),
                    dy = Math.Clamp(absY, 0, 65535),
                    dwFlags = NativeWin32.MOUSEEVENTF_MOVE | NativeWin32.MOUSEEVENTF_ABSOLUTE | NativeWin32.MOUSEEVENTF_VIRTUALDESK
                }
            }
        };
        NativeWin32.SendInput(1, new[] { inp }, Marshal.SizeOf<NativeWin32.INPUT>());
    }

    private static void MouseButton(string button, bool down)
    {
        uint flag = button.ToLowerInvariant() switch
        {
            "right" => down ? NativeWin32.MOUSEEVENTF_RIGHTDOWN : NativeWin32.MOUSEEVENTF_RIGHTUP,
            "middle" => down ? NativeWin32.MOUSEEVENTF_MIDDLEDOWN : NativeWin32.MOUSEEVENTF_MIDDLEUP,
            _ => down ? NativeWin32.MOUSEEVENTF_LEFTDOWN : NativeWin32.MOUSEEVENTF_LEFTUP
        };
        var inp = new NativeWin32.INPUT
        {
            type = NativeWin32.INPUT_MOUSE,
            U = new NativeWin32.InputUnion
            {
                mi = new NativeWin32.MOUSEINPUT { dwFlags = flag }
            }
        };
        NativeWin32.SendInput(1, new[] { inp }, Marshal.SizeOf<NativeWin32.INPUT>());
    }

    private static void SendMouseWheel(int delta)
    {
        var inp = new NativeWin32.INPUT
        {
            type = NativeWin32.INPUT_MOUSE,
            U = new NativeWin32.InputUnion
            {
                mi = new NativeWin32.MOUSEINPUT
                {
                    mouseData = unchecked((uint)delta),
                    dwFlags = NativeWin32.MOUSEEVENTF_WHEEL
                }
            }
        };
        NativeWin32.SendInput(1, new[] { inp }, Marshal.SizeOf<NativeWin32.INPUT>());
    }

    private static void SendUnicodeText(string text)
    {
        var list = new NativeWin32.INPUT[text.Length * 2];
        int k = 0;
        foreach (char ch in text)
        {
            list[k++] = new NativeWin32.INPUT
            {
                type = NativeWin32.INPUT_KEYBOARD,
                U = new NativeWin32.InputUnion
                {
                    ki = new NativeWin32.KEYBDINPUT { wScan = ch, dwFlags = NativeWin32.KEYEVENTF_UNICODE }
                }
            };
            list[k++] = new NativeWin32.INPUT
            {
                type = NativeWin32.INPUT_KEYBOARD,
                U = new NativeWin32.InputUnion
                {
                    ki = new NativeWin32.KEYBDINPUT { wScan = ch, dwFlags = NativeWin32.KEYEVENTF_UNICODE | NativeWin32.KEYEVENTF_KEYUP }
                }
            };
        }
        NativeWin32.SendInput((uint)list.Length, list, Marshal.SizeOf<NativeWin32.INPUT>());
    }

    private static void SendKeyCombo(ushort vk, bool ctrl, bool alt, bool shift, bool win)
    {
        const ushort VK_SHIFT = 0x10;
        const ushort VK_CONTROL = 0x11;
        const ushort VK_MENU = 0x12;
        const ushort VK_LWIN = 0x5B;

        static NativeWin32.INPUT KeyEvent(ushort code, bool up)
        {
            bool ext = code == 0x5B || code == 0x5C || (code >= 0x21 && code <= 0x28) || code == 0x2D || code == 0x2E;
            uint flags = (up ? NativeWin32.KEYEVENTF_KEYUP : 0) | (ext ? NativeWin32.KEYEVENTF_EXTENDEDKEY : 0);
            return new NativeWin32.INPUT
            {
                type = NativeWin32.INPUT_KEYBOARD,
                U = new NativeWin32.InputUnion { ki = new NativeWin32.KEYBDINPUT { wVk = code, dwFlags = flags } }
            };
        }

        var seq = new System.Collections.Generic.List<NativeWin32.INPUT>();
        if (ctrl) seq.Add(KeyEvent(VK_CONTROL, false));
        if (alt) seq.Add(KeyEvent(VK_MENU, false));
        if (shift) seq.Add(KeyEvent(VK_SHIFT, false));
        if (win) seq.Add(KeyEvent(VK_LWIN, false));
        seq.Add(KeyEvent(vk, false));
        seq.Add(KeyEvent(vk, true));
        if (win) seq.Add(KeyEvent(VK_LWIN, true));
        if (shift) seq.Add(KeyEvent(VK_SHIFT, true));
        if (alt) seq.Add(KeyEvent(VK_MENU, true));
        if (ctrl) seq.Add(KeyEvent(VK_CONTROL, true));

        NativeWin32.SendInput((uint)seq.Count, seq.ToArray(), Marshal.SizeOf<NativeWin32.INPUT>());
    }

    private static ImageCodecInfo? GetJpegEncoder()
    {
        foreach (var c in ImageCodecInfo.GetImageEncoders())
        {
            if (c.FormatID == ImageFormat.Jpeg.Guid) return c;
        }
        return null;
    }

    private static async Task CaptureLoopAsync(ClientWebSocket ws, CancellationToken ct)
    {
        var jpegCodec = GetJpegEncoder();
        if (jpegCodec == null) throw new InvalidOperationException("No JPEG encoder found");

        Bitmap? rawBmp = null;
        Bitmap? scaledBmp = null;
        Graphics? rawGfx = null;
        Graphics? scaledGfx = null;
        int curRawW = 0, curRawH = 0, curOutW = 0, curOutH = 0;
        int lastQuality = -1;
        EncoderParameters? encParams = null;

        using var ms = new MemoryStream(256 * 1024);
        var sw = new Stopwatch();

        try
        {
            while (ws.State == WebSocketState.Open && !ct.IsCancellationRequested)
            {
                if (!_capturing)
                {
                    await Task.Delay(50, ct);
                    continue;
                }

                sw.Restart();
                var mon = GetActiveMonitor();
                int srcW = Math.Max(1, mon.Bounds.Width);
                int srcH = Math.Max(1, mon.Bounds.Height);
                int targetMaxW = _maxWidth;
                int outW = Math.Min(srcW, targetMaxW);
                int outH = Math.Max(1, (int)Math.Round(srcH * (outW / (double)srcW)));

                if (rawBmp == null || curRawW != srcW || curRawH != srcH)
                {
                    rawGfx?.Dispose();
                    rawBmp?.Dispose();
                    rawBmp = new Bitmap(srcW, srcH, PixelFormat.Format32bppRgb);
                    rawGfx = Graphics.FromImage(rawBmp);
                    curRawW = srcW;
                    curRawH = srcH;
                }
                if (scaledBmp == null || curOutW != outW || curOutH != outH)
                {
                    scaledGfx?.Dispose();
                    scaledBmp?.Dispose();
                    scaledBmp = new Bitmap(outW, outH, PixelFormat.Format24bppRgb);
                    scaledGfx = Graphics.FromImage(scaledBmp);
                    scaledGfx.InterpolationMode = InterpolationMode.Bilinear;
                    scaledGfx.CompositingQuality = CompositingQuality.HighSpeed;
                    curOutW = outW;
                    curOutH = outH;
                }

                rawGfx!.CopyFromScreen(mon.Bounds.X, mon.Bounds.Y, 0, 0, new Size(srcW, srcH), CopyPixelOperation.SourceCopy);

                // Draw live Windows mouse cursor
                var ci = new NativeWin32.CURSORINFO { cbSize = Marshal.SizeOf<NativeWin32.CURSORINFO>() };
                if (NativeWin32.GetCursorInfo(ref ci) && (ci.flags & NativeWin32.CURSOR_SHOWING) != 0)
                {
                    int cx = ci.ptScreenPos.x - mon.Bounds.X;
                    int cy = ci.ptScreenPos.y - mon.Bounds.Y;
                    if (NativeWin32.GetIconInfo(ci.hCursor, out var ii))
                    {
                        IntPtr hdc = rawGfx.GetHdc();
                        NativeWin32.DrawIconEx(hdc, cx - ii.xHotspot, cy - ii.yHotspot, ci.hCursor, 0, 0, 0, IntPtr.Zero, NativeWin32.DI_NORMAL);
                        rawGfx.ReleaseHdc(hdc);
                        if (ii.hbmMask != IntPtr.Zero) NativeWin32.DeleteObject(ii.hbmMask);
                        if (ii.hbmColor != IntPtr.Zero) NativeWin32.DeleteObject(ii.hbmColor);
                    }
                }

                Bitmap toEncode = (outW == srcW && outH == srcH) ? rawBmp : scaledBmp!;
                if (toEncode != rawBmp)
                {
                    scaledGfx!.DrawImage(rawBmp, 0, 0, outW, outH);
                }

                int q = _quality;
                if (encParams == null || lastQuality != q)
                {
                    encParams?.Dispose();
                    encParams = new EncoderParameters(1);
                    encParams.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, (long)q);
                    lastQuality = q;
                }

                ms.SetLength(1);
                ms.Seek(0, SeekOrigin.Begin);
                ms.WriteByte(0x10);
                toEncode.Save(ms, jpegCodec, encParams);

                if (ms.TryGetBuffer(out ArraySegment<byte> seg) && seg.Array != null)
                {
                    await SendBinaryAsync(ws, seg.Array, (int)ms.Length, ct);
                }

                int frameBudgetMs = Math.Max(14, 1000 / Math.Max(1, _targetFps));
                int remain = frameBudgetMs - (int)sw.ElapsedMilliseconds;
                if (remain > 1) await Task.Delay(remain, ct);
            }
        }
        finally
        {
            encParams?.Dispose();
            scaledGfx?.Dispose();
            scaledBmp?.Dispose();
            rawGfx?.Dispose();
            rawBmp?.Dispose();
        }
    }
}
