#define NOMINMAX
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <windowsx.h>
#include <shellapi.h>
#include <shlobj.h>
#include <shobjidl.h>
#include <dwmapi.h>
#include <commctrl.h>
#include <winhttp.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cwctype>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#pragma comment(lib, "user32.lib")
#pragma comment(lib, "gdi32.lib")
#pragma comment(lib, "shell32.lib")
#pragma comment(lib, "advapi32.lib")
#pragma comment(lib, "ole32.lib")
#pragma comment(lib, "winhttp.lib")
#pragma comment(lib, "dwmapi.lib")
#pragma comment(lib, "comctl32.lib")

namespace {

// Colors (dark graphite slate)
constexpr COLORREF CLR_BG         = RGB(17, 20, 27);
constexpr COLORREF CLR_CARD       = RGB(26, 31, 42);
constexpr COLORREF CLR_CARD_ALT   = RGB(21, 25, 34);
constexpr COLORREF CLR_BORDER     = RGB(45, 55, 74);
constexpr COLORREF CLR_BTN        = RGB(37, 45, 62);
constexpr COLORREF CLR_BTN_PRESS  = RGB(52, 64, 88);
constexpr COLORREF CLR_ACCENT     = RGB(59, 130, 246);
constexpr COLORREF CLR_GREEN      = RGB(16, 185, 129);
constexpr COLORREF CLR_AMBER      = RGB(245, 158, 11);
constexpr COLORREF CLR_RED        = RGB(220, 68, 68);
constexpr COLORREF CLR_TEXT       = RGB(241, 245, 249);
constexpr COLORREF CLR_MUTED      = RGB(148, 163, 184);

constexpr UINT WM_APP_TRAY       = WM_APP + 1;
constexpr UINT WM_APP_POLL_DONE  = WM_APP + 2;
constexpr UINT WM_APP_ACTION     = WM_APP + 3;
constexpr UINT WM_APP_ADB_DONE   = WM_APP + 4;
constexpr UINT TIMER_POLL_ID     = 1001;

// Control IDs
enum CtrlId {
    ID_BTN_TOGGLE_SERVER = 201,
    ID_BTN_ADB_LINK,
    ID_BTN_OPEN_LOG,
    ID_LIST_APPS,
    ID_BTN_APP_LAUNCH,
    ID_BTN_APP_RELOAD,
    ID_BTN_APP_STOP,
    ID_BTN_APP_STOP_ALL,
    ID_BTN_OPEN_APPS_DIR,
    ID_BTN_CHANGE_WS,
    ID_BTN_COPY_PROMPT,
    ID_CHK_AUTOSTART,
    ID_BTN_MINIMIZE_TRAY,
    ID_TRAY_SHOW = 301,
    ID_TRAY_TOGGLE_SERVER,
    ID_TRAY_OPEN_APPS,
    ID_TRAY_COPY_PROMPT,
    ID_TRAY_EXIT
};

struct AppEntry {
    std::wstring name;
    std::wstring title;
    std::wstring source; // "builtin" | "user"
    bool isSystem = false;
    bool running = false;
};

struct PollSnapshot {
    bool serverAlive = false;
    bool httpReachable = false;
    bool questConnected = false;
    std::wstring lanIp;
    std::vector<AppEntry> apps;
};

// ---------------- String Helpers ----------------
std::wstring Utf8ToWide(const std::string& s) {
    if (s.empty()) return L"";
    int n = MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), nullptr, 0);
    if (n <= 0) return L"";
    std::wstring out(n, L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), out.data(), n);
    return out;
}

std::string WideToUtf8(const std::wstring& s) {
    if (s.empty()) return "";
    int n = WideCharToMultiByte(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), nullptr, 0, nullptr, nullptr);
    if (n <= 0) return "";
    std::string out(n, '\0');
    WideCharToMultiByte(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), out.data(), n, nullptr, nullptr);
    return out;
}

bool DirExists(const std::wstring& p) {
    DWORD a = GetFileAttributesW(p.c_str());
    return a != INVALID_FILE_ATTRIBUTES && (a & FILE_ATTRIBUTE_DIRECTORY) != 0;
}

bool FileExists(const std::wstring& p) {
    DWORD a = GetFileAttributesW(p.c_str());
    return a != INVALID_FILE_ATTRIBUTES && (a & FILE_ATTRIBUTE_DIRECTORY) == 0;
}

std::wstring JoinPath(const std::wstring& a, const std::wstring& b) {
    if (a.empty()) return b;
    if (a.back() == L'\\' || a.back() == L'/') return a + b;
    return a + L"\\" + b;
}

std::wstring ParentDir(const std::wstring& p) {
    size_t pos = p.find_last_of(L"\\/");
    return (pos == std::wstring::npos) ? L"" : p.substr(0, pos);
}

std::wstring GetExePath() {
    std::wstring buf(MAX_PATH, L'\0');
    for (;;) {
        DWORD len = GetModuleFileNameW(nullptr, buf.data(), static_cast<DWORD>(buf.size()));
        if (len < buf.size() - 1) {
            buf.resize(len);
            return buf;
        }
        buf.resize(buf.size() * 2);
    }
}

std::wstring GetKnownEnvDir(const wchar_t* varName) {
    DWORD len = GetEnvironmentVariableW(varName, nullptr, 0);
    if (len == 0) return L"";
    std::wstring buf(len, L'\0');
    GetEnvironmentVariableW(varName, buf.data(), len);
    if (!buf.empty() && buf.back() == L'\0') buf.pop_back();
    return buf;
}

void EnsureDirRecursive(const std::wstring& dir) {
    if (dir.empty() || DirExists(dir)) return;
    SHCreateDirectoryExW(nullptr, dir.c_str(), nullptr);
}

// ---------------- Minimal JSON Extraction Helpers ----------------
size_t SkipWs(const std::string& j, size_t i) {
    while (i < j.size() && (j[i] == ' ' || j[i] == '\t' || j[i] == '\r' || j[i] == '\n')) ++i;
    return i;
}

bool ReadJsonString(const std::string& j, size_t& i, std::string& out) {
    if (i >= j.size() || j[i] != '"') return false;
    ++i;
    out.clear();
    while (i < j.size()) {
        char c = j[i++];
        if (c == '"') return true;
        if (c == '\\' && i < j.size()) {
            char e = j[i++];
            switch (e) {
                case '"': out.push_back('"'); break;
                case '\\': out.push_back('\\'); break;
                case '/': out.push_back('/'); break;
                case 'n': out.push_back('\n'); break;
                case 'r': out.push_back('\r'); break;
                case 't': out.push_back('\t'); break;
                case 'u':
                    if (i + 4 <= j.size()) {
                        unsigned code = 0;
                        for (int k = 0; k < 4; ++k) {
                            char h = j[i + k];
                            code <<= 4;
                            if (h >= '0' && h <= '9') code |= (h - '0');
                            else if (h >= 'a' && h <= 'f') code |= (h - 'a' + 10);
                            else if (h >= 'A' && h <= 'F') code |= (h - 'A' + 10);
                        }
                        if (code < 0x80) out.push_back(static_cast<char>(code));
                        else out.push_back('?');
                        i += 4;
                    }
                    break;
                default: out.push_back(e); break;
            }
        } else {
            out.push_back(c);
        }
    }
    return false;
}

size_t SkipJsonValue(const std::string& j, size_t i) {
    i = SkipWs(j, i);
    if (i >= j.size()) return i;
    char c = j[i];
    if (c == '"') {
        std::string tmp;
        ReadJsonString(j, i, tmp);
        return i;
    }
    if (c == '{' || c == '[') {
        char open = c;
        char close = (c == '{') ? '}' : ']';
        int depth = 1;
        ++i;
        while (i < j.size() && depth > 0) {
            if (j[i] == '"') {
                std::string tmp;
                ReadJsonString(j, i, tmp);
                continue;
            }
            if (j[i] == open) ++depth;
            else if (j[i] == close) --depth;
            ++i;
        }
        return i;
    }
    while (i < j.size() && j[i] != ',' && j[i] != '}' && j[i] != ']') ++i;
    return i;
}

bool ExtractTopLevelBool(const std::string& obj, const std::string& key, bool fallback = false) {
    size_t i = SkipWs(obj, 0);
    if (i >= obj.size() || obj[i] != '{') return fallback;
    ++i;
    while (i < obj.size()) {
        i = SkipWs(obj, i);
        if (i >= obj.size() || obj[i] == '}') break;
        if (obj[i] == ',') { ++i; continue; }
        std::string k;
        if (!ReadJsonString(obj, i, k)) break;
        i = SkipWs(obj, i);
        if (i < obj.size() && obj[i] == ':') ++i;
        i = SkipWs(obj, i);
        if (k == key) {
            if (obj.compare(i, 4, "true") == 0) return true;
            if (obj.compare(i, 5, "false") == 0) return false;
            return fallback;
        }
        i = SkipJsonValue(obj, i);
    }
    return fallback;
}

std::string ExtractTopLevelString(const std::string& obj, const std::string& key) {
    size_t i = SkipWs(obj, 0);
    if (i >= obj.size() || obj[i] != '{') return "";
    ++i;
    while (i < obj.size()) {
        i = SkipWs(obj, i);
        if (i >= obj.size() || obj[i] == '}') break;
        if (obj[i] == ',') { ++i; continue; }
        std::string k;
        if (!ReadJsonString(obj, i, k)) break;
        i = SkipWs(obj, i);
        if (i < obj.size() && obj[i] == ':') ++i;
        i = SkipWs(obj, i);
        if (k == key && i < obj.size() && obj[i] == '"') {
            std::string val;
            ReadJsonString(obj, i, val);
            return val;
        }
        i = SkipJsonValue(obj, i);
    }
    return "";
}

std::string ExtractTopLevelSlice(const std::string& obj, const std::string& key) {
    size_t i = SkipWs(obj, 0);
    if (i >= obj.size() || obj[i] != '{') return "";
    ++i;
    while (i < obj.size()) {
        i = SkipWs(obj, i);
        if (i >= obj.size() || obj[i] == '}') break;
        if (obj[i] == ',') { ++i; continue; }
        std::string k;
        if (!ReadJsonString(obj, i, k)) break;
        i = SkipWs(obj, i);
        if (i < obj.size() && obj[i] == ':') ++i;
        i = SkipWs(obj, i);
        if (k == key) {
            size_t start = i;
            size_t end = SkipJsonValue(obj, i);
            return obj.substr(start, end - start);
        }
        i = SkipJsonValue(obj, i);
    }
    return "";
}

std::vector<AppEntry> ParseAppsJson(const std::string& json) {
    std::vector<AppEntry> out;
    std::string arr = ExtractTopLevelSlice(json, "apps");
    size_t i = SkipWs(arr, 0);
    if (i >= arr.size() || arr[i] != '[') return out;
    ++i;
    while (i < arr.size()) {
        i = SkipWs(arr, i);
        if (i >= arr.size() || arr[i] == ']') break;
        if (arr[i] == ',') { ++i; continue; }
        size_t start = i;
        size_t end = SkipJsonValue(arr, i);
        if (arr[start] == '{' && end > start) {
            std::string item = arr.substr(start, end - start);
            AppEntry e;
            e.name = Utf8ToWide(ExtractTopLevelString(item, "name"));
            e.title = Utf8ToWide(ExtractTopLevelString(item, "title"));
            if (e.title.empty()) e.title = e.name;
            e.source = Utf8ToWide(ExtractTopLevelString(item, "source"));
            if (e.source.empty()) e.source = L"builtin";
            e.isSystem = ExtractTopLevelBool(item, "system", false);
            e.running = ExtractTopLevelBool(item, "running", false);
            if (!e.name.empty()) out.push_back(std::move(e));
        }
        i = end;
    }
    return out;
}

std::string ExtractFirstArrayString(const std::string& json, const std::string& key) {
    std::string arr = ExtractTopLevelSlice(json, key);
    size_t i = SkipWs(arr, 0);
    if (i >= arr.size() || arr[i] != '[') return "";
    i = SkipWs(arr, i + 1);
    if (i < arr.size() && arr[i] == '"') {
        std::string val;
        ReadJsonString(arr, i, val);
        return val;
    }
    return "";
}

// ---------------- WinHTTP Client ----------------
bool HttpRequest(int port, const wchar_t* method, const std::wstring& path, const std::string& body, std::string& outResp, int& outStatus) {
    outResp.clear();
    outStatus = 0;

    HINTERNET hSession = WinHttpOpen(L"Quest-AR-Shell-Launcher/1.0", WINHTTP_ACCESS_TYPE_NO_PROXY, nullptr, nullptr, 0);
    if (!hSession) return false;

    WinHttpSetTimeouts(hSession, 400, 500, 1200, 1500);
    HINTERNET hConn = WinHttpConnect(hSession, L"127.0.0.1", static_cast<INTERNET_PORT>(port), 0);
    if (!hConn) {
        WinHttpCloseHandle(hSession);
        return false;
    }

    HINTERNET hReq = WinHttpOpenRequest(hConn, method, path.c_str(), nullptr, WINHTTP_NO_REFERER, WINHTTP_DEFAULT_ACCEPT_TYPES, 0);
    if (!hReq) {
        WinHttpCloseHandle(hConn);
        WinHttpCloseHandle(hSession);
        return false;
    }

    const wchar_t* headers = body.empty() ? WINHTTP_NO_ADDITIONAL_HEADERS : L"Content-Type: application/json\r\n";
    BOOL ok = WinHttpSendRequest(
        hReq,
        headers,
        body.empty() ? 0 : static_cast<DWORD>(-1),
        body.empty() ? WINHTTP_NO_REQUEST_DATA : const_cast<char*>(body.data()),
        static_cast<DWORD>(body.size()),
        static_cast<DWORD>(body.size()),
        0
    );

    if (ok) ok = WinHttpReceiveResponse(hReq, nullptr);
    if (ok) {
        DWORD status = 0;
        DWORD statusLen = sizeof(status);
        WinHttpQueryHeaders(hReq, WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER, WINHTTP_HEADER_NAME_BY_INDEX, &status, &statusLen, WINHTTP_NO_HEADER_INDEX);
        outStatus = static_cast<int>(status);

        DWORD avail = 0;
        while (WinHttpQueryDataAvailable(hReq, &avail) && avail > 0) {
            std::string chunk(avail, '\0');
            DWORD read = 0;
            if (WinHttpReadData(hReq, chunk.data(), avail, &read) && read > 0) {
                chunk.resize(read);
                outResp.append(chunk);
            } else {
                break;
            }
        }
    }

    WinHttpCloseHandle(hReq);
    WinHttpCloseHandle(hConn);
    WinHttpCloseHandle(hSession);
    return ok == TRUE;
}

// ---------------- Controller & Application State ----------------
struct LauncherState {
    HWND hwnd = nullptr;
    HFONT fontTitle = nullptr;
    HFONT fontBold = nullptr;
    HFONT fontUi = nullptr;
    HFONT fontMono = nullptr;
    HBRUSH brBg = nullptr;
    HBRUSH brCard = nullptr;
    HBRUSH brCardAlt = nullptr;
    HICON trayIcon = nullptr;

    // Controls
    HWND btnToggleServer = nullptr;
    HWND btnAdbLink = nullptr;
    HWND btnOpenLog = nullptr;
    HWND listApps = nullptr;
    HWND btnAppLaunch = nullptr;
    HWND btnAppReload = nullptr;
    HWND btnAppStop = nullptr;
    HWND btnAppStopAll = nullptr;
    HWND btnOpenAppsDir = nullptr;
    HWND btnChangeWs = nullptr;
    HWND btnCopyPrompt = nullptr;
    HWND chkAutoStart = nullptr;
    HWND btnMinTray = nullptr;

    // Paths & Config
    std::wstring exePath;
    std::wstring controllerRoot;
    std::wstring nodeExe;
    std::wstring workspaceDir;
    std::wstring dataDir;
    std::wstring settingsIni;
    std::wstring serverLogPath;
    int port = 8765;
    bool autoStartServer = true;
    bool startMinimized = false;
    bool trayAdded = false;
    bool hiddenToTray = false;

    // Child process + Job Object (guarantees clean teardown with zero orphans)
    HANDLE hServerJob = nullptr;
    HANDLE hServerProc = nullptr;
    bool serverOwnedByUs = false;
    bool shuttingDown = false;

    // Live polled status
    std::mutex mu;
    PollSnapshot snapshot;
    std::wstring footerNotice = L"Ready.";
    std::atomic<bool> pollBusy{false};
    std::atomic<bool> adbBusy{false};
};

LauncherState g;
UINT WM_SHOW_EXISTING = 0;

int S(int px) {
    UINT dpi = g.hwnd ? GetDpiForWindow(g.hwnd) : 96;
    return MulDiv(px, static_cast<int>(dpi), 96);
}

std::wstring FindControllerRoot(const std::wstring& exeDir) {
    const std::wstring candidates[] = {
        JoinPath(exeDir, L"pc-controller"),
        JoinPath(ParentDir(exeDir), L"pc-controller"),
        JoinPath(ParentDir(ParentDir(exeDir)), L"pc-controller")
    };
    for (const auto& c : candidates) {
        if (FileExists(JoinPath(JoinPath(c, L"src"), L"index.mjs"))) {
            return c;
        }
    }
    return L"";
}

std::wstring FindNodeExe(const std::wstring& exeDir) {
    const std::wstring bundled = JoinPath(JoinPath(exeDir, L"runtime"), L"node.exe");
    if (FileExists(bundled)) return bundled;
    const std::wstring adjacent = JoinPath(exeDir, L"node.exe");
    if (FileExists(adjacent)) return adjacent;

    wchar_t buf[MAX_PATH]{};
    if (SearchPathW(nullptr, L"node.exe", nullptr, MAX_PATH, buf, nullptr) > 0) {
        return buf;
    }
    const std::wstring pfNode = L"C:\\Program Files\\nodejs\\node.exe";
    if (FileExists(pfNode)) return pfNode;
    return L"";
}

std::wstring FindAdbExe(const std::wstring& exeDir) {
    const std::wstring bundled = JoinPath(JoinPath(exeDir, L"adb"), L"adb.exe");
    if (FileExists(bundled)) return bundled;

    wchar_t buf[MAX_PATH]{};
    if (SearchPathW(nullptr, L"adb.exe", nullptr, MAX_PATH, buf, nullptr) > 0) {
        return buf;
    }
    std::wstring localApp = GetKnownEnvDir(L"LOCALAPPDATA");
    if (!localApp.empty()) {
        std::wstring sdkAdb = JoinPath(localApp, L"Android\\Sdk\\platform-tools\\adb.exe");
        if (FileExists(sdkAdb)) return sdkAdb;
    }
    return L"";
}

std::wstring GetDefaultWorkspaceDir() {
    wchar_t docs[MAX_PATH]{};
    if (SUCCEEDED(SHGetFolderPathW(nullptr, CSIDL_MYDOCUMENTS, nullptr, SHGFP_TYPE_CURRENT, docs))) {
        return JoinPath(docs, L"Quest-AR-Shell");
    }
    std::wstring profile = GetKnownEnvDir(L"USERPROFILE");
    return profile.empty() ? L"C:\\Quest-AR-Shell" : JoinPath(profile, L"Documents\\Quest-AR-Shell");
}

void LoadSettings() {
    std::wstring appData = GetKnownEnvDir(L"APPDATA");
    std::wstring localApp = GetKnownEnvDir(L"LOCALAPPDATA");
    if (appData.empty()) appData = ParentDir(g.exePath);
    if (localApp.empty()) localApp = appData;

    std::wstring cfgDir = JoinPath(appData, L"Quest-AR-Shell");
    std::wstring dataBase = JoinPath(localApp, L"Quest-AR-Shell");
    EnsureDirRecursive(cfgDir);
    EnsureDirRecursive(dataBase);

    g.settingsIni = JoinPath(cfgDir, L"settings.ini");
    g.dataDir = JoinPath(dataBase, L"data");
    g.serverLogPath = JoinPath(dataBase, L"server.log");
    EnsureDirRecursive(g.dataDir);

    wchar_t wsBuf[MAX_PATH]{};
    GetPrivateProfileStringW(L"Launcher", L"WorkspaceDir", L"", wsBuf, MAX_PATH, g.settingsIni.c_str());

    std::wstring envWs = GetKnownEnvDir(L"QUEST_WORKSPACE_DIR");
    if (!envWs.empty()) {
        g.workspaceDir = envWs;
    } else if (wsBuf[0] != L'\0') {
        g.workspaceDir = wsBuf;
    } else {
        g.workspaceDir = GetDefaultWorkspaceDir();
    }

    int iniPort = GetPrivateProfileIntW(L"Launcher", L"Port", 8765, g.settingsIni.c_str());
    std::wstring envPort = GetKnownEnvDir(L"QUEST_PORT");
    g.port = !envPort.empty() ? std::max(1024, std::min(65535, _wtoi(envPort.c_str()))) : iniPort;
    g.autoStartServer = GetPrivateProfileIntW(L"Launcher", L"AutoStartServer", 1, g.settingsIni.c_str()) != 0;
}

void SaveSettings() {
    if (g.settingsIni.empty()) return;
    WritePrivateProfileStringW(L"Launcher", L"WorkspaceDir", g.workspaceDir.c_str(), g.settingsIni.c_str());
    WritePrivateProfileStringW(L"Launcher", L"Port", std::to_wstring(g.port).c_str(), g.settingsIni.c_str());
    WritePrivateProfileStringW(L"Launcher", L"AutoStartServer", g.autoStartServer ? L"1" : L"0", g.settingsIni.c_str());
}

bool IsStartupEnabled() {
    HKEY hKey = nullptr;
    if (RegOpenKeyExW(HKEY_CURRENT_USER, L"Software\\Microsoft\\Windows\\CurrentVersion\\Run", 0, KEY_READ, &hKey) != ERROR_SUCCESS) {
        return false;
    }
    DWORD type = 0, size = 0;
    LONG r = RegQueryValueExW(hKey, L"Quest-AR-Shell", nullptr, &type, nullptr, &size);
    RegCloseKey(hKey);
    return r == ERROR_SUCCESS;
}

void SetStartupEnabled(bool enabled) {
    HKEY hKey = nullptr;
    if (RegOpenKeyExW(HKEY_CURRENT_USER, L"Software\\Microsoft\\Windows\\CurrentVersion\\Run", 0, KEY_SET_VALUE, &hKey) != ERROR_SUCCESS) {
        return;
    }
    if (enabled) {
        std::wstring cmd = L"\"" + g.exePath + L"\" --minimized";
        RegSetValueExW(hKey, L"Quest-AR-Shell", 0, REG_SZ, reinterpret_cast<const BYTE*>(cmd.c_str()), static_cast<DWORD>((cmd.size() + 1) * sizeof(wchar_t)));
    } else {
        RegDeleteValueW(hKey, L"Quest-AR-Shell");
    }
    RegCloseKey(hKey);
}

void SetFooter(const std::wstring& msg) {
    {
        std::lock_guard<std::mutex> lk(g.mu);
        g.footerNotice = msg;
    }
    if (g.hwnd) InvalidateRect(g.hwnd, nullptr, FALSE);
}

bool IsOwnedProcessAlive() {
    if (!g.hServerProc) return false;
    return WaitForSingleObject(g.hServerProc, 0) == WAIT_TIMEOUT;
}

void RunAdbReverseAsync(bool silentIfMissing) {
    if (g.adbBusy.exchange(true)) return;
    int port = g.port;
    std::wstring exeDir = ParentDir(g.exePath);
    std::thread([port, exeDir, silentIfMissing]() {
        std::wstring adb = FindAdbExe(exeDir);
        std::wstring notice;
        if (adb.empty()) {
            if (!silentIfMissing) {
                notice = L"adb.exe not found (USB reverse skipped; Wi-Fi discovery works without ADB).";
            }
        } else {
            std::wstring cmd = L"\"" + adb + L"\" reverse tcp:" + std::to_wstring(port) + L" tcp:" + std::to_wstring(port);
            STARTUPINFOW si{};
            si.cb = sizeof(si);
            si.dwFlags = STARTF_USESHOWWINDOW;
            si.wShowWindow = SW_HIDE;
            PROCESS_INFORMATION pi{};
            std::wstring cmdMut = cmd;
            if (CreateProcessW(nullptr, cmdMut.data(), nullptr, nullptr, FALSE, CREATE_NO_WINDOW, nullptr, nullptr, &si, &pi)) {
                WaitForSingleObject(pi.hProcess, 4000);
                DWORD exitCode = 1;
                GetExitCodeProcess(pi.hProcess, &exitCode);
                CloseHandle(pi.hThread);
                CloseHandle(pi.hProcess);
                if (exitCode == 0) {
                    notice = L"USB ADB reverse active on port " + std::to_wstring(port) + L".";
                } else if (!silentIfMissing) {
                    notice = L"No Quest 3 detected via USB-C (Wi-Fi discovery active on LAN).";
                }
            }
        }
        g.adbBusy.store(false);
        if (!notice.empty() && g.hwnd && !g.shuttingDown) {
            auto* heapMsg = new std::wstring(std::move(notice));
            PostMessageW(g.hwnd, WM_APP_ADB_DONE, 0, reinterpret_cast<LPARAM>(heapMsg));
        }
    }).detach();
}

void StopServer() {
    if (g.hServerJob) {
        TerminateJobObject(g.hServerJob, 0);
        CloseHandle(g.hServerJob);
        g.hServerJob = nullptr;
    }
    if (g.hServerProc) {
        CloseHandle(g.hServerProc);
        g.hServerProc = nullptr;
    }
    g.serverOwnedByUs = false;
    SetFooter(L"Server stopped.");
}

bool StartServer() {
    if (IsOwnedProcessAlive()) return true;

    // Avoid duplicate bind if another instance/manual server is already serving the port
    {
        std::string probeResp;
        int probeStatus = 0;
        if (HttpRequest(g.port, L"GET", L"/api/status", "", probeResp, probeStatus) && probeStatus == 200) {
            SetFooter(L"Attached to already-running PC server on port " + std::to_wstring(g.port) + L".");
            return true;
        }
    }

    if (g.controllerRoot.empty()) {
        SetFooter(L"Error: pc-controller\\src\\index.mjs not found next to app.");
        return false;
    }
    if (g.nodeExe.empty()) {
        SetFooter(L"Error: node.exe not found in runtime\\ or system PATH.");
        return false;
    }

    EnsureDirRecursive(g.workspaceDir);
    EnsureDirRecursive(JoinPath(g.workspaceDir, L"apps"));
    EnsureDirRecursive(g.dataDir);

    HANDLE hJob = CreateJobObjectW(nullptr, nullptr);
    if (!hJob) {
        SetFooter(L"Error creating Job Object.");
        return false;
    }
    JOBOBJECT_EXTENDED_LIMIT_INFORMATION jeli{};
    jeli.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
    SetInformationJobObject(hJob, JobObjectExtendedLimitInformation, &jeli, sizeof(jeli));

    SECURITY_ATTRIBUTES sa{};
    sa.nLength = sizeof(sa);
    sa.bInheritHandle = TRUE;
    HANDLE hLog = CreateFileW(g.serverLogPath.c_str(), GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE, &sa, CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);

    HANDLE hNul = CreateFileW(L"NUL", GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE, &sa, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);

    SetEnvironmentVariableW(L"QUEST_WORKSPACE_DIR", g.workspaceDir.c_str());
    SetEnvironmentVariableW(L"QUEST_DATA_DIR", g.dataDir.c_str());
    SetEnvironmentVariableW(L"QUEST_PORT", std::to_wstring(g.port).c_str());

    std::wstring entryScript = JoinPath(JoinPath(g.controllerRoot, L"src"), L"index.mjs");
    std::wstring cmdLine = L"\"" + g.nodeExe + L"\" \"" + entryScript + L"\" --headless --apps=launcher,windows-desktop";

    STARTUPINFOW si{};
    si.cb = sizeof(si);
    si.dwFlags = STARTF_USESHOWWINDOW | STARTF_USESTDHANDLES;
    si.wShowWindow = SW_HIDE;
    si.hStdInput = (hNul != INVALID_HANDLE_VALUE) ? hNul : nullptr;
    si.hStdOutput = (hLog != INVALID_HANDLE_VALUE) ? hLog : nullptr;
    si.hStdError = (hLog != INVALID_HANDLE_VALUE) ? hLog : nullptr;

    PROCESS_INFORMATION pi{};
    BOOL launched = CreateProcessW(
        nullptr,
        cmdLine.data(),
        nullptr,
        nullptr,
        TRUE,
        CREATE_NO_WINDOW | CREATE_SUSPENDED,
        nullptr,
        g.controllerRoot.c_str(),
        &si,
        &pi
    );

    if (hLog != INVALID_HANDLE_VALUE) CloseHandle(hLog);
    if (hNul != INVALID_HANDLE_VALUE) CloseHandle(hNul);

    if (!launched) {
        CloseHandle(hJob);
        SetFooter(L"Failed to start node.exe (err " + std::to_wstring(GetLastError()) + L").");
        return false;
    }

    AssignProcessToJobObject(hJob, pi.hProcess);
    ResumeThread(pi.hThread);
    CloseHandle(pi.hThread);

    g.hServerJob = hJob;
    g.hServerProc = pi.hProcess;
    g.serverOwnedByUs = true;

    RunAdbReverseAsync(true);
    SetFooter(L"Starting PC micro-kernel on port " + std::to_wstring(g.port) + L"...");
    return true;
}

void TriggerPollAsync() {
    if (g.shuttingDown || g.pollBusy.exchange(true)) return;
    int port = g.port;
    bool ownedAlive = IsOwnedProcessAlive();

    std::thread([port, ownedAlive]() {
        auto* snap = new PollSnapshot();
        snap->serverAlive = ownedAlive;

        std::string statusBody;
        int statusCode = 0;
        if (HttpRequest(port, L"GET", L"/api/status", "", statusBody, statusCode) && statusCode == 200) {
            snap->httpReachable = true;
            snap->serverAlive = true;
            snap->questConnected = ExtractTopLevelBool(statusBody, "questConnected", false);

            std::string appsBody;
            int appsCode = 0;
            if (HttpRequest(port, L"GET", L"/api/apps", "", appsBody, appsCode) && appsCode == 200) {
                snap->apps = ParseAppsJson(appsBody);
            }

            std::string netBody;
            int netCode = 0;
            if (HttpRequest(port, L"GET", L"/api/network", "", netBody, netCode) && netCode == 200) {
                snap->lanIp = Utf8ToWide(ExtractFirstArrayString(netBody, "ips"));
            }
        }

        g.pollBusy.store(false);
        if (g.hwnd && !g.shuttingDown) {
            PostMessageW(g.hwnd, WM_APP_POLL_DONE, 0, reinterpret_cast<LPARAM>(snap));
        } else {
            delete snap;
        }
    }).detach();
}

void TriggerApiPostAsync(const std::wstring& path, const std::string& jsonBody, const std::wstring& doneMsg) {
    int port = g.port;
    std::thread([port, path, jsonBody, doneMsg]() {
        std::string resp;
        int code = 0;
        bool ok = HttpRequest(port, L"POST", path, jsonBody, resp, code) && code >= 200 && code < 300;
        std::wstring msg = ok ? doneMsg : (L"Action failed on " + path + L" (HTTP " + std::to_wstring(code) + L")");
        if (g.hwnd && !g.shuttingDown) {
            auto* heapMsg = new std::wstring(std::move(msg));
            PostMessageW(g.hwnd, WM_APP_ACTION, ok ? 1 : 0, reinterpret_cast<LPARAM>(heapMsg));
        }
    }).detach();
}

std::wstring SelectedAppName() {
    int idx = static_cast<int>(SendMessageW(g.listApps, LB_GETCURSEL, 0, 0));
    if (idx < 0) return L"";
    std::lock_guard<std::mutex> lk(g.mu);
    if (idx >= static_cast<int>(g.snapshot.apps.size())) return L"";
    return g.snapshot.apps[idx].name;
}

void CopyAiPromptToClipboard() {
    std::wstring appsFolder = JoinPath(g.workspaceDir, L"apps");
    std::wstring contractPath = JoinPath(g.workspaceDir, L"APP_CONTRACT.md");

    std::wstring prompt =
        L"Build or update a self-contained Mixed Reality app for Quest-AR-Shell inside:\r\n"
        L"  " + appsFolder + L"\\<app-name>\\\r\n\r\n"
        L"First read the contract at:\r\n"
        L"  " + contractPath + L"\r\n\r\n"
        L"Starter template is in:\r\n"
        L"  " + JoinPath(appsFolder, L"_template") + L"\\\r\n\r\n"
        L"Rules:\r\n"
        L"- Keep everything self-contained inside that single app folder (manifest.json, app.mjs, assets/, data/, panel.html).\r\n"
        L"- Never import or modify files in other apps' folders; use sdk.world.* to interact across apps in the room.\r\n"
        L"- After writing the app, ask Quest-AR-Shell to reload it via POST http://127.0.0.1:" +
        std::to_wstring(g.port) + L"/api/apps/<app-name>/start";

    if (OpenClipboard(g.hwnd)) {
        EmptyClipboard();
        size_t bytes = (prompt.size() + 1) * sizeof(wchar_t);
        HGLOBAL hMem = GlobalAlloc(GMEM_MOVEABLE, bytes);
        if (hMem) {
            void* ptr = GlobalLock(hMem);
            if (ptr) {
                memcpy(ptr, prompt.c_str(), bytes);
                GlobalUnlock(hMem);
                SetClipboardData(CF_UNICODETEXT, hMem);
            } else {
                GlobalFree(hMem);
            }
        }
        CloseClipboard();
        SetFooter(L"Copied AI agent instructions + workspace path to clipboard.");
    } else {
        SetFooter(L"Could not open Windows clipboard.");
    }
}

void PickWorkspaceFolder() {
    IFileOpenDialog* pfd = nullptr;
    if (FAILED(CoCreateInstance(CLSID_FileOpenDialog, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&pfd)))) {
        return;
    }
    DWORD opts = 0;
    pfd->GetOptions(&opts);
    pfd->SetOptions(opts | FOS_PICKFOLDERS | FOS_FORCEFILESYSTEM);
    pfd->SetTitle(L"Choose Quest-AR-Shell User Apps Workspace");

    if (SUCCEEDED(pfd->Show(g.hwnd))) {
        IShellItem* psi = nullptr;
        if (SUCCEEDED(pfd->GetResult(&psi))) {
            wchar_t* pszPath = nullptr;
            if (SUCCEEDED(psi->GetDisplayName(SIGDN_FILESYSPATH, &pszPath)) && pszPath) {
                std::wstring chosen = pszPath;
                CoTaskMemFree(pszPath);
                if (chosen != g.workspaceDir) {
                    g.workspaceDir = chosen;
                    SaveSettings();
                    EnsureDirRecursive(JoinPath(g.workspaceDir, L"apps"));
                    if (g.serverOwnedByUs && IsOwnedProcessAlive()) {
                        StopServer();
                        StartServer();
                        SetFooter(L"Workspace updated & server restarted.");
                    } else {
                        SetFooter(L"Workspace saved: " + g.workspaceDir);
                    }
                }
            }
            psi->Release();
        }
    }
    pfd->Release();
}

// Programmatic 32x32 ARGB visor icon (zero external .ico file needed)
HICON CreateVisorIcon() {
    const int w = 32, h = 32;
    BITMAPV5HEADER bi{};
    bi.bV5Size = sizeof(BITMAPV5HEADER);
    bi.bV5Width = w;
    bi.bV5Height = -h;
    bi.bV5Planes = 1;
    bi.bV5BitCount = 32;
    bi.bV5Compression = BI_BITFIELDS;
    bi.bV5RedMask   = 0x00FF0000;
    bi.bV5GreenMask = 0x0000FF00;
    bi.bV5BlueMask  = 0x000000FF;
    bi.bV5AlphaMask = 0xFF000000;

    uint32_t* bits = nullptr;
    HDC hdc = GetDC(nullptr);
    HBITMAP hColor = CreateDIBSection(hdc, reinterpret_cast<BITMAPINFO*>(&bi), DIB_RGB_COLORS, reinterpret_cast<void**>(&bits), nullptr, 0);
    HBITMAP hMask = CreateBitmap(w, h, 1, 1, nullptr);
    ReleaseDC(nullptr, hdc);

    if (bits) {
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                uint32_t px = 0x00000000;
                // Outer rounded pill badge
                if (x >= 2 && x <= 29 && y >= 5 && y <= 26) {
                    bool corner = ((x < 5 || x > 26) && (y < 8 || y > 23));
                    if (!corner) {
                        px = 0xFF1D4ED8; // deep electric blue
                        // Inner dark visor slit
                        if (x >= 6 && x <= 25 && y >= 10 && y <= 21) {
                            px = 0xFF0F172A;
                            // Bright cyan status dot in left lens
                            if ((x - 11) * (x - 11) + (y - 16) * (y - 16) <= 4) {
                                px = 0xFF10B981;
                            }
                            if ((x - 20) * (x - 20) + (y - 16) * (y - 16) <= 4) {
                                px = 0xFF38BDF8;
                            }
                        }
                    }
                }
                bits[y * w + x] = px;
            }
        }
    }

    ICONINFO ii{};
    ii.fIcon = TRUE;
    ii.hbmMask = hMask;
    ii.hbmColor = hColor;
    HICON icon = CreateIconIndirect(&ii);
    if (hColor) DeleteObject(hColor);
    if (hMask) DeleteObject(hMask);
    return icon;
}

void UpdateTrayTooltip() {
    if (!g.trayAdded) return;
    NOTIFYICONDATAW nid{};
    nid.cbSize = sizeof(nid);
    nid.hWnd = g.hwnd;
    nid.uID = 1;
    nid.uFlags = NIF_TIP;

    std::lock_guard<std::mutex> lk(g.mu);
    std::wstring tip;
    if (!g.snapshot.httpReachable) tip = L"Quest-AR-Shell - Server Stopped";
    else if (g.snapshot.questConnected) tip = L"Quest-AR-Shell - Quest 3 Connected";
    else tip = L"Quest-AR-Shell - Waiting for Quest 3";

    wcsncpy_s(nid.szTip, tip.c_str(), _TRUNCATE);
    Shell_NotifyIconW(NIM_MODIFY, &nid);
}

void AddTrayIcon() {
    if (g.trayAdded) return;
    NOTIFYICONDATAW nid{};
    nid.cbSize = sizeof(nid);
    nid.hWnd = g.hwnd;
    nid.uID = 1;
    nid.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP;
    nid.uCallbackMessage = WM_APP_TRAY;
    nid.hIcon = g.trayIcon;
    wcsncpy_s(nid.szTip, L"Quest-AR-Shell", _TRUNCATE);
    if (Shell_NotifyIconW(NIM_ADD, &nid)) {
        g.trayAdded = true;
    }
}

void RemoveTrayIcon() {
    if (!g.trayAdded) return;
    NOTIFYICONDATAW nid{};
    nid.cbSize = sizeof(nid);
    nid.hWnd = g.hwnd;
    nid.uID = 1;
    Shell_NotifyIconW(NIM_DELETE, &nid);
    g.trayAdded = false;
}

void ShowMainWindow() {
    g.hiddenToTray = false;
    ShowWindow(g.hwnd, SW_SHOWNORMAL);
    SetForegroundWindow(g.hwnd);
    SetTimer(g.hwnd, TIMER_POLL_ID, 2000, nullptr);
    TriggerPollAsync();
}

void HideToTray() {
    AddTrayIcon();
    g.hiddenToTray = true;
    ShowWindow(g.hwnd, SW_HIDE);
    SetTimer(g.hwnd, TIMER_POLL_ID, 6000, nullptr); // light 6s tray tooltip check -> ~0% CPU
}

void RefreshAppsListbox() {
    std::wstring prevSel = SelectedAppName();
    std::vector<AppEntry> copy;
    bool reachable = false;
    {
        std::lock_guard<std::mutex> lk(g.mu);
        copy = g.snapshot.apps;
        reachable = g.snapshot.httpReachable;
    }

    SendMessageW(g.listApps, WM_SETREDRAW, FALSE, 0);
    SendMessageW(g.listApps, LB_RESETCONTENT, 0, 0);

    int newSel = -1;
    for (int i = 0; i < static_cast<int>(copy.size()); ++i) {
        const auto& a = copy[i];
        std::wstring line = (a.running ? L"[ON]  " : L"[off] ") + a.title + L"  (" + a.name + L")  " +
            (a.source == L"user" ? L"[User]" : (a.isSystem ? L"[System]" : L"[Built-in]"));
        SendMessageW(g.listApps, LB_ADDSTRING, 0, reinterpret_cast<LPARAM>(line.c_str()));
        if (!prevSel.empty() && a.name == prevSel) newSel = i;
    }
    if (newSel >= 0) {
        SendMessageW(g.listApps, LB_SETCURSEL, static_cast<WPARAM>(newSel), 0);
    } else if (!copy.empty()) {
        SendMessageW(g.listApps, LB_SETCURSEL, 0, 0);
    }
    SendMessageW(g.listApps, WM_SETREDRAW, TRUE, 0);

    bool running = reachable || IsOwnedProcessAlive();
    SetWindowTextW(g.btnToggleServer, running ? L"Stop Server" : L"Start Server");
    InvalidateRect(g.btnToggleServer, nullptr, FALSE);

    BOOL hasSel = reachable && !copy.empty();
    EnableWindow(g.btnAppLaunch, hasSel);
    EnableWindow(g.btnAppReload, hasSel);
    EnableWindow(g.btnAppStop, hasSel);
    EnableWindow(g.btnAppStopAll, reachable ? TRUE : FALSE);
}

void LayoutControls(int clientW, int clientH) {
    const int pad = S(16);
    const int cardW = clientW - pad * 2;
    const int innerX = pad + S(14);
    const int innerW = cardW - S(28);

    // Card 1: Status & Actions (y = 14..134)
    const int btnRowY = S(92);
    const int btnH = S(30);
    const int gap = S(8);
    int w1 = (innerW - gap * 2) / 2;
    int wSmall = (innerW - w1 - gap * 2) / 2;
    MoveWindow(g.btnToggleServer, innerX, btnRowY, w1, btnH, TRUE);
    MoveWindow(g.btnAdbLink, innerX + w1 + gap, btnRowY, wSmall, btnH, TRUE);
    MoveWindow(g.btnOpenLog, innerX + w1 + gap + wSmall + gap, btnRowY, innerW - w1 - gap * 2 - wSmall, btnH, TRUE);

    // Card 2: Headset Apps (y = 146..356)
    MoveWindow(g.listApps, innerX, S(178), innerW, S(128), TRUE);
    const int appBtnY = S(314);
    int bw = (innerW - gap * 3) / 4;
    MoveWindow(g.btnAppLaunch, innerX, appBtnY, bw, S(28), TRUE);
    MoveWindow(g.btnAppReload, innerX + (bw + gap), appBtnY, bw, S(28), TRUE);
    MoveWindow(g.btnAppStop, innerX + (bw + gap) * 2, appBtnY, bw, S(28), TRUE);
    MoveWindow(g.btnAppStopAll, innerX + (bw + gap) * 3, appBtnY, innerW - (bw + gap) * 3, S(28), TRUE);

    // Card 3: AI Workspace (y = 368..474)
    const int wsBtnY = S(432);
    int wbw = (innerW - gap * 2) / 3;
    MoveWindow(g.btnOpenAppsDir, innerX, wsBtnY, wbw, S(30), TRUE);
    MoveWindow(g.btnChangeWs, innerX + wbw + gap, wsBtnY, wbw, S(30), TRUE);
    MoveWindow(g.btnCopyPrompt, innerX + (wbw + gap) * 2, wsBtnY, innerW - (wbw + gap) * 2, S(30), TRUE);

    // Bottom bar
    const int footY = clientH - S(58);
    MoveWindow(g.chkAutoStart, pad, footY + S(4), S(200), S(24), TRUE);
    MoveWindow(g.btnMinTray, clientW - pad - S(145), footY, S(145), S(28), TRUE);
}

void DrawRoundedCard(HDC hdc, int x, int y, int w, int h, COLORREF fill, COLORREF border) {
    HBRUSH br = CreateSolidBrush(fill);
    HPEN pen = CreatePen(PS_SOLID, 1, border);
    HGDIOBJ oldB = SelectObject(hdc, br);
    HGDIOBJ oldP = SelectObject(hdc, pen);
    RoundRect(hdc, x, y, x + w, y + h, S(10), S(10));
    SelectObject(hdc, oldB);
    SelectObject(hdc, oldP);
    DeleteObject(br);
    DeleteObject(pen);
}

void DrawOwnerButton(const DRAWITEMSTRUCT* dis) {
    RECT rc = dis->rcItem;
    bool disabled = (dis->itemState & ODS_DISABLED) != 0;
    bool pressed = (dis->itemState & ODS_SELECTED) != 0;
    int id = static_cast<int>(dis->CtlID);

    COLORREF bg = CLR_BTN;
    if (id == ID_BTN_TOGGLE_SERVER) {
        bool running = false;
        {
            std::lock_guard<std::mutex> lk(g.mu);
            running = g.snapshot.httpReachable || IsOwnedProcessAlive();
        }
        bg = running ? CLR_RED : CLR_ACCENT;
    } else if (id == ID_BTN_COPY_PROMPT) {
        bg = CLR_ACCENT;
    }

    if (disabled) bg = RGB(30, 35, 46);
    else if (pressed) bg = RGB(
        std::min<int>(255, GetRValue(bg) + 18),
        std::min<int>(255, GetGValue(bg) + 18),
        std::min<int>(255, GetBValue(bg) + 18)
    );

    HBRUSH fillBg = CreateSolidBrush(CLR_CARD);
    FillRect(dis->hDC, &rc, fillBg);
    DeleteObject(fillBg);

    HBRUSH br = CreateSolidBrush(bg);
    HPEN pen = CreatePen(PS_SOLID, 1, (id == ID_BTN_COPY_PROMPT || id == ID_BTN_TOGGLE_SERVER) ? bg : CLR_BORDER);
    HGDIOBJ ob = SelectObject(dis->hDC, br);
    HGDIOBJ op = SelectObject(dis->hDC, pen);
    RoundRect(dis->hDC, rc.left, rc.top, rc.right, rc.bottom, S(7), S(7));
    SelectObject(dis->hDC, ob);
    SelectObject(dis->hDC, op);
    DeleteObject(br);
    DeleteObject(pen);

    wchar_t text[128]{};
    GetWindowTextW(dis->hwndItem, text, 128);
    SetBkMode(dis->hDC, TRANSPARENT);
    SetTextColor(dis->hDC, disabled ? CLR_MUTED : CLR_TEXT);
    HGDIOBJ of = SelectObject(dis->hDC, g.fontBold);
    DrawTextW(dis->hDC, text, -1, &rc, DT_CENTER | DT_VCENTER | DT_SINGLELINE);
    SelectObject(dis->hDC, of);
}

void PaintWindow(HWND hwnd) {
    PAINTSTRUCT ps{};
    HDC hdc = BeginPaint(hwnd, &ps);

    RECT rc{};
    GetClientRect(hwnd, &rc);
    int w = rc.right - rc.left;
    int h = rc.bottom - rc.top;

    // Double-buffered paint for zero flicker
    HDC memDc = CreateCompatibleDC(hdc);
    HBITMAP memBmp = CreateCompatibleBitmap(hdc, w, h);
    HGDIOBJ oldBmp = SelectObject(memDc, memBmp);

    FillRect(memDc, &rc, g.brBg);

    const int pad = S(16);
    const int cardW = w - pad * 2;
    const int innerX = pad + S(14);

    // Cards
    DrawRoundedCard(memDc, pad, S(14), cardW, S(120), CLR_CARD, CLR_BORDER);
    DrawRoundedCard(memDc, pad, S(146), cardW, S(210), CLR_CARD, CLR_BORDER);
    DrawRoundedCard(memDc, pad, S(368), cardW, S(106), CLR_CARD, CLR_BORDER);

    PollSnapshot snap;
    std::wstring notice;
    {
        std::lock_guard<std::mutex> lk(g.mu);
        snap = g.snapshot;
        notice = g.footerNotice;
    }

    SetBkMode(memDc, TRANSPARENT);

    // Status Indicator Dot + Headline
    COLORREF dotClr = !snap.httpReachable ? (snap.serverAlive ? CLR_AMBER : CLR_RED)
                    : (snap.questConnected ? CLR_GREEN : CLR_AMBER);
    HBRUSH brDot = CreateSolidBrush(dotClr);
    HPEN penDot = CreatePen(PS_SOLID, 1, dotClr);
    HGDIOBJ ob = SelectObject(memDc, brDot);
    HGDIOBJ op = SelectObject(memDc, penDot);
    Ellipse(memDc, innerX, S(31), innerX + S(12), S(43));
    SelectObject(memDc, ob);
    SelectObject(memDc, op);
    DeleteObject(brDot);
    DeleteObject(penDot);

    std::wstring headline =
        !snap.httpReachable ? (snap.serverAlive ? L"Starting Micro-Kernel..." : L"Server Stopped")
      : (snap.questConnected ? L"Quest 3 Connected" : L"Server Ready — Waiting for Quest 3");

    HGDIOBJ oldFont = SelectObject(memDc, g.fontTitle);
    SetTextColor(memDc, CLR_TEXT);
    RECT rTitle{ innerX + S(20), S(24), pad + cardW - S(14), S(48) };
    DrawTextW(memDc, headline.c_str(), -1, &rTitle, DT_LEFT | DT_VCENTER | DT_SINGLELINE);

    std::wstring subStatus = L"Port " + std::to_wstring(g.port) + L"  •  USB: localhost:" + std::to_wstring(g.port);
    if (!snap.lanIp.empty()) {
        subStatus += L"  •  Wi-Fi: " + snap.lanIp + L":" + std::to_wstring(g.port);
    }
    SelectObject(memDc, g.fontUi);
    SetTextColor(memDc, CLR_MUTED);
    RECT rSub{ innerX, S(54), pad + cardW - S(14), S(78) };
    DrawTextW(memDc, subStatus.c_str(), -1, &rSub, DT_LEFT | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS);

    // Section 2 Header
    SelectObject(memDc, g.fontBold);
    SetTextColor(memDc, CLR_TEXT);
    RECT rAppsHdr{ innerX, S(154), pad + cardW - S(14), S(176) };
    DrawTextW(memDc, L"Headset Apps (Shared Room)", -1, &rAppsHdr, DT_LEFT | DT_VCENTER | DT_SINGLELINE);

    // Section 3 Header + Workspace Path
    RECT rWsHdr{ innerX, S(376), pad + cardW - S(14), S(398) };
    DrawTextW(memDc, L"AI Apps Workspace (Self-Contained)", -1, &rWsHdr, DT_LEFT | DT_VCENTER | DT_SINGLELINE);

    SelectObject(memDc, g.fontMono);
    SetTextColor(memDc, CLR_MUTED);
    std::wstring shownWs = JoinPath(g.workspaceDir, L"apps");
    RECT rWsPath{ innerX, S(400), pad + cardW - S(14), S(422) };
    DrawTextW(memDc, shownWs.c_str(), -1, &rWsPath, DT_LEFT | DT_VCENTER | DT_SINGLELINE | DT_PATH_ELLIPSIS);

    // Footer Status Notice
    SelectObject(memDc, g.fontUi);
    SetTextColor(memDc, CLR_MUTED);
    RECT rFoot{ pad, h - S(26), w - pad, h - S(6) };
    DrawTextW(memDc, notice.c_str(), -1, &rFoot, DT_LEFT | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS);

    SelectObject(memDc, oldFont);

    BitBlt(hdc, 0, 0, w, h, memDc, 0, 0, SRCCOPY);
    SelectObject(memDc, oldBmp);
    DeleteObject(memBmp);
    DeleteDC(memDc);
    EndPaint(hwnd, &ps);
}

void ShowTrayMenu(HWND hwnd) {
    HMENU menu = CreatePopupMenu();
    if (!menu) return;

    bool running = IsOwnedProcessAlive();
    {
        std::lock_guard<std::mutex> lk(g.mu);
        running = running || g.snapshot.httpReachable;
    }

    AppendMenuW(menu, MF_STRING, ID_TRAY_SHOW, L"Open Quest-AR-Shell");
    AppendMenuW(menu, MF_SEPARATOR, 0, nullptr);
    AppendMenuW(menu, MF_STRING, ID_TRAY_TOGGLE_SERVER, running ? L"Stop Server" : L"Start Server");
    AppendMenuW(menu, MF_STRING, ID_TRAY_OPEN_APPS, L"Open Apps Folder");
    AppendMenuW(menu, MF_STRING, ID_TRAY_COPY_PROMPT, L"Copy AI Prompt");
    AppendMenuW(menu, MF_SEPARATOR, 0, nullptr);
    AppendMenuW(menu, MF_STRING, ID_TRAY_EXIT, L"Exit Quest-AR-Shell");

    SetMenuDefaultItem(menu, ID_TRAY_SHOW, FALSE);
    POINT pt{};
    GetCursorPos(&pt);
    SetForegroundWindow(hwnd);
    TrackPopupMenu(menu, TPM_RIGHTBUTTON | TPM_BOTTOMALIGN | TPM_LEFTALIGN, pt.x, pt.y, 0, hwnd, nullptr);
    DestroyMenu(menu);
}

void HandleCommand(HWND hwnd, WPARAM wParam) {
    int id = LOWORD(wParam);
    switch (id) {
        case ID_BTN_TOGGLE_SERVER:
        case ID_TRAY_TOGGLE_SERVER: {
            bool alive = IsOwnedProcessAlive();
            if (alive) {
                StopServer();
                TriggerPollAsync();
            } else {
                StartServer();
                TriggerPollAsync();
            }
            break;
        }
        case ID_BTN_ADB_LINK:
            RunAdbReverseAsync(false);
            break;
        case ID_BTN_OPEN_LOG:
            if (FileExists(g.serverLogPath)) {
                ShellExecuteW(hwnd, L"open", g.serverLogPath.c_str(), nullptr, nullptr, SW_SHOWNORMAL);
            } else {
                SetFooter(L"No server.log yet — start the server first.");
            }
            break;
        case ID_BTN_APP_LAUNCH: {
            std::wstring name = SelectedAppName();
            if (!name.empty()) {
                TriggerApiPostAsync(L"/api/apps/" + name + L"/start", "{}", L"Launched \"" + name + L"\".");
            }
            break;
        }
        case ID_BTN_APP_RELOAD: {
            std::wstring name = SelectedAppName();
            if (!name.empty()) {
                TriggerApiPostAsync(L"/api/apps/" + name + L"/reload", "{}", L"Reloaded \"" + name + L"\".");
            }
            break;
        }
        case ID_BTN_APP_STOP: {
            std::wstring name = SelectedAppName();
            if (!name.empty()) {
                TriggerApiPostAsync(L"/api/apps/" + name + L"/stop", "{}", L"Stopped \"" + name + L"\".");
            }
            break;
        }
        case ID_BTN_APP_STOP_ALL:
            TriggerApiPostAsync(L"/api/apps/stop", "{}", L"Stopped all running headset apps.");
            break;
        case ID_BTN_OPEN_APPS_DIR:
        case ID_TRAY_OPEN_APPS: {
            std::wstring appsDir = JoinPath(g.workspaceDir, L"apps");
            EnsureDirRecursive(appsDir);
            ShellExecuteW(hwnd, L"open", appsDir.c_str(), nullptr, nullptr, SW_SHOWNORMAL);
            break;
        }
        case ID_BTN_CHANGE_WS:
            PickWorkspaceFolder();
            TriggerPollAsync();
            break;
        case ID_BTN_COPY_PROMPT:
        case ID_TRAY_COPY_PROMPT:
            CopyAiPromptToClipboard();
            break;
        case ID_CHK_AUTOSTART: {
            BOOL checked = SendMessageW(g.chkAutoStart, BM_GETCHECK, 0, 0) == BST_CHECKED;
            SetStartupEnabled(checked == TRUE);
            SetFooter(checked ? L"Enabled launch on Windows sign-in." : L"Disabled launch on Windows sign-in.");
            break;
        }
        case ID_BTN_MINIMIZE_TRAY:
            HideToTray();
            break;
        case ID_TRAY_SHOW:
            ShowMainWindow();
            break;
        case ID_TRAY_EXIT:
            g.shuttingDown = true;
            DestroyWindow(hwnd);
            break;
        default:
            break;
    }
}

LRESULT CALLBACK WndProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    if (WM_SHOW_EXISTING != 0 && msg == WM_SHOW_EXISTING) {
        ShowMainWindow();
        return 0;
    }

    switch (msg) {
        case WM_CREATE: {
            g.hwnd = hwnd;
            BOOL dark = TRUE;
            DwmSetWindowAttribute(hwnd, 20 /*DWMWA_USE_IMMERSIVE_DARK_MODE*/, &dark, sizeof(dark));

            g.brBg = CreateSolidBrush(CLR_BG);
            g.brCard = CreateSolidBrush(CLR_CARD);
            g.brCardAlt = CreateSolidBrush(CLR_CARD_ALT);

            g.fontTitle = CreateFontW(-S(17), 0, 0, 0, FW_SEMIBOLD, FALSE, FALSE, FALSE, DEFAULT_CHARSET, 0, 0, CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Segoe UI");
            g.fontBold  = CreateFontW(-S(13), 0, 0, 0, FW_SEMIBOLD, FALSE, FALSE, FALSE, DEFAULT_CHARSET, 0, 0, CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Segoe UI");
            g.fontUi    = CreateFontW(-S(12), 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE, DEFAULT_CHARSET, 0, 0, CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Segoe UI");
            g.fontMono  = CreateFontW(-S(12), 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE, DEFAULT_CHARSET, 0, 0, CLEARTYPE_QUALITY, FIXED_PITCH, L"Consolas");

            HINSTANCE hInst = GetModuleHandleW(nullptr);
            auto mkBtn = [&](int id, const wchar_t* label) {
                HWND b = CreateWindowExW(0, L"BUTTON", label, WS_CHILD | WS_VISIBLE | BS_OWNERDRAW, 0, 0, 10, 10, hwnd, reinterpret_cast<HMENU>(static_cast<INT_PTR>(id)), hInst, nullptr);
                SendMessageW(b, WM_SETFONT, reinterpret_cast<WPARAM>(g.fontBold), TRUE);
                return b;
            };

            g.btnToggleServer = mkBtn(ID_BTN_TOGGLE_SERVER, L"Start Server");
            g.btnAdbLink      = mkBtn(ID_BTN_ADB_LINK, L"USB Link");
            g.btnOpenLog      = mkBtn(ID_BTN_OPEN_LOG, L"Server Log");

            g.listApps = CreateWindowExW(
                0, L"LISTBOX", L"",
                WS_CHILD | WS_VISIBLE | WS_VSCROLL | LBS_NOINTEGRALHEIGHT | LBS_NOTIFY | WS_BORDER,
                0, 0, 10, 10, hwnd, reinterpret_cast<HMENU>(static_cast<INT_PTR>(ID_LIST_APPS)), hInst, nullptr
            );
            SendMessageW(g.listApps, WM_SETFONT, reinterpret_cast<WPARAM>(g.fontUi), TRUE);

            g.btnAppLaunch   = mkBtn(ID_BTN_APP_LAUNCH, L"Launch");
            g.btnAppReload   = mkBtn(ID_BTN_APP_RELOAD, L"Reload");
            g.btnAppStop     = mkBtn(ID_BTN_APP_STOP, L"Stop");
            g.btnAppStopAll  = mkBtn(ID_BTN_APP_STOP_ALL, L"Stop All");

            g.btnOpenAppsDir = mkBtn(ID_BTN_OPEN_APPS_DIR, L"Open Apps Folder");
            g.btnChangeWs    = mkBtn(ID_BTN_CHANGE_WS, L"Change Folder");
            g.btnCopyPrompt  = mkBtn(ID_BTN_COPY_PROMPT, L"Copy AI Prompt");

            g.chkAutoStart = CreateWindowExW(0, L"BUTTON", L"Start with Windows", WS_CHILD | WS_VISIBLE | BS_AUTOCHECKBOX, 0, 0, 10, 10, hwnd, reinterpret_cast<HMENU>(static_cast<INT_PTR>(ID_CHK_AUTOSTART)), hInst, nullptr);
            SendMessageW(g.chkAutoStart, WM_SETFONT, reinterpret_cast<WPARAM>(g.fontUi), TRUE);
            SendMessageW(g.chkAutoStart, BM_SETCHECK, IsStartupEnabled() ? BST_CHECKED : BST_UNCHECKED, 0);

            g.btnMinTray = mkBtn(ID_BTN_MINIMIZE_TRAY, L"Minimize to Tray");

            RECT rc{};
            GetClientRect(hwnd, &rc);
            LayoutControls(rc.right - rc.left, rc.bottom - rc.top);

            AddTrayIcon();
            if (g.autoStartServer) {
                StartServer();
            }
            SetTimer(hwnd, TIMER_POLL_ID, g.startMinimized ? 6000 : 2000, nullptr);
            TriggerPollAsync();
            return 0;
        }
        case WM_SIZE:
            LayoutControls(LOWORD(lParam), HIWORD(lParam));
            return 0;
        case WM_DRAWITEM:
            DrawOwnerButton(reinterpret_cast<const DRAWITEMSTRUCT*>(lParam));
            return TRUE;
        case WM_CTLCOLORLISTBOX: {
            HDC dc = reinterpret_cast<HDC>(wParam);
            SetTextColor(dc, CLR_TEXT);
            SetBkColor(dc, CLR_CARD_ALT);
            return reinterpret_cast<LRESULT>(g.brCardAlt);
        }
        case WM_CTLCOLORSTATIC:
        case WM_CTLCOLORBTN: {
            HDC dc = reinterpret_cast<HDC>(wParam);
            SetTextColor(dc, CLR_TEXT);
            SetBkColor(dc, CLR_BG);
            return reinterpret_cast<LRESULT>(g.brBg);
        }
        case WM_PAINT:
            PaintWindow(hwnd);
            return 0;
        case WM_ERASEBKGND:
            return 1;
        case WM_TIMER:
            if (wParam == TIMER_POLL_ID) TriggerPollAsync();
            return 0;
        case WM_APP_POLL_DONE: {
            auto* snap = reinterpret_cast<PollSnapshot*>(lParam);
            if (snap) {
                {
                    std::lock_guard<std::mutex> lk(g.mu);
                    g.snapshot = std::move(*snap);
                }
                delete snap;
                RefreshAppsListbox();
                UpdateTrayTooltip();
                InvalidateRect(hwnd, nullptr, FALSE);
            }
            return 0;
        }
        case WM_APP_ACTION:
        case WM_APP_ADB_DONE: {
            auto* s = reinterpret_cast<std::wstring*>(lParam);
            if (s) {
                SetFooter(*s);
                delete s;
            }
            TriggerPollAsync();
            return 0;
        }
        case WM_APP_TRAY:
            if (lParam == WM_LBUTTONUP || lParam == WM_LBUTTONDBLCLK) {
                ShowMainWindow();
            } else if (lParam == WM_RBUTTONUP) {
                ShowTrayMenu(hwnd);
            }
            return 0;
        case WM_COMMAND:
            HandleCommand(hwnd, wParam);
            return 0;
        case WM_CLOSE:
            if (!g.shuttingDown) {
                HideToTray();
                SetFooter(L"Running in system tray. Right-click tray icon to Exit.");
                return 0;
            }
            DestroyWindow(hwnd);
            return 0;
        case WM_DESTROY:
            g.shuttingDown = true;
            KillTimer(hwnd, TIMER_POLL_ID);
            RemoveTrayIcon();
            StopServer();
            PostQuitMessage(0);
            return 0;
        default:
            return DefWindowProcW(hwnd, msg, wParam, lParam);
    }
}

} // namespace

int WINAPI wWinMain(HINSTANCE hInstance, HINSTANCE, PWSTR cmdLine, int) {
    SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED | COINIT_DISABLE_OLE1DDE);
    INITCOMMONCONTROLSEX icc{ sizeof(icc), ICC_STANDARD_CLASSES };
    InitCommonControlsEx(&icc);

    WM_SHOW_EXISTING = RegisterWindowMessageW(L"Quest-AR-Shell_ShowExistingWindow");
    HANDLE hSingleMutex = CreateMutexW(nullptr, TRUE, L"Local\\Quest-AR-Shell_Launcher_Mutex");
    if (hSingleMutex && GetLastError() == ERROR_ALREADY_EXISTS) {
        HWND existing = FindWindowW(L"QuestARShellLauncherWnd", nullptr);
        if (existing) PostMessageW(existing, WM_SHOW_EXISTING, 0, 0);
        CloseHandle(hSingleMutex);
        CoUninitialize();
        return 0;
    }

    std::wstring argsStr = cmdLine ? cmdLine : L"";
    g.startMinimized = (argsStr.find(L"--minimized") != std::wstring::npos);

    g.exePath = GetExePath();
    std::wstring exeDir = ParentDir(g.exePath);
    g.controllerRoot = FindControllerRoot(exeDir);
    g.nodeExe = FindNodeExe(exeDir);
    LoadSettings();
    g.trayIcon = CreateVisorIcon();

    WNDCLASSEXW wc{};
    wc.cbSize = sizeof(wc);
    wc.style = CS_HREDRAW | CS_VREDRAW;
    wc.lpfnWndProc = WndProc;
    wc.hInstance = hInstance;
    wc.hCursor = LoadCursorW(nullptr, IDC_ARROW);
    wc.hIcon = g.trayIcon;
    wc.hIconSm = g.trayIcon;
    wc.lpszClassName = L"QuestARShellLauncherWnd";
    RegisterClassExW(&wc);

    UINT sysDpi = GetDpiForSystem();
    int winW = MulDiv(460, static_cast<int>(sysDpi), 96);
    int winH = MulDiv(575, static_cast<int>(sysDpi), 96);
    RECT adj{ 0, 0, winW, winH };
    AdjustWindowRectExForDpi(&adj, WS_OVERLAPPED | WS_CAPTION | WS_SYSMENU | WS_MINIMIZEBOX, FALSE, 0, sysDpi);

    HWND hwnd = CreateWindowExW(
        0,
        wc.lpszClassName,
        L"Quest-AR-Shell",
        WS_OVERLAPPED | WS_CAPTION | WS_SYSMENU | WS_MINIMIZEBOX,
        CW_USEDEFAULT, CW_USEDEFAULT,
        adj.right - adj.left, adj.bottom - adj.top,
        nullptr, nullptr, hInstance, nullptr
    );

    if (!hwnd) {
        if (hSingleMutex) CloseHandle(hSingleMutex);
        CoUninitialize();
        return 1;
    }

    if (g.startMinimized) {
        HideToTray();
    } else {
        ShowWindow(hwnd, SW_SHOW);
        UpdateWindow(hwnd);
    }

    MSG msg{};
    while (GetMessageW(&msg, nullptr, 0, 0) > 0) {
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }

    if (g.fontTitle) DeleteObject(g.fontTitle);
    if (g.fontBold)  DeleteObject(g.fontBold);
    if (g.fontUi)    DeleteObject(g.fontUi);
    if (g.fontMono)  DeleteObject(g.fontMono);
    if (g.brBg)      DeleteObject(g.brBg);
    if (g.brCard)    DeleteObject(g.brCard);
    if (g.brCardAlt) DeleteObject(g.brCardAlt);
    if (g.trayIcon)  DestroyIcon(g.trayIcon);
    if (hSingleMutex) CloseHandle(hSingleMutex);
    CoUninitialize();
    return 0;
}
