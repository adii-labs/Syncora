#pragma once
// Syncora v2.0 (C++17) — Zero-RAM-Spike Local FTP Bridge (127.0.0.1:2121)
// Exposes Android PhoneFileServer.kt (Port 8766) natively in Windows File Explorer.
// Fixes:
//   - Zero-RAM-spike streaming STOR/RETR (256 KB buffer, spools to temp file so 4 GB files use < 1 MB RAM)
//   - Automatic USB fallback to 127.0.0.1:8766 when Wi-Fi IP is unreachable

#include "crypto_qr.hpp"
#include "json_util.hpp"
#include "platform_os.hpp"
#include <atomic>
#include <cstdio>
#include <ctime>
#include <filesystem>
#include <fstream>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

namespace syncora {

class PhoneFTPBridge {
    int port_;
    std::atomic<bool> running_{false};
    sock_t listen_sock_ = INVALID_SOCK;
    std::thread accept_thread_;

    mutable std::mutex target_mu_;
    std::string phone_host_;
    int phone_port_ = 8766;
    std::string phone_token_;
    std::string phone_name_ = "Syncora Phone";
    std::string android_root_ = "/storage/emulated/0";

    static bool parse_url_host_port(const std::string& url, std::string& host, int& port) {
        std::string u = url;
        auto pos = u.find("://");
        if (pos != std::string::npos) u = u.substr(pos + 3);
        auto slash = u.find('/');
        if (slash != std::string::npos) u = u.substr(0, slash);
        auto col = u.rfind(':');
        if (col != std::string::npos) {
            host = u.substr(0, col);
            try { port = std::stoi(u.substr(col + 1)); } catch (...) { port = 8766; }
        } else {
            host = u;
            port = 8766;
        }
        return !host.empty();
    }

    sock_t connect_phone_socket(int timeout_ms = 5000) const {
        std::string host;
        int port;
        {
            std::lock_guard<std::mutex> lk(target_mu_);
            host = phone_host_;
            port = phone_port_;
        }
        auto try_connect = [&](const std::string& h, int p) -> sock_t {
            if (h.empty()) return INVALID_SOCK;
            sock_t s = socket(AF_INET, SOCK_STREAM, 0);
            if (s == INVALID_SOCK) return INVALID_SOCK;
            sock_set_timeout(s, timeout_ms);
            sockaddr_in addr{};
            addr.sin_family = AF_INET;
            addr.sin_port = htons(static_cast<uint16_t>(p));
            if (inet_pton(AF_INET, h.c_str(), &addr.sin_addr) != 1) {
                sock_close(s);
                return INVALID_SOCK;
            }
            if (connect(s, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0) {
                sock_close(s);
                return INVALID_SOCK;
            }
            return s;
        };
        sock_t s = try_connect(host, port);
        // Automatic USB adb-forward fallback (127.0.0.1:8766)
        if (s == INVALID_SOCK && host != "127.0.0.1") {
            s = try_connect("127.0.0.1", port);
        }
        return s;
    }

    bool phone_http_json(const std::string& method, const std::string& path_qs, Json& out) const {
        sock_t s = connect_phone_socket(6000);
        if (s == INVALID_SOCK) return false;
        std::string req = method + " " + path_qs + " HTTP/1.1\r\nHost: phone\r\nConnection: close\r\nContent-Length: 0\r\n\r\n";
        if (!send_all(s, req.data(), req.size())) { sock_close(s); return false; }
        std::string resp;
        char buf[8192];
        int n;
        while ((n = static_cast<int>(::recv(s, buf, sizeof(buf), 0))) > 0) {
            resp.append(buf, static_cast<size_t>(n));
            if (resp.size() > 8 * 1024 * 1024) break;
        }
        sock_close(s);
        auto hdr_end = resp.find("\r\n\r\n");
        if (hdr_end == std::string::npos) return false;
        return parse_json(resp.substr(hdr_end + 4), out);
    }

    std::string virt_to_android(const std::string& cwd, const std::string& arg) const {
        std::string root;
        { std::lock_guard<std::mutex> lk(target_mu_); root = android_root_; }
        std::string a = arg;
        std::replace(a.begin(), a.end(), '\\', '/');
        std::string v = (!a.empty() && a[0] == '/') ? a : (cwd + "/" + a);
        std::vector<std::string> parts;
        std::stringstream ss(v);
        std::string item;
        while (std::getline(ss, item, '/')) {
            if (item.empty() || item == ".") continue;
            if (item == "..") { if (!parts.empty()) parts.pop_back(); }
            else parts.push_back(item);
        }
        std::string out = root;
        for (const auto& p : parts) out += "/" + p;
        return out;
    }

    static std::string norm_virt(const std::string& cwd, const std::string& arg) {
        std::string a = arg;
        std::replace(a.begin(), a.end(), '\\', '/');
        std::string v = (!a.empty() && a[0] == '/') ? a : (cwd + "/" + a);
        std::vector<std::string> parts;
        std::stringstream ss(v);
        std::string item;
        while (std::getline(ss, item, '/')) {
            if (item.empty() || item == ".") continue;
            if (item == "..") { if (!parts.empty()) parts.pop_back(); }
            else parts.push_back(item);
        }
        std::string out = "/";
        for (size_t i = 0; i < parts.size(); ++i) {
            if (i) out += "/";
            out += parts[i];
        }
        return out;
    }

    void handle_client(sock_t ctrl) {
        sock_set_timeout(ctrl, 60000);
        auto send_line = [&](const std::string& msg) {
            std::string l = msg + "\r\n";
            send_all(ctrl, l.data(), l.size());
        };
        send_line("220 Syncora v2.0 C++ Phone Storage FTP Bridge Ready");

        std::string cwd = "/";
        std::string rename_from;
        sock_t pasv_srv = INVALID_SOCK;
        auto close_pasv = [&]() {
            if (pasv_srv != INVALID_SOCK) { sock_close(pasv_srv); pasv_srv = INVALID_SOCK; }
        };

        std::string line_buf;
        char rbuf[4096];
        while (running_) {
            while (line_buf.find('\n') == std::string::npos) {
                int n = static_cast<int>(::recv(ctrl, rbuf, sizeof(rbuf), 0));
                if (n <= 0) { close_pasv(); sock_close(ctrl); return; }
                line_buf.append(rbuf, static_cast<size_t>(n));
                if (line_buf.size() > 16384) { close_pasv(); sock_close(ctrl); return; }
            }
            auto nl = line_buf.find('\n');
            std::string raw = line_buf.substr(0, nl);
            line_buf.erase(0, nl + 1);
            while (!raw.empty() && (raw.back() == '\r' || raw.back() == ' ')) raw.pop_back();
            if (raw.empty()) continue;

            std::string cmd = raw, arg;
            auto sp = raw.find(' ');
            if (sp != std::string::npos) {
                cmd = raw.substr(0, sp);
                arg = raw.substr(sp + 1);
            }
            std::transform(cmd.begin(), cmd.end(), cmd.begin(), ::toupper);

            std::string tok;
            { std::lock_guard<std::mutex> lk(target_mu_); tok = phone_token_; }

            if (cmd == "USER") send_line("331 Password optional");
            else if (cmd == "PASS") send_line("230 Logged in");
            else if (cmd == "SYST") send_line("215 UNIX Type: L8");
            else if (cmd == "FEAT") send_line("211-Features:\r\n UTF8\r\n SIZE\r\n PASV\r\n211 End");
            else if (cmd == "OPTS" || cmd == "TYPE" || cmd == "NOOP") send_line("200 OK");
            else if (cmd == "PWD" || cmd == "XPWD") send_line("257 \"" + cwd + "\" is current directory");
            else if (cmd == "CWD") { cwd = norm_virt(cwd, arg.empty() ? "/" : arg); send_line("250 Directory changed"); }
            else if (cmd == "CDUP") { cwd = norm_virt(cwd, ".."); send_line("250 Directory changed"); }
            else if (cmd == "QUIT") { send_line("221 Goodbye"); break; }
            else if (cmd == "PASV") {
                close_pasv();
                pasv_srv = socket(AF_INET, SOCK_STREAM, 0);
                sockaddr_in a{};
                a.sin_family = AF_INET;
                a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
                a.sin_port = 0;
                if (bind(pasv_srv, reinterpret_cast<sockaddr*>(&a), sizeof(a)) == 0 && listen(pasv_srv, 2) == 0) {
                    socklen_t alen = sizeof(a);
                    getsockname(pasv_srv, reinterpret_cast<sockaddr*>(&a), &alen);
                    uint16_t p = ntohs(a.sin_port);
                    send_line("227 Entering Passive Mode (127,0,0,1," + std::to_string(p >> 8) + "," + std::to_string(p & 0xFF) + ")");
                } else {
                    close_pasv();
                    send_line("425 Cannot open passive socket");
                }
            } else if (cmd == "LIST" || cmd == "NLST") {
                if (pasv_srv == INVALID_SOCK) { send_line("425 Use PASV first"); continue; }
                std::string target_arg = (!arg.empty() && arg[0] != '-') ? arg : "";
                std::string a_path = virt_to_android(cwd, target_arg);
                Json listing;
                bool ok = phone_http_json("GET", "/api/list?path=" + url_encode(a_path) + "&token=" + url_encode(tok), listing);
                send_line("150 Opening data connection");
                sock_t dc = accept(pasv_srv, nullptr, nullptr);
                if (dc != INVALID_SOCK) {
                    std::ostringstream out;
                    if (ok && listing.has("items") && listing["items"].type == Json::Array) {
                        for (const auto& it : listing["items"].arr) {
                            std::string nm = it.get_str("name");
                            if (cmd == "NLST") { out << nm << "\r\n"; continue; }
                            bool is_d = it.get_bool("is_dir");
                            int64_t sz = is_d ? 0 : it.get_int("size");
                            out << (is_d ? "drwxr-xr-x" : "-rw-r--r--") << " 1 phone phone " << sz << " Jan 01 00:00 " << nm << "\r\n";
                        }
                    }
                    std::string payload = out.str();
                    if (!payload.empty()) send_all(dc, payload.data(), payload.size());
                    sock_close(dc);
                    send_line("226 Transfer complete");
                } else {
                    send_line("426 Data connection failed");
                }
                close_pasv();
            } else if (cmd == "SIZE") {
                std::string a_path = virt_to_android(cwd, arg);
                auto slash = a_path.rfind('/');
                std::string parent = (slash != std::string::npos) ? a_path.substr(0, slash) : a_path;
                std::string base = (slash != std::string::npos) ? a_path.substr(slash + 1) : a_path;
                Json listing;
                int64_t found = -1;
                if (phone_http_json("GET", "/api/list?path=" + url_encode(parent) + "&token=" + url_encode(tok), listing) && listing.has("items")) {
                    for (const auto& it : listing["items"].arr) {
                        if (it.get_str("name") == base && !it.get_bool("is_dir")) { found = it.get_int("size"); break; }
                    }
                }
                send_line(found >= 0 ? ("213 " + std::to_string(found)) : "550 File not found");
            } else if (cmd == "RETR") {
                if (pasv_srv == INVALID_SOCK) { send_line("425 Use PASV first"); continue; }
                std::string a_path = virt_to_android(cwd, arg);
                sock_t ps = connect_phone_socket(60000);
                if (ps == INVALID_SOCK) { close_pasv(); send_line("550 Phone not connected"); continue; }
                send_line("150 Downloading from phone");
                sock_t dc = accept(pasv_srv, nullptr, nullptr);
                if (dc != INVALID_SOCK) {
                    std::string req = "GET /api/download?path=" + url_encode(a_path) + "&token=" + url_encode(tok) + " HTTP/1.1\r\nHost: phone\r\nConnection: close\r\n\r\n";
                    send_all(ps, req.data(), req.size());
                    std::string hdr;
                    char buf[65536];
                    bool body_started = false;
                    int n;
                    while ((n = static_cast<int>(::recv(ps, buf, sizeof(buf), 0))) > 0) {
                        if (!body_started) {
                            hdr.append(buf, static_cast<size_t>(n));
                            auto endp = hdr.find("\r\n\r\n");
                            if (endp != std::string::npos) {
                                body_started = true;
                                size_t body_off = endp + 4;
                                if (body_off < hdr.size()) send_all(dc, hdr.data() + body_off, hdr.size() - body_off);
                                hdr.clear();
                            }
                        } else {
                            if (!send_all(dc, buf, static_cast<size_t>(n))) break;
                        }
                    }
                    sock_close(dc);
                    send_line("226 Transfer complete");
                } else {
                    send_line("426 Connection error");
                }
                sock_close(ps);
                close_pasv();
            } else if (cmd == "STOR") {
                // ZERO-RAM-SPIKE STREAMING UPLOAD: Spool to temp file on disk, stream 256 KB chunks to phone!
                if (pasv_srv == INVALID_SOCK) { send_line("425 Use PASV first"); continue; }
                std::string a_path = virt_to_android(cwd, arg);
                auto slash = a_path.rfind('/');
                std::string parent = (slash != std::string::npos) ? a_path.substr(0, slash) : a_path;
                std::string fname = (slash != std::string::npos) ? a_path.substr(slash + 1) : a_path;
                send_line("150 Uploading to phone (streaming)");
                sock_t dc = accept(pasv_srv, nullptr, nullptr);
                if (dc != INVALID_SOCK) {
                    auto tmp_path = std::filesystem::temp_directory_path() / ("syncora_ftp_" + random_hex(6) + ".tmp");
                    uint64_t total_bytes = 0;
                    {
                        std::ofstream out_f(tmp_path, std::ios::binary);
                        std::vector<char> buf(262144);
                        int n;
                        while ((n = static_cast<int>(::recv(dc, buf.data(), static_cast<int>(buf.size()), 0))) > 0) {
                            out_f.write(buf.data(), n);
                            total_bytes += static_cast<uint64_t>(n);
                        }
                    }
                    sock_close(dc);
                    sock_t ps = connect_phone_socket(600000);
                    bool ok = false;
                    if (ps != INVALID_SOCK) {
                        std::string req = "POST /api/upload?path=" + url_encode(parent) + "&filename=" + url_encode(fname) +
                                          "&token=" + url_encode(tok) + " HTTP/1.1\r\nHost: phone\r\nContent-Length: " +
                                          std::to_string(total_bytes) + "\r\nConnection: close\r\n\r\n";
                        ok = send_all(ps, req.data(), req.size());
                        if (ok) {
                            std::ifstream in_f(tmp_path, std::ios::binary);
                            std::vector<char> buf(262144);
                            while (in_f && ok) {
                                in_f.read(buf.data(), static_cast<std::streamsize>(buf.size()));
                                auto got = in_f.gcount();
                                if (got > 0) ok = send_all(ps, buf.data(), static_cast<size_t>(got));
                            }
                        }
                        char resp_buf[512];
                        ::recv(ps, resp_buf, sizeof(resp_buf), 0);
                        sock_close(ps);
                    }
                    std::error_code ec;
                    std::filesystem::remove(tmp_path, ec);
                    send_line(ok ? "226 Upload complete" : "550 Upload failed");
                } else {
                    send_line("426 Data connection failed");
                }
                close_pasv();
            } else if (cmd == "MKD" || cmd == "XMKD") {
                std::string a_path = virt_to_android(cwd, arg);
                auto slash = a_path.rfind('/');
                std::string parent = (slash != std::string::npos) ? a_path.substr(0, slash) : a_path;
                std::string nm = (slash != std::string::npos) ? a_path.substr(slash + 1) : a_path;
                Json r;
                bool ok = phone_http_json("POST", "/api/mkdir?path=" + url_encode(parent) + "&name=" + url_encode(nm) + "&token=" + url_encode(tok), r) && r.get_bool("ok");
                send_line(ok ? ("257 \"" + arg + "\" created") : "550 Mkdir failed");
            } else if (cmd == "DELE" || cmd == "RMD" || cmd == "XRMD") {
                std::string a_path = virt_to_android(cwd, arg);
                Json r;
                bool ok = phone_http_json("POST", "/api/delete?path=" + url_encode(a_path) + "&token=" + url_encode(tok), r) && r.get_bool("ok");
                send_line(ok ? "250 Deleted" : "550 Delete failed");
            } else if (cmd == "RNFR") {
                rename_from = virt_to_android(cwd, arg);
                send_line("350 Ready for RNTO");
            } else if (cmd == "RNTO") {
                std::string nn = std::filesystem::path(arg).filename().string();
                Json r;
                bool ok = !rename_from.empty() && phone_http_json("POST", "/api/rename?path=" + url_encode(rename_from) + "&new_name=" + url_encode(nn) + "&token=" + url_encode(tok), r) && r.get_bool("ok");
                rename_from.clear();
                send_line(ok ? "250 Renamed" : "550 Rename failed");
            } else {
                send_line("502 Command not implemented");
            }
        }
        close_pasv();
        sock_close(ctrl);
    }

public:
    explicit PhoneFTPBridge(int port = 2121) : port_(port) {}
    ~PhoneFTPBridge() { stop(); }

    int port() const { return port_; }

    void set_target(const std::string& url, const std::string& token, const std::string& name) {
        std::lock_guard<std::mutex> lk(target_mu_);
        parse_url_host_port(url, phone_host_, phone_port_);
        phone_token_ = token;
        if (!name.empty()) phone_name_ = name;
    }

    void clear_target() {
        std::lock_guard<std::mutex> lk(target_mu_);
        phone_host_.clear();
        phone_token_.clear();
    }

    void start() {
        if (running_.exchange(true)) return;
        listen_sock_ = socket(AF_INET, SOCK_STREAM, 0);
        if (listen_sock_ == INVALID_SOCK) { running_ = false; return; }
        int reuse = 1;
        setsockopt(listen_sock_, SOL_SOCKET, SO_REUSEADDR, reinterpret_cast<const char*>(&reuse), sizeof(reuse));
        sockaddr_in addr{};
        addr.sin_family = AF_INET;
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        addr.sin_port = htons(static_cast<uint16_t>(port_));
        if (bind(listen_sock_, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0 || listen(listen_sock_, 8) != 0) {
            #ifdef _WIN32
        shutdown(listen_sock_, SD_BOTH);
#else
        shutdown(listen_sock_, SHUT_RDWR);
#endif
        sock_close(listen_sock_); listen_sock_ = INVALID_SOCK; running_ = false; return;
        }
        accept_thread_ = std::thread([this]() {
            while (running_) {
                sock_t c = accept(listen_sock_, nullptr, nullptr);
                if (c == INVALID_SOCK) break;
                std::thread(&PhoneFTPBridge::handle_client, this, c).detach();
            }
        });
    }

    void stop() {
        if (!running_.exchange(false)) return;
        #ifdef _WIN32
        shutdown(listen_sock_, SD_BOTH);
#else
        shutdown(listen_sock_, SHUT_RDWR);
#endif
        sock_close(listen_sock_);
        listen_sock_ = INVALID_SOCK;
        if (accept_thread_.joinable()) accept_thread_.join();
    }
};

} // namespace syncora
