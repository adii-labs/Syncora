#pragma once
// Syncora v2.0 (C++17) — Cross-Platform OS Abstraction Layer
// Windows: WinSock2, SendInput, Clipboard, GDI+ JPEG Screen Capture, Shared Memory Virtual Cam,
//          waveOut Virtual Mic (VB-Cable) + Speaker Monitor, System Tray, Startup Registry, Explorer Shortcut.
// Linux/macOS: POSIX Sockets, ~/.config/autostart or LaunchAgents, clean headless/cross-platform hooks.

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <functional>
#include <map>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#ifdef _WIN32
  #ifndef WIN32_LEAN_AND_MEAN
    #define WIN32_LEAN_AND_MEAN
  #endif
  #ifndef NOMINMAX
    #define NOMINMAX
  #endif
  #include <winsock2.h>
  #include <ws2tcpip.h>
  #include <windows.h>
  #include <shellapi.h>
  #include <mmsystem.h>
  #include <objidl.h>
  #include <gdiplus.h>
  #pragma comment(lib, "ws2_32.lib")
  #pragma comment(lib, "user32.lib")
  #pragma comment(lib, "gdi32.lib")
  #pragma comment(lib, "gdiplus.lib")
  #pragma comment(lib, "shell32.lib")
  #pragma comment(lib, "advapi32.lib")
  #pragma comment(lib, "ole32.lib")
  #pragma comment(lib, "winmm.lib")
  using sock_t = SOCKET;
  constexpr sock_t INVALID_SOCK = INVALID_SOCKET;
  inline void sock_close(sock_t s) { if (s != INVALID_SOCKET) closesocket(s); }
#else
  #include <arpa/inet.h>
  #include <netdb.h>
  #include <netinet/in.h>
  #include <netinet/tcp.h>
  #include <sys/socket.h>
  #include <sys/types.h>
  #include <unistd.h>
  using sock_t = int;
  constexpr sock_t INVALID_SOCK = -1;
  inline void sock_close(sock_t s) { if (s >= 0) ::close(s); }
#endif

namespace syncora {

inline void net_init() {
#ifdef _WIN32
    WSADATA wsa{};
    WSAStartup(MAKEWORD(2, 2), &wsa);
    SetProcessDPIAware();
#endif
}

inline void sock_set_timeout(sock_t s, int ms) {
#ifdef _WIN32
    DWORD tv = static_cast<DWORD>(ms);
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char*>(&tv), sizeof(tv));
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, reinterpret_cast<const char*>(&tv), sizeof(tv));
#else
    struct timeval tv;
    tv.tv_sec = ms / 1000;
    tv.tv_usec = (ms % 1000) * 1000;
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
#endif
}

inline void sock_set_nodelay(sock_t s) {
    int flag = 1;
    setsockopt(s, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char*>(&flag), sizeof(flag));
}

inline bool send_all(sock_t s, const void* data, size_t len) {
    const char* p = static_cast<const char*>(data);
    size_t sent = 0;
    while (sent < len) {
        int n = static_cast<int>(::send(s, p + sent, static_cast<int>(std::min<size_t>(len - sent, 65536)), 0));
        if (n <= 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

inline bool recv_exact(sock_t s, void* buf, size_t len) {
    char* p = static_cast<char*>(buf);
    size_t got = 0;
    while (got < len) {
        int n = static_cast<int>(::recv(s, p + got, static_cast<int>(std::min<size_t>(len - got, 65536)), 0));
        if (n <= 0) return false;
        got += static_cast<size_t>(n);
    }
    return true;
}

inline std::string get_hostname() {
#ifdef _WIN32
    char buf[256] = {};
    DWORD sz = sizeof(buf) - 1;
    if (GetComputerNameExA(ComputerNameDnsHostname, buf, &sz) && buf[0]) return std::string(buf);
    sz = sizeof(buf) - 1;
    if (GetComputerNameA(buf, &sz) && buf[0]) return std::string(buf);
#endif
    char hbuf[256] = {};
    if (gethostname(hbuf, sizeof(hbuf) - 1) == 0 && hbuf[0]) return std::string(hbuf);
    return "Syncora-PC";
}

inline std::string get_lan_ip() {
    sock_t s = socket(AF_INET, SOCK_DGRAM, 0);
    if (s != INVALID_SOCK) {
        sockaddr_in dst{};
        dst.sin_family = AF_INET;
        dst.sin_port = htons(80);
        inet_pton(AF_INET, "8.8.8.8", &dst.sin_addr);
        if (connect(s, reinterpret_cast<sockaddr*>(&dst), sizeof(dst)) == 0) {
            sockaddr_in local{};
            socklen_t len = sizeof(local);
            if (getsockname(s, reinterpret_cast<sockaddr*>(&local), &len) == 0) {
                char ip[INET_ADDRSTRLEN] = {};
                inet_ntop(AF_INET, &local.sin_addr, ip, sizeof(ip));
                sock_close(s);
                std::string res(ip);
                if (!res.empty() && res.rfind("127.", 0) != 0) return res;
            }
        }
        sock_close(s);
    }
    return "127.0.0.1";
}

inline std::filesystem::path get_exe_dir() {
#ifdef _WIN32
    wchar_t buf[MAX_PATH] = {};
    GetModuleFileNameW(nullptr, buf, MAX_PATH);
    return std::filesystem::path(buf).parent_path();
#else
    char buf[4096] = {};
    ssize_t n = readlink("/proc/self/exe", buf, sizeof(buf) - 1);
    if (n > 0) return std::filesystem::path(std::string(buf, n)).parent_path();
    return std::filesystem::current_path();
#endif
}

inline std::filesystem::path get_config_dir() {
#ifdef _WIN32
    const char* appdata = std::getenv("APPDATA");
    std::filesystem::path base = appdata ? std::filesystem::path(appdata) : get_exe_dir();
    auto dir = base / "Syncora";
#else
    const char* home = std::getenv("HOME");
    std::filesystem::path base = home ? std::filesystem::path(home) / ".config" : std::filesystem::temp_directory_path();
    auto dir = base / "syncora";
#endif
    std::error_code ec;
    std::filesystem::create_directories(dir, ec);
    return dir;
}

inline void open_browser_url(const std::string& url) {
#ifdef _WIN32
    // Launch as a standalone frameless Desktop App window (no tabs / no URL bar!)
    const char* browsers[] = {
        "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe",
        "C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe",
        "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe",
        "C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe"
    };
    std::string args = "--app=" + url + " --window-size=1180,780 --disable-extensions";
    for (const char* b : browsers) {
        if (GetFileAttributesA(b) != INVALID_FILE_ATTRIBUTES) {
            ShellExecuteA(nullptr, "open", b, args.c_str(), nullptr, SW_SHOWNORMAL);
            return;
        }
    }
    ShellExecuteA(nullptr, "open", url.c_str(), nullptr, nullptr, SW_SHOWNORMAL);
#elif defined(__APPLE__)
    std::string cmd = "open \"" + url + "\" >/dev/null 2>&1 &";
    std::system(cmd.c_str());
#else
    (void)url;
#endif
}

// ---------------- Cross-Platform Auto-Start on PC Boot ----------------
inline bool is_startup_enabled() {
#ifdef _WIN32
    HKEY hKey = nullptr;
    if (RegOpenKeyExW(HKEY_CURRENT_USER, L"Software\\Microsoft\\Windows\\CurrentVersion\\Run", 0, KEY_READ, &hKey) != ERROR_SUCCESS)
        return false;
    DWORD type = 0, cb = 0;
    LONG rc = RegQueryValueExW(hKey, L"Syncora", nullptr, &type, nullptr, &cb);
    RegCloseKey(hKey);
    return rc == ERROR_SUCCESS && cb > 0;
#elif defined(__APPLE__)
    const char* home = std::getenv("HOME");
    if (!home) return false;
    return std::filesystem::exists(std::filesystem::path(home) / "Library/LaunchAgents/com.syncora.agent.plist");
#else
    const char* home = std::getenv("HOME");
    if (!home) return false;
    return std::filesystem::exists(std::filesystem::path(home) / ".config/autostart/syncora.desktop");
#endif
}

inline bool set_startup_enabled(bool enable) {
#ifdef _WIN32
    HKEY hKey = nullptr;
    if (RegOpenKeyExW(HKEY_CURRENT_USER, L"Software\\Microsoft\\Windows\\CurrentVersion\\Run", 0, KEY_SET_VALUE, &hKey) != ERROR_SUCCESS)
        return false;
    LONG rc = ERROR_SUCCESS;
    if (enable) {
        wchar_t exe[MAX_PATH] = {};
        GetModuleFileNameW(nullptr, exe, MAX_PATH);
        std::wstring cmd = std::wstring(L"\"") + exe + L"\" --no-browser";
        rc = RegSetValueExW(hKey, L"Syncora", 0, REG_SZ,
                            reinterpret_cast<const BYTE*>(cmd.c_str()),
                            static_cast<DWORD>((cmd.size() + 1) * sizeof(wchar_t)));
    } else {
        rc = RegDeleteValueW(hKey, L"Syncora");
        if (rc == ERROR_FILE_NOT_FOUND) rc = ERROR_SUCCESS;
    }
    RegCloseKey(hKey);
    return rc == ERROR_SUCCESS;
#elif defined(__APPLE__)
    const char* home = std::getenv("HOME");
    if (!home) return false;
    auto p = std::filesystem::path(home) / "Library/LaunchAgents/com.syncora.agent.plist";
    std::error_code ec;
    if (enable) {
        std::filesystem::create_directories(p.parent_path(), ec);
        std::ofstream f(p);
        f << "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
             "<plist version=\"1.0\"><dict><key>Label</key><string>com.syncora.agent</string>"
             "<key>ProgramArguments</key><array><string>" << (get_exe_dir() / "Syncora").string()
          << "</string><string>--no-browser</string></array><key>RunAtLoad</key><true/></dict></plist>\n";
        return f.good();
    }
    std::filesystem::remove(p, ec);
    return true;
#else
    const char* home = std::getenv("HOME");
    if (!home) return false;
    auto p = std::filesystem::path(home) / ".config/autostart/syncora.desktop";
    std::error_code ec;
    if (enable) {
        std::filesystem::create_directories(p.parent_path(), ec);
        std::ofstream f(p);
        f << "[Desktop Entry]\nType=Application\nName=Syncora\nExec="
          << (get_exe_dir() / "Syncora").string() << " --no-browser\nX-GNOME-Autostart-enabled=true\n";
        return f.good();
    }
    std::filesystem::remove(p, ec);
    return true;
#endif
}

// ---------------- Monitor Info & Screen Capture ----------------
struct MonitorInfo {
    int index = 0;
    std::string name;
    int left = 0, top = 0, right = 1920, bottom = 1080;
    int width() const { return std::max(1, right - left); }
    int height() const { return std::max(1, bottom - top); }
};

#ifdef _WIN32
inline void ensure_gdiplus() {
    static std::once_flag flag;
    static ULONG_PTR token = 0;
    std::call_once(flag, []() {
        Gdiplus::GdiplusStartupInput input;
        Gdiplus::GdiplusStartup(&token, &input, nullptr);
    });
}

inline bool get_jpeg_clsid(CLSID& clsid) {
    UINT num = 0, size = 0;
    Gdiplus::GetImageEncodersSize(&num, &size);
    if (size == 0) return false;
    std::vector<uint8_t> buf(size);
    auto* enc = reinterpret_cast<Gdiplus::ImageCodecInfo*>(buf.data());
    Gdiplus::GetImageEncoders(num, size, enc);
    for (UINT i = 0; i < num; ++i) {
        if (wcscmp(enc[i].MimeType, L"image/jpeg") == 0) {
            clsid = enc[i].Clsid;
            return true;
        }
    }
    return false;
}
#endif

inline std::vector<MonitorInfo> list_monitors() {
    std::vector<MonitorInfo> res;
#ifdef _WIN32
    struct Ctx { std::vector<MonitorInfo>* out; };
    Ctx ctx{&res};
    EnumDisplayMonitors(nullptr, nullptr, [](HMONITOR hMon, HDC, LPRECT rc, LPARAM lp) -> BOOL {
        auto* c = reinterpret_cast<Ctx*>(lp);
        MONITORINFOEXA mi{};
        mi.cbSize = sizeof(mi);
        GetMonitorInfoA(hMon, &mi);
        MonitorInfo info;
        info.index = static_cast<int>(c->out->size());
        int w = rc->right - rc->left, h = rc->bottom - rc->top;
        info.name = (mi.dwFlags & MONITORINFOF_PRIMARY)
            ? ("Primary Display (" + std::to_string(w) + "x" + std::to_string(h) + ")")
            : ("Display " + std::to_string(info.index + 1) + " (" + std::to_string(w) + "x" + std::to_string(h) + ")");
        info.left = rc->left; info.top = rc->top; info.right = rc->right; info.bottom = rc->bottom;
        c->out->push_back(info);
        return TRUE;
    }, reinterpret_cast<LPARAM>(&ctx));
#endif
    if (res.empty()) {
        res.push_back({0, "Primary Display (1920x1080)", 0, 0, 1920, 1080});
    }
    return res;
}

inline std::vector<uint8_t> capture_screen_jpeg(int monitor_idx = 0, int max_w = 1280, int quality = 65) {
    std::vector<uint8_t> out;
#ifdef _WIN32
    ensure_gdiplus();
    auto mons = list_monitors();
    if (monitor_idx < 0 || monitor_idx >= static_cast<int>(mons.size())) monitor_idx = 0;
    const auto& m = mons[monitor_idx];
    int sw = m.width(), sh = m.height();
    int dw = sw, dh = sh;
    if (sw > max_w) {
        dw = max_w;
        dh = std::max(1, sh * max_w / sw);
    }
    HDC hScreen = GetDC(nullptr);
    HDC hMem = CreateCompatibleDC(hScreen);
    HBITMAP hBmp = CreateCompatibleBitmap(hScreen, dw, dh);
    HGDIOBJ old = SelectObject(hMem, hBmp);
    SetStretchBltMode(hMem, HALFTONE);
    // Use clean SRCCOPY (without CAPTUREBLT) so Windows hardware cursor NEVER blinks/flickers!
    StretchBlt(hMem, 0, 0, dw, dh, hScreen, m.left, m.top, sw, sh, SRCCOPY);

    // Draw a safe copy of the cursor onto offscreen bitmap (never touches live hardware cursor)
    CURSORINFO ci{}; ci.cbSize = sizeof(ci);
    if (GetCursorInfo(&ci) && (ci.flags & CURSOR_SHOWING) && ci.hCursor) {
        int cx = (ci.ptScreenPos.x - m.left) * dw / sw;
        int cy = (ci.ptScreenPos.y - m.top) * dh / sh;
        if (cx >= 0 && cy >= 0 && cx < dw && cy < dh) {
            HICON hc = CopyIcon(ci.hCursor);
            if (hc) {
                ICONINFO ii{};
                if (GetIconInfo(hc, &ii)) {
                    DrawIconEx(hMem, cx - static_cast<int>(ii.xHotspot), cy - static_cast<int>(ii.yHotspot),
                               hc, 0, 0, 0, nullptr, DI_NORMAL);
                    if (ii.hbmMask) DeleteObject(ii.hbmMask);
                    if (ii.hbmColor) DeleteObject(ii.hbmColor);
                }
                DestroyIcon(hc);
            }
        }
    }

    CLSID clsid{};
    if (get_jpeg_clsid(clsid)) {
        Gdiplus::Bitmap bmp(hBmp, nullptr);
        IStream* stream = nullptr;
        if (CreateStreamOnHGlobal(nullptr, TRUE, &stream) == S_OK && stream) {
            Gdiplus::EncoderParameters ep{};
            ep.Count = 1;
            ep.Parameter[0].Guid = Gdiplus::EncoderQuality;
            ep.Parameter[0].Type = Gdiplus::EncoderParameterValueTypeLong;
            ep.Parameter[0].NumberOfValues = 1;
            ULONG q = static_cast<ULONG>(std::clamp(quality, 20, 95));
            ep.Parameter[0].Value = &q;
            if (bmp.Save(stream, &clsid, &ep) == Gdiplus::Ok) {
                HGLOBAL hg = nullptr;
                if (GetHGlobalFromStream(stream, &hg) == S_OK && hg) {
                    SIZE_T sz = GlobalSize(hg);
                    void* ptr = GlobalLock(hg);
                    if (ptr && sz > 0) {
                        out.assign(static_cast<uint8_t*>(ptr), static_cast<uint8_t*>(ptr) + sz);
                    }
                    GlobalUnlock(hg);
                }
            }
            stream->Release();
        }
    }
    SelectObject(hMem, old);
    DeleteObject(hBmp);
    DeleteDC(hMem);
    ReleaseDC(nullptr, hScreen);
#else
    (void)monitor_idx; (void)max_w; (void)quality;
#endif
    return out;
}

// ---------------- Native Windows Input & Clipboard Engine ----------------
class PlatformInput {
#ifdef _WIN32
    static WORD map_vk(const std::string& raw) {
        std::string k = raw;
        std::transform(k.begin(), k.end(), k.begin(), [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
        static const std::map<std::string, WORD> tbl = {
            {"backspace", 0x08}, {"tab", 0x09}, {"enter", 0x0D}, {"shift", 0x10},
            {"ctrl", 0x11}, {"alt", 0x12}, {"pause", 0x13}, {"capslock", 0x14},
            {"escape", 0x1B}, {"esc", 0x1B}, {"space", 0x20},
            {"pgup", 0x21}, {"pgdn", 0x22}, {"end", 0x23}, {"home", 0x24},
            {"left", 0x25}, {"up", 0x26}, {"right", 0x27}, {"down", 0x28},
            {"prtsc", 0x2C}, {"printscreen", 0x2C}, {"insert", 0x2D}, {"ins", 0x2D},
            {"delete", 0x2E}, {"del", 0x2E}, {"win", 0x5B}, {"menu", 0x5D},
            {"f1", 0x70}, {"f2", 0x71}, {"f3", 0x72}, {"f4", 0x73},
            {"f5", 0x74}, {"f6", 0x75}, {"f7", 0x76}, {"f8", 0x77},
            {"f9", 0x78}, {"f10", 0x79}, {"f11", 0x7A}, {"f12", 0x7B},
            {"vol_mute", 0xAD}, {"vol_down", 0xAE}, {"vol_up", 0xAF},
            {"media_next", 0xB0}, {"media_prev", 0xB1}, {"media_stop", 0xB2}, {"media_play", 0xB3}
        };
        auto it = tbl.find(k);
        if (it != tbl.end()) return it->second;
        if (k.size() == 1 && ((k[0] >= 'a' && k[0] <= 'z') || (k[0] >= '0' && k[0] <= '9'))) {
            return static_cast<WORD>(std::toupper(static_cast<unsigned char>(k[0])));
        }
        return 0;
    }

    static std::wstring utf8_to_wide(const std::string& s) {
        if (s.empty()) return {};
        int n = MultiByteToWideChar(CP_UTF8, 0, s.c_str(), static_cast<int>(s.size()), nullptr, 0);
        std::wstring out(n, 0);
        MultiByteToWideChar(CP_UTF8, 0, s.c_str(), static_cast<int>(s.size()), out.data(), n);
        return out;
    }

    static std::string wide_to_utf8(const std::wstring& w) {
        if (w.empty()) return {};
        int n = WideCharToMultiByte(CP_UTF8, 0, w.c_str(), static_cast<int>(w.size()), nullptr, 0, nullptr, nullptr);
        std::string out(n, 0);
        WideCharToMultiByte(CP_UTF8, 0, w.c_str(), static_cast<int>(w.size()), out.data(), n, nullptr, nullptr);
        return out;
    }
#endif

public:
    void mouse_move(int dx, int dy) {
#ifdef _WIN32
        INPUT inp{};
        inp.type = INPUT_MOUSE;
        inp.mi.dx = dx; inp.mi.dy = dy;
        inp.mi.dwFlags = MOUSEEVENTF_MOVE;
        SendInput(1, &inp, sizeof(inp));
#else
        (void)dx; (void)dy;
#endif
    }

    void mouse_btn(const std::string& btn, const std::string& action) {
#ifdef _WIN32
        DWORD down = MOUSEEVENTF_LEFTDOWN, up = MOUSEEVENTF_LEFTUP;
        if (btn == "right") { down = MOUSEEVENTF_RIGHTDOWN; up = MOUSEEVENTF_RIGHTUP; }
        else if (btn == "middle") { down = MOUSEEVENTF_MIDDLEDOWN; up = MOUSEEVENTF_MIDDLEUP; }
        auto send_flag = [](DWORD fl) {
            INPUT inp{}; inp.type = INPUT_MOUSE; inp.mi.dwFlags = fl;
            SendInput(1, &inp, sizeof(inp));
        };
        if (action == "down") send_flag(down);
        else if (action == "up") send_flag(up);
        else if (action == "dblclick") { send_flag(down); send_flag(up); Sleep(30); send_flag(down); send_flag(up); }
        else { send_flag(down); send_flag(up); }
#else
        (void)btn; (void)action;
#endif
    }

    void mouse_scroll(int dx, int dy) {
#ifdef _WIN32
        if (dy != 0) {
            INPUT inp{}; inp.type = INPUT_MOUSE;
            inp.mi.dwFlags = MOUSEEVENTF_WHEEL;
            inp.mi.mouseData = static_cast<DWORD>(dy);
            SendInput(1, &inp, sizeof(inp));
        }
        if (dx != 0) {
            INPUT inp{}; inp.type = INPUT_MOUSE;
            inp.mi.dwFlags = MOUSEEVENTF_HWHEEL;
            inp.mi.mouseData = static_cast<DWORD>(dx);
            SendInput(1, &inp, sizeof(inp));
        }
#else
        (void)dx; (void)dy;
#endif
    }

    void touch_abs(double nx, double ny, const std::string& action, const std::string& button = "left", int mon_idx = 0) {
#ifdef _WIN32
        auto mons = list_monitors();
        if (mon_idx < 0 || mon_idx >= static_cast<int>(mons.size())) mon_idx = 0;
        const auto& m = mons[mon_idx];
        int px = m.left + static_cast<int>(std::clamp(nx, 0.0, 1.0) * m.width());
        int py = m.top + static_cast<int>(std::clamp(ny, 0.0, 1.0) * m.height());
        SetCursorPos(px, py);
        std::string b = (button == "right") ? "right" : "left";
        if (action == "click" || action == "tap") mouse_btn(b, "click");
        else if (action == "rclick") mouse_btn("right", "click");
        else if (action == "dblclick") mouse_btn(b, "dblclick");
        else if (action == "down") mouse_btn(b, "down");
        else if (action == "up") mouse_btn(b, "up");
#else
        (void)nx; (void)ny; (void)action; (void)button; (void)mon_idx;
#endif
    }

    void key_state(const std::string& key, bool down) {
#ifdef _WIN32
        WORD vk = map_vk(key);
        if (!vk) return;
        INPUT inp{};
        inp.type = INPUT_KEYBOARD;
        inp.ki.wVk = vk;
        inp.ki.dwFlags = down ? 0 : KEYEVENTF_KEYUP;
        SendInput(1, &inp, sizeof(inp));
#else
        (void)key; (void)down;
#endif
    }

    void key_tap(const std::string& key) {
        key_state(key, true);
        key_state(key, false);
    }

    void hotkey(const std::vector<std::string>& keys) {
        for (const auto& k : keys) key_state(k, true);
        for (auto it = keys.rbegin(); it != keys.rend(); ++it) key_state(*it, false);
    }

    std::string get_clipboard() {
#ifdef _WIN32
        std::string res;
        if (OpenClipboard(nullptr)) {
            HANDLE h = GetClipboardData(CF_UNICODETEXT);
            if (h) {
                const wchar_t* ptr = static_cast<const wchar_t*>(GlobalLock(h));
                if (ptr) { res = wide_to_utf8(ptr); GlobalUnlock(h); }
            }
            CloseClipboard();
        }
        return res;
#else
        return "";
#endif
    }

    bool set_clipboard(const std::string& text) {
#ifdef _WIN32
        std::wstring w = utf8_to_wide(text);
        size_t bytes = (w.size() + 1) * sizeof(wchar_t);
        for (int tries = 0; tries < 5; ++tries) {
            if (OpenClipboard(nullptr)) {
                EmptyClipboard();
                HGLOBAL hm = GlobalAlloc(GMEM_MOVEABLE, bytes);
                if (hm) {
                    void* ptr = GlobalLock(hm);
                    if (ptr) {
                        std::memcpy(ptr, w.c_str(), bytes);
                        GlobalUnlock(hm);
                        SetClipboardData(CF_UNICODETEXT, hm);
                    }
                }
                CloseClipboard();
                return true;
            }
            Sleep(15);
        }
        return false;
#else
        (void)text;
        return false;
#endif
    }

    void type_text(const std::string& text) {
#ifdef _WIN32
        if (text.empty()) return;
        // Lossless large-text paste (>12 chars)
        if (text.size() > 12) {
            std::string prev = get_clipboard();
            if (set_clipboard(text)) {
                Sleep(20);
                hotkey({"ctrl", "v"});
                Sleep(40);
                if (!prev.empty()) set_clipboard(prev);
                return;
            }
        }
        std::wstring w = utf8_to_wide(text);
        for (wchar_t ch : w) {
            INPUT inp[2]{};
            inp[0].type = INPUT_KEYBOARD; inp[0].ki.wScan = ch; inp[0].ki.dwFlags = KEYEVENTF_UNICODE;
            inp[1].type = INPUT_KEYBOARD; inp[1].ki.wScan = ch; inp[1].ki.dwFlags = KEYEVENTF_UNICODE | KEYEVENTF_KEYUP;
            SendInput(2, inp, sizeof(INPUT));
        }
#else
        (void)text;
#endif
    }

    bool is_text_input_focused() {
#ifdef _WIN32
        GUITHREADINFO gti{}; gti.cbSize = sizeof(gti);
        if (GetGUIThreadInfo(0, &gti) && (gti.flags & 0x1) && gti.hwndCaret) return true;
        CURSORINFO ci{}; ci.cbSize = sizeof(ci);
        if (GetCursorInfo(&ci) && ci.hCursor == LoadCursorW(nullptr, IDC_IBEAM)) return true;
#endif
        return false;
    }
};

// ---------------- Native Windows Virtual Cam Shared Memory & Virtual Mic (waveOut) ----------------
class PlatformAV {
#ifdef _WIN32
    HANDLE shm_front_ = nullptr;
    void*  shm_front_ptr_ = nullptr;
    uint32_t seq_f_ = 0;

    HANDLE shm_back_ = nullptr;
    void*  shm_back_ptr_ = nullptr;
    uint32_t seq_b_ = 0;

    HWAVEOUT h_vmic_ = nullptr;
    HWAVEOUT h_mon_ = nullptr;
    std::string vmic_name_;
    int cur_sr_ = 16000;
    std::mutex audio_mu_;

    static void close_wave(HWAVEOUT& h) {
        if (h) { waveOutReset(h); waveOutClose(h); h = nullptr; }
    }

    void write_wave(HWAVEOUT h, const int16_t* pcm, size_t samples) {
        if (!h || !pcm || samples == 0) return;
        size_t bytes = samples * sizeof(int16_t);
        auto* buf = new char[bytes];
        std::memcpy(buf, pcm, bytes);
        auto* hdr = new WAVEHDR{};
        hdr->lpData = buf;
        hdr->dwBufferLength = static_cast<DWORD>(bytes);
        if (waveOutPrepareHeader(h, hdr, sizeof(WAVEHDR)) == MMSYSERR_NOERROR) {
            if (waveOutWrite(h, hdr, sizeof(WAVEHDR)) != MMSYSERR_NOERROR) {
                waveOutUnprepareHeader(h, hdr, sizeof(WAVEHDR));
                delete[] buf; delete hdr;
            }
        } else {
            delete[] buf; delete hdr;
        }
    }

    static void CALLBACK wave_cb(HWAVEOUT hwo, UINT msg, DWORD_PTR, DWORD_PTR p1, DWORD_PTR) {
        if (msg == WOM_DONE && p1) {
            auto* hdr = reinterpret_cast<WAVEHDR*>(p1);
            waveOutUnprepareHeader(hwo, hdr, sizeof(WAVEHDR));
            delete[] hdr->lpData;
            delete hdr;
        }
    }
#endif

public:
    PlatformAV() { detect_vmic(); }
    ~PlatformAV() {
        stop_mic();
#ifdef _WIN32
        if (shm_front_ptr_) UnmapViewOfFile(shm_front_ptr_);
        if (shm_front_) CloseHandle(shm_front_);
        if (shm_back_ptr_) UnmapViewOfFile(shm_back_ptr_);
        if (shm_back_) CloseHandle(shm_back_);
#endif
    }

    std::string vmic_device_name() const {
#ifdef _WIN32
        return vmic_name_;
#else
        return "";
#endif
    }

    void detect_vmic() {
#ifdef _WIN32
        UINT n = waveOutGetNumDevs();
        for (UINT i = 0; i < n; ++i) {
            WAVEOUTCAPSA caps{};
            if (waveOutGetDevCapsA(i, &caps, sizeof(caps)) == MMSYSERR_NOERROR) {
                std::string nm(caps.szPname);
                std::string low = nm;
                std::transform(low.begin(), low.end(), low.begin(), [](unsigned char c){ return static_cast<char>(std::tolower(c)); });
                if (low.find("cable input") != std::string::npos) {
                    vmic_name_ = nm;
                    break;
                }
            }
        }
#endif
    }

    void push_vcam_jpeg(const std::vector<uint8_t>& jpeg, bool is_back) {
#ifdef _WIN32
        if (jpeg.empty()) return;
        ensure_gdiplus();
        constexpr uint32_t W = 640, H = 480;
        constexpr size_t TOTAL = 16 + W * H * 3;
        HANDLE& h = is_back ? shm_back_ : shm_front_;
        void*& ptr = is_back ? shm_back_ptr_ : shm_front_ptr_;
        uint32_t& seq = is_back ? seq_b_ : seq_f_;

        if (!ptr) {
            const wchar_t* tag = is_back ? L"Local\\SyncoraCamBack" : L"Local\\SyncoraCamFront";
            h = CreateFileMappingW(INVALID_HANDLE_VALUE, nullptr, PAGE_READWRITE, 0, static_cast<DWORD>(TOTAL), tag);
            if (h) ptr = MapViewOfFile(h, FILE_MAP_ALL_ACCESS, 0, 0, TOTAL);
            if (!ptr) return;
        }
        IStream* st = nullptr;
        HGLOBAL hg = GlobalAlloc(GMEM_MOVEABLE, jpeg.size());
        if (!hg) return;
        void* p = GlobalLock(hg);
        std::memcpy(p, jpeg.data(), jpeg.size());
        GlobalUnlock(hg);
        if (CreateStreamOnHGlobal(hg, TRUE, &st) == S_OK && st) {
            Gdiplus::Bitmap src(st);
            if (src.GetLastStatus() == Gdiplus::Ok) {
                Gdiplus::Bitmap dst(W, H, PixelFormat24bppRGB);
                Gdiplus::Graphics g(&dst);
                g.SetInterpolationMode(Gdiplus::InterpolationModeBilinear);
                g.DrawImage(&src, 0, 0, static_cast<int>(W), static_cast<int>(H));
                Gdiplus::Rect r(0, 0, W, H);
                Gdiplus::BitmapData bd{};
                if (dst.LockBits(&r, Gdiplus::ImageLockModeRead, PixelFormat24bppRGB, &bd) == Gdiplus::Ok) {
                    uint8_t* out_base = static_cast<uint8_t*>(ptr);
                    uint32_t hdr[4] = {0x53594E43, W, H, ++seq};
                    std::memcpy(out_base, hdr, 16);
                    uint8_t* dst_px = out_base + 16;
                    // Bottom-up BGR24 for DirectShow SyncoraVirtualCam.dll
                    for (uint32_t y = 0; y < H; ++y) {
                        const uint8_t* row = static_cast<const uint8_t*>(bd.Scan0) + (H - 1 - y) * bd.Stride;
                        std::memcpy(dst_px + y * W * 3, row, W * 3);
                    }
                    dst.UnlockBits(&bd);
                }
            }
            st->Release();
        }
#else
        (void)jpeg; (void)is_back;
#endif
    }

    void play_mic_pcm(const int16_t* pcm, size_t samples, int sr, bool monitor) {
#ifdef _WIN32
        std::lock_guard<std::mutex> lk(audio_mu_);
        if (cur_sr_ != sr) {
            close_wave(h_vmic_);
            close_wave(h_mon_);
            cur_sr_ = sr;
        }
        WAVEFORMATEX wf{};
        wf.wFormatTag = WAVE_FORMAT_PCM;
        wf.nChannels = 1;
        wf.nSamplesPerSec = static_cast<DWORD>(sr);
        wf.wBitsPerSample = 16;
        wf.nBlockAlign = 2;
        wf.nAvgBytesPerSec = wf.nSamplesPerSec * 2;

        // 1. Silent VB-Cable Virtual Mic
        if (!h_vmic_) {
            UINT n = waveOutGetNumDevs();
            for (UINT i = 0; i < n; ++i) {
                WAVEOUTCAPSA caps{};
                if (waveOutGetDevCapsA(i, &caps, sizeof(caps)) == MMSYSERR_NOERROR) {
                    std::string low(caps.szPname);
                    std::transform(low.begin(), low.end(), low.begin(), [](unsigned char c){ return static_cast<char>(std::tolower(c)); });
                    if (low.find("cable input") != std::string::npos) {
                        vmic_name_ = caps.szPname;
                        waveOutOpen(&h_vmic_, i, &wf, reinterpret_cast<DWORD_PTR>(&wave_cb), 0, CALLBACK_FUNCTION);
                        break;
                    }
                }
            }
        }
        if (h_vmic_) write_wave(h_vmic_, pcm, samples);

        // 2. Optional Speaker Monitor (ONLY when user enables Test Mic)
        if (monitor) {
            if (!h_mon_) {
                waveOutOpen(&h_mon_, WAVE_MAPPER, &wf, reinterpret_cast<DWORD_PTR>(&wave_cb), 0, CALLBACK_FUNCTION);
            }
            if (h_mon_) write_wave(h_mon_, pcm, samples);
        } else if (h_mon_) {
            close_wave(h_mon_);
        }
#else
        (void)pcm; (void)samples; (void)sr; (void)monitor;
#endif
    }

    void stop_mic() {
#ifdef _WIN32
        std::lock_guard<std::mutex> lk(audio_mu_);
        close_wave(h_vmic_);
        close_wave(h_mon_);
#endif
    }
};

// ---------------- Native Sleek Dark Always-on-Top Win32 Corner Popup ----------------
#ifdef _WIN32
struct SyncoraPopupCtx {
    std::string title;
    std::string subtitle;
    std::string otp;
    bool is_otp = false;
    bool decided = false;
    bool approved = false;
    std::function<void(bool)> on_decision;
    RECT rc_ok{};
    RECT rc_cancel{};
};

inline void show_sleek_win32_popup(SyncoraPopupCtx* ctx) {
    static const wchar_t* CLS = L"SyncoraDarkPopupWnd";
    static std::once_flag reg_once;
    std::call_once(reg_once, []() {
        WNDCLASSW wc{};
        wc.hInstance = GetModuleHandleW(nullptr);
        wc.lpszClassName = CLS;
        wc.hCursor = LoadCursorW(nullptr, IDC_HAND);
        wc.lpfnWndProc = [](HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) -> LRESULT {
            auto* c = reinterpret_cast<SyncoraPopupCtx*>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
            if (msg == WM_CREATE) {
                auto* cs = reinterpret_cast<CREATESTRUCTW*>(lp);
                SetWindowLongPtrW(hwnd, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(cs->lpCreateParams));
                SetTimer(hwnd, 1, 90000, nullptr);
                return 0;
            }
            if (msg == WM_TIMER) {
                DestroyWindow(hwnd);
                return 0;
            }
            if (msg == WM_PAINT && c) {
                PAINTSTRUCT ps{};
                HDC hdc = BeginPaint(hwnd, &ps);
                RECT rc{}; GetClientRect(hwnd, &rc);
                HBRUSH bg = CreateSolidBrush(RGB(15, 23, 42));
                FillRect(hdc, &rc, bg);
                DeleteObject(bg);

                // Glowing cyan border + top accent bar
                HPEN pen = CreatePen(PS_SOLID, 2, RGB(56, 189, 248));
                HGDIOBJ oldP = SelectObject(hdc, pen);
                HGDIOBJ oldB = SelectObject(hdc, GetStockObject(NULL_BRUSH));
                Rectangle(hdc, 1, 1, rc.right - 1, rc.bottom - 1);
                SelectObject(hdc, oldP); SelectObject(hdc, oldB); DeleteObject(pen);
                RECT bar{2, 2, rc.right - 2, 6};
                HBRUSH acc = CreateSolidBrush(RGB(56, 189, 248));
                FillRect(hdc, &bar, acc); DeleteObject(acc);

                SetBkMode(hdc, TRANSPARENT);
                HFONT fTitle = CreateFontW(20, 0, 0, 0, FW_BOLD, FALSE, FALSE, FALSE, DEFAULT_CHARSET, 0, 0, CLEARTYPE_QUALITY, 0, L"Segoe UI");
                HFONT fBody  = CreateFontW(15, 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE, DEFAULT_CHARSET, 0, 0, CLEARTYPE_QUALITY, 0, L"Segoe UI");
                HFONT fOtp   = CreateFontW(34, 0, 0, 0, FW_BOLD, FALSE, FALSE, FALSE, DEFAULT_CHARSET, 0, 0, CLEARTYPE_QUALITY, 0, L"Consolas");
                HFONT fBtn   = CreateFontW(15, 0, 0, 0, FW_SEMIBOLD, FALSE, FALSE, FALSE, DEFAULT_CHARSET, 0, 0, CLEARTYPE_QUALITY, 0, L"Segoe UI");

                SetTextColor(hdc, RGB(248, 250, 252));
                SelectObject(hdc, fTitle);
                RECT rT{18, 16, rc.right - 18, 42};
                DrawTextA(hdc, c->title.c_str(), -1, &rT, DT_LEFT | DT_SINGLELINE);

                SetTextColor(hdc, RGB(148, 163, 184));
                SelectObject(hdc, fBody);
                RECT rS{18, 44, rc.right - 18, 86};
                DrawTextA(hdc, c->subtitle.c_str(), -1, &rS, DT_LEFT | DT_WORDBREAK);

                if (c->is_otp) {
                    RECT rBox{18, 84, rc.right - 18, 134};
                    HBRUSH ob = CreateSolidBrush(RGB(30, 41, 59));
                    FillRect(hdc, &rBox, ob); DeleteObject(ob);
                    SetTextColor(hdc, RGB(56, 189, 248));
                    SelectObject(hdc, fOtp);
                    std::string spaced;
                    for (size_t i = 0; i < c->otp.size(); ++i) { if (i) spaced += " "; spaced += c->otp[i]; }
                    DrawTextA(hdc, spaced.c_str(), -1, &rBox, DT_CENTER | DT_VCENTER | DT_SINGLELINE);

                    c->rc_ok = {rc.right - 110, rc.bottom - 44, rc.right - 18, rc.bottom - 14};
                    HBRUSH bb = CreateSolidBrush(RGB(51, 65, 85));
                    FillRect(hdc, &c->rc_ok, bb); DeleteObject(bb);
                    SetTextColor(hdc, RGB(241, 245, 249));
                    SelectObject(hdc, fBtn);
                    DrawTextA(hdc, "Close", -1, &c->rc_ok, DT_CENTER | DT_VCENTER | DT_SINGLELINE);
                } else {
                    c->rc_ok     = {18, rc.bottom - 48, 185, rc.bottom - 14};
                    c->rc_cancel = {197, rc.bottom - 48, rc.right - 18, rc.bottom - 14};
                    HBRUSH bOk = CreateSolidBrush(RGB(16, 185, 129));
                    HBRUSH bNo = CreateSolidBrush(RGB(239, 68, 68));
                    FillRect(hdc, &c->rc_ok, bOk);
                    FillRect(hdc, &c->rc_cancel, bNo);
                    DeleteObject(bOk); DeleteObject(bNo);
                    SetTextColor(hdc, RGB(255, 255, 255));
                    SelectObject(hdc, fBtn);
                    DrawTextA(hdc, "Connect", -1, &c->rc_ok, DT_CENTER | DT_VCENTER | DT_SINGLELINE);
                    DrawTextA(hdc, "Cancel", -1, &c->rc_cancel, DT_CENTER | DT_VCENTER | DT_SINGLELINE);
                }

                DeleteObject(fTitle); DeleteObject(fBody); DeleteObject(fOtp); DeleteObject(fBtn);
                EndPaint(hwnd, &ps);
                return 0;
            }
            if (msg == WM_LBUTTONUP && c) {
                POINT pt{static_cast<short>(LOWORD(lp)), static_cast<short>(HIWORD(lp))};
                if (PtInRect(&c->rc_ok, pt)) {
                    c->decided = true; c->approved = true;
                    DestroyWindow(hwnd);
                    return 0;
                }
                if (!c->is_otp && PtInRect(&c->rc_cancel, pt)) {
                    c->decided = true; c->approved = false;
                    DestroyWindow(hwnd);
                    return 0;
                }
            }
            if (msg == WM_DESTROY) {
                KillTimer(hwnd, 1);
                PostQuitMessage(0);
                return 0;
            }
            return DefWindowProcW(hwnd, msg, wp, lp);
        };
        RegisterClassW(&wc);
    });

    int W = 380, H = ctx->is_otp ? 195 : 155;
    RECT wa{}; SystemParametersInfoW(SPI_GETWORKAREA, 0, &wa, 0);
    int x = wa.right - W - 18;
    int y = wa.bottom - H - 18;
    HWND hwnd = CreateWindowExW(
        WS_EX_TOPMOST | WS_EX_TOOLWINDOW, CLS, L"Syncora Notification",
        WS_POPUP | WS_VISIBLE, x, y, W, H, nullptr, nullptr, GetModuleHandleW(nullptr), ctx);
    if (hwnd) {
        // Apply Windows 11 rounded corners dynamically via dwmapi.dll
        HMODULE dwm = LoadLibraryW(L"dwmapi.dll");
        if (dwm) {
            using DwmFn = HRESULT(WINAPI*)(HWND, DWORD, LPCVOID, DWORD);
            auto fn = reinterpret_cast<DwmFn>(GetProcAddress(dwm, "DwmSetWindowAttribute"));
            if (fn) { int pref = 2; fn(hwnd, 33, &pref, sizeof(pref)); }
            FreeLibrary(dwm);
        }
        SetWindowPos(hwnd, HWND_TOPMOST, x, y, W, H, SWP_SHOWWINDOW);
        MessageBeep(MB_OK);
        MSG m{};
        while (GetMessageW(&m, nullptr, 0, 0) > 0) {
            TranslateMessage(&m);
            DispatchMessageW(&m);
        }
    }
    if (!ctx->is_otp && ctx->on_decision) ctx->on_decision(ctx->decided && ctx->approved);
    delete ctx;
}
#endif

inline void notify_pairing_popup(const std::string& title, const std::string& body, std::function<void(bool)> on_decision) {
#ifdef _WIN32
    auto* ctx = new SyncoraPopupCtx();
    ctx->title = title;
    ctx->subtitle = body;
    ctx->is_otp = false;
    ctx->on_decision = std::move(on_decision);
    std::thread(show_sleek_win32_popup, ctx).detach();
#else
    (void)title; (void)body; (void)on_decision;
#endif
}

inline void notify_otp_popup(const std::string& device_name, const std::string& otp) {
#ifdef _WIN32
    auto* ctx = new SyncoraPopupCtx();
    ctx->title = "Syncora — 6-Digit Pairing OTP";
    ctx->subtitle = "Enter this code on " + device_name + " (valid 2 min):";
    ctx->otp = otp;
    ctx->is_otp = true;
    std::thread(show_sleek_win32_popup, ctx).detach();
#else
    (void)device_name; (void)otp;
#endif
}

inline bool open_phone_in_explorer(int ftp_port = 2121) {
#ifdef _WIN32
    std::string url = "ftp://127.0.0.1:" + std::to_string(ftp_port) + "/";
    ShellExecuteA(nullptr, "open", "explorer.exe", url.c_str(), nullptr, SW_SHOWNORMAL);
    return true;
#else
    (void)ftp_port;
    return false;
#endif
}

inline void start_windows_tray(const std::string& dash_url, int ftp_port, std::function<void()> on_exit) {
#ifdef _WIN32
    std::thread([dash_url, ftp_port, on_exit]() {
        static constexpr UINT WM_TRAY = WM_USER + 20;
        static constexpr UINT CMD_DASH = 1001, CMD_EXPLORER = 1002, CMD_START = 1003, CMD_EXIT = 1004;
        struct TrayState { std::string url; int ftp; std::function<void()> exit_fn; };
        static TrayState st;
        st = {dash_url, ftp_port, on_exit};

        WNDCLASSW wc{};
        wc.hInstance = GetModuleHandleW(nullptr);
        wc.lpszClassName = L"SyncoraCppTrayWnd";
        wc.lpfnWndProc = [](HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) -> LRESULT {
            if (msg == WM_TRAY) {
                if (lp == WM_LBUTTONDBLCLK) { open_browser_url(st.url); return 0; }
                if (lp == WM_RBUTTONUP) {
                    HMENU hm = CreatePopupMenu();
                    AppendMenuW(hm, MF_STRING, CMD_DASH, L"Open Syncora Dashboard");
                    AppendMenuW(hm, MF_STRING, CMD_EXPLORER, L"Open Phone in File Explorer");
                    AppendMenuW(hm, MF_SEPARATOR, 0, nullptr);
                    AppendMenuW(hm, MF_STRING | (is_startup_enabled() ? MF_CHECKED : 0), CMD_START, L"Start with Windows");
                    AppendMenuW(hm, MF_SEPARATOR, 0, nullptr);
                    AppendMenuW(hm, MF_STRING, CMD_EXIT, L"Exit Syncora");
                    POINT pt{}; GetCursorPos(&pt);
                    SetForegroundWindow(hwnd);
                    TrackPopupMenu(hm, TPM_LEFTALIGN | TPM_BOTTOMALIGN | TPM_RIGHTBUTTON, pt.x, pt.y, 0, hwnd, nullptr);
                    DestroyMenu(hm);
                    return 0;
                }
            } else if (msg == WM_COMMAND) {
                UINT cmd = LOWORD(wp);
                if (cmd == CMD_DASH) open_browser_url(st.url);
                else if (cmd == CMD_EXPLORER) open_phone_in_explorer(st.ftp);
                else if (cmd == CMD_START) set_startup_enabled(!is_startup_enabled());
                else if (cmd == CMD_EXIT) {
                    DestroyWindow(hwnd);
                    if (st.exit_fn) st.exit_fn();
                }
                return 0;
            } else if (msg == WM_DESTROY) {
                NOTIFYICONDATAW nid{}; nid.cbSize = sizeof(nid); nid.hWnd = hwnd; nid.uID = 1;
                Shell_NotifyIconW(NIM_DELETE, &nid);
                PostQuitMessage(0);
                return 0;
            }
            return DefWindowProcW(hwnd, msg, wp, lp);
        };
        RegisterClassW(&wc);
        HWND hwnd = CreateWindowExW(0, wc.lpszClassName, L"Syncora", 0, 0, 0, 0, 0, nullptr, nullptr, wc.hInstance, nullptr);
        NOTIFYICONDATAW nid{};
        nid.cbSize = sizeof(nid);
        nid.hWnd = hwnd;
        nid.uID = 1;
        nid.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP;
        nid.uCallbackMessage = WM_TRAY;
        nid.hIcon = LoadIconW(nullptr, IDI_APPLICATION);
        wcscpy_s(nid.szTip, L"Syncora v2.0 (C++ Native) — Running");
        Shell_NotifyIconW(NIM_ADD, &nid);
        MSG m{};
        while (GetMessageW(&m, nullptr, 0, 0) > 0) {
            TranslateMessage(&m);
            DispatchMessageW(&m);
        }
    }).detach();
#else
    (void)dash_url; (void)ftp_port; (void)on_exit;
#endif
}

} // namespace syncora
