#pragma once
// Syncora v2.0 (C++17) — Full PC File Manager Engine
// Strictly enforces `enabled` flag (fixes PC File Access OFF bypass bug!) and safe path boundaries.

#include "json_util.hpp"
#include <algorithm>
#include <chrono>
#include <filesystem>
#include <fstream>
#include <mutex>
#include <string>
#include <vector>

#ifdef _WIN32
  #include <windows.h>
#endif

namespace syncora {

namespace fs = std::filesystem;

inline std::string guess_mime(const std::string& name) {
    auto dot = name.rfind('.');
    if (dot == std::string::npos) return "application/octet-stream";
    std::string ext = name.substr(dot);
    std::transform(ext.begin(), ext.end(), ext.begin(), [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
    static const std::map<std::string, std::string> m = {
        {".html", "text/html; charset=utf-8"}, {".htm", "text/html; charset=utf-8"},
        {".css", "text/css; charset=utf-8"}, {".js", "application/javascript; charset=utf-8"},
        {".json", "application/json; charset=utf-8"}, {".txt", "text/plain; charset=utf-8"},
        {".md", "text/plain; charset=utf-8"}, {".py", "text/plain; charset=utf-8"},
        {".cpp", "text/plain; charset=utf-8"}, {".h", "text/plain; charset=utf-8"},
        {".hpp", "text/plain; charset=utf-8"}, {".kt", "text/plain; charset=utf-8"},
        {".xml", "application/xml"}, {".svg", "image/svg+xml"},
        {".png", "image/png"}, {".jpg", "image/jpeg"}, {".jpeg", "image/jpeg"},
        {".webp", "image/webp"}, {".gif", "image/gif"}, {".ico", "image/x-icon"},
        {".mp4", "video/mp4"}, {".mkv", "video/x-matroska"}, {".webm", "video/webm"},
        {".avi", "video/x-msvideo"}, {".mov", "video/quicktime"},
        {".mp3", "audio/mpeg"}, {".wav", "audio/wav"}, {".flac", "audio/flac"},
        {".ogg", "audio/ogg"}, {".m4a", "audio/mp4"}, {".pdf", "application/pdf"},
        {".zip", "application/zip"}
    };
    auto it = m.find(ext);
    return it != m.end() ? it->second : "application/octet-stream";
}

inline std::string classify_kind(const std::string& name, bool is_dir) {
    if (is_dir) return "folder";
    std::string mime = guess_mime(name);
    if (mime.rfind("image/", 0) == 0) return "image";
    if (mime.rfind("video/", 0) == 0) return "video";
    if (mime.rfind("audio/", 0) == 0) return "audio";
    if (mime.rfind("text/", 0) == 0 || mime.find("json") != std::string::npos) return "text";
    if (mime == "application/pdf") return "pdf";
    return "file";
}

class FileManager {
    mutable std::mutex mu_;
    bool enabled_ = false;
    std::string scope_ = "all_drives"; // "all" | "user" | "custom"
    fs::path custom_root_;
    fs::path received_dir_;

    static fs::path get_home_dir() {
#ifdef _WIN32
        const char* p = std::getenv("USERPROFILE");
        return p ? fs::path(p) : fs::path("C:\\");
#else
        const char* p = std::getenv("HOME");
        return p ? fs::path(p) : fs::path("/");
#endif
    }

    static std::string safe_filename(const std::string& raw) {
        std::string nm = fs::path(raw).filename().string();
        for (char& c : nm) {
            if (c == '<' || c == '>' || c == ':' || c == '"' || c == '/' || c == '\\' || c == '|' || c == '?' || c == '*')
                c = '_';
        }
        return nm.empty() ? "upload.bin" : nm;
    }

    static int64_t to_unix_mtime(const fs::path& p) {
        std::error_code ec;
        auto ft = fs::last_write_time(p, ec);
        if (ec) return 0;
        auto sctp = std::chrono::time_point_cast<std::chrono::system_clock::duration>(
            ft - fs::file_time_type::clock::now() + std::chrono::system_clock::now());
        return std::chrono::duration_cast<std::chrono::seconds>(sctp.time_since_epoch()).count();
    }

    bool is_within(const fs::path& target, const fs::path& root) const {
        std::error_code ec;
        auto ct = fs::weakly_canonical(target, ec);
        auto cr = fs::weakly_canonical(root, ec);
        auto ts = ct.generic_string();
        auto rs = cr.generic_string();
#ifdef _WIN32
        std::transform(ts.begin(), ts.end(), ts.begin(), ::tolower);
        std::transform(rs.begin(), rs.end(), rs.begin(), ::tolower);
#endif
        if (rs.size() > 1 && rs.back() == '/') rs.pop_back();
        return ts == rs || (ts.size() > rs.size() && ts.rfind(rs + "/", 0) == 0);
    }

public:
    explicit FileManager(const fs::path& base_dir) {
        received_dir_ = base_dir / "Syncora_Received";
        custom_root_ = get_home_dir();
        std::error_code ec;
        fs::create_directories(received_dir_, ec);
    }

    bool is_enabled() const { std::lock_guard<std::mutex> lk(mu_); return enabled_; }

    Json get_settings() const {
        std::lock_guard<std::mutex> lk(mu_);
        Json j = Json::object();
        j["enabled"] = enabled_;
        j["pc_files_enabled"] = enabled_;
        j["scope"] = scope_;
        j["custom_root"] = custom_root_.string();
        j["received_dir"] = received_dir_.string();
        return j;
    }

    Json update_settings(const Json& data) {
        std::lock_guard<std::mutex> lk(mu_);
        if (data.has("pc_files_enabled")) enabled_ = data.get_bool("pc_files_enabled", enabled_);
        if (data.has("enabled")) enabled_ = data.get_bool("enabled", enabled_);
        if (data.has("scope")) {
            std::string sc = data.get_str("scope");
            if (sc == "all" || sc == "all_drives" || sc == "user" || sc == "custom") scope_ = (sc == "all" ? "all_drives" : sc);
        }
        if (data.has("custom_root")) {
            std::string cr = data.get_str("custom_root");
            if (!cr.empty()) custom_root_ = fs::path(cr);
        }
        Json j = Json::object();
        j["enabled"] = enabled_;
        j["pc_files_enabled"] = enabled_;
        j["scope"] = scope_;
        j["custom_root"] = custom_root_.string();
        return j;
    }

    // Strict path resolver: NEVER allows bypass when PC File Access is OFF!
    bool resolve_safe(const std::string& req_path, fs::path& out, std::string& err) const {
        std::lock_guard<std::mutex> lk(mu_);
        if (!enabled_) {
            err = "PC File Access is OFF. Enable it on Syncora PC Dashboard.";
            return false;
        }
        if (req_path.empty()) {
            out = (scope_ == "custom") ? custom_root_ : get_home_dir();
            return true;
        }
        std::error_code ec;
        fs::path target = fs::weakly_canonical(fs::path(req_path), ec);
        if (ec) { err = "Invalid path"; return false; }

        if (scope_ == "user" && !is_within(target, get_home_dir()) && !is_within(target, received_dir_)) {
            err = "Access denied outside User folder";
            return false;
        }
        if (scope_ == "custom" && !is_within(target, custom_root_) && !is_within(target, received_dir_)) {
            err = "Access denied outside Custom folder";
            return false;
        }
        out = target;
        return true;
    }

    Json list_directory(const std::string& req_path, bool show_hidden, const std::string& sort_by, const std::string& sort_order) const {
        Json resp = Json::object();
        if (!is_enabled()) {
            resp["enabled"] = false;
            resp["error"] = "PC File Access is OFF. Enable it on Syncora PC Dashboard.";
            resp["items"] = Json::array();
            return resp;
        }
        // Empty path in "all" scope -> return drives / quick roots
        std::string sc;
        { std::lock_guard<std::mutex> lk(mu_); sc = scope_; }

        if (req_path.empty() && (sc == "all" || sc == "all_drives")) {
            resp["enabled"] = true;
            resp["path"] = "";
            resp["parent"] = nullptr;
            Json items = Json::array();
#ifdef _WIN32
            DWORD mask = GetLogicalDrives();
            for (int i = 0; i < 26; ++i) {
                if (mask & (1u << i)) {
                    std::string drv = std::string(1, static_cast<char>('A' + i)) + ":\\";
                    Json it = Json::object();
                    it["name"] = drv;
                    it["path"] = drv;
                    it["is_dir"] = true;
                    it["kind"] = "drive";
                    it["size"] = 0;
                    items.push(it);
                }
            }
#else
            auto add_root = [&](const std::string& name, const fs::path& p) {
                if (fs::exists(p)) {
                    Json it = Json::object();
                    it["name"] = name; it["path"] = p.string(); it["is_dir"] = true; it["kind"] = "drive"; it["size"] = 0;
                    items.push(it);
                }
            };
            add_root("Home", get_home_dir());
            add_root("Syncora Received", received_dir_);
            add_root("Root (/)", fs::path("/"));
#endif
            resp["items"] = std::move(items);
            return resp;
        }

        fs::path dir;
        std::string err;
        if (!resolve_safe(req_path, dir, err)) {
            resp["enabled"] = is_enabled();
            resp["error"] = err;
            resp["items"] = Json::array();
            return resp;
        }
        if (!fs::exists(dir) || !fs::is_directory(dir)) {
            resp["enabled"] = true;
            resp["error"] = "Directory not found";
            resp["items"] = Json::array();
            return resp;
        }

        struct Entry { std::string name, path, kind; bool is_dir; int64_t size, mtime; };
        std::vector<Entry> entries;
        std::error_code ec;
        for (const auto& de : fs::directory_iterator(dir, fs::directory_options::skip_permission_denied, ec)) {
            std::string nm = de.path().filename().string();
            if (!show_hidden) {
                if (!nm.empty() && (nm[0] == '.' || nm[0] == '$')) continue;
#ifdef _WIN32
                DWORD attrs = GetFileAttributesW(de.path().c_str());
                if (attrs != INVALID_FILE_ATTRIBUTES && (attrs & (FILE_ATTRIBUTE_HIDDEN | FILE_ATTRIBUTE_SYSTEM))) continue;
#endif
            }
            bool is_d = de.is_directory(ec);
            int64_t sz = is_d ? 0 : static_cast<int64_t>(de.file_size(ec));
            if (ec) { sz = 0; ec.clear(); }
            entries.push_back({nm, de.path().string(), classify_kind(nm, is_d), is_d, sz, to_unix_mtime(de.path())});
            if (entries.size() >= 1500) break;
        }

        bool desc = (sort_order == "desc");
        std::sort(entries.begin(), entries.end(), [&](const Entry& a, const Entry& b) {
            if (a.is_dir != b.is_dir) return a.is_dir > b.is_dir;
            int cmp = 0;
            if (sort_by == "size") cmp = (a.size < b.size) ? -1 : (a.size > b.size ? 1 : 0);
            else if (sort_by == "mtime") cmp = (a.mtime < b.mtime) ? -1 : (a.mtime > b.mtime ? 1 : 0);
            else {
                std::string la = a.name, lb = b.name;
                std::transform(la.begin(), la.end(), la.begin(), ::tolower);
                std::transform(lb.begin(), lb.end(), lb.begin(), ::tolower);
                cmp = la.compare(lb);
            }
            return desc ? (cmp > 0) : (cmp < 0);
        });

        Json items = Json::array();
        for (const auto& e : entries) {
            Json it = Json::object();
            it["name"] = e.name; it["path"] = e.path; it["is_dir"] = e.is_dir;
            it["kind"] = e.kind; it["size"] = e.size; it["mtime"] = e.mtime;
            items.push(std::move(it));
        }

        resp["enabled"] = true;
        resp["path"] = dir.string();
        fs::path par = dir.parent_path();
        if (par == dir) resp["parent"] = (sc == "all" || sc == "all_drives") ? Json("") : Json(nullptr);
        else resp["parent"] = par.string();
        resp["items"] = std::move(items);
        return resp;
    }

    Json list_tree(const std::string& req_path) const {
        Json resp = Json::object();
        fs::path root;
        std::string err;
        if (!resolve_safe(req_path, root, err)) { resp["error"] = err; return resp; }
        Json dirs = Json::array();
        Json files = Json::array();
        std::error_code ec;
        for (const auto& de : fs::recursive_directory_iterator(root, fs::directory_options::skip_permission_denied, ec)) {
            auto rel = fs::relative(de.path(), root, ec).generic_string();
            if (ec || rel.empty()) { ec.clear(); continue; }
            if (de.is_directory(ec)) {
                dirs.push(rel);
            } else if (de.is_regular_file(ec)) {
                Json f = Json::object();
                f["rel"] = rel;
                f["relpath"] = rel;
                f["name"] = de.path().filename().string();
                f["path"] = de.path().string();
                f["size"] = static_cast<int64_t>(de.file_size(ec));
                files.push(std::move(f));
                if (files.arr.size() >= 3000) break;
            }
        }
        std::string rname = root.filename().string();
        if (rname.empty()) rname = "Folder";
        resp["ok"] = true;
        resp["root"] = root.string();
        resp["root_name"] = rname;
        resp["name"] = rname;
        resp["dirs"] = std::move(dirs);
        resp["files"] = std::move(files);
        return resp;
    }

    bool get_upload_dest(const std::string& req_path, const std::string& filename, const std::string& relpath, fs::path& dest, std::string& err) const {
        fs::path base;
        if (req_path.empty()) {
            std::lock_guard<std::mutex> lk(mu_);
            base = received_dir_;
        } else {
            if (!resolve_safe(req_path, base, err)) return false;
        }
        std::error_code ec;
        if (!relpath.empty()) {
            fs::path clean_rel;
            for (const auto& part : fs::path(relpath)) {
                std::string s = part.string();
                if (s == "." || s == ".." || s.empty()) continue;
                clean_rel /= safe_filename(s);
            }
            dest = base / clean_rel;
        } else {
            dest = base / safe_filename(filename);
        }
        fs::create_directories(dest.parent_path(), ec);
        return true;
    }

    bool mkdir_at(const std::string& req_path, const std::string& name, std::string& err) const {
        fs::path base;
        if (!resolve_safe(req_path, base, err)) return false;
        std::error_code ec;
        fs::create_directories(base / safe_filename(name), ec);
        if (ec) { err = ec.message(); return false; }
        return true;
    }

    bool rename_at(const std::string& req_path, const std::string& new_name, std::string& err) const {
        fs::path src;
        if (!resolve_safe(req_path, src, err)) return false;
        fs::path dst = src.parent_path() / safe_filename(new_name);
        std::error_code ec;
        fs::rename(src, dst, ec);
        if (ec) { err = ec.message(); return false; }
        return true;
    }

    bool delete_at(const std::string& req_path, std::string& err) const {
        fs::path target;
        if (!resolve_safe(req_path, target, err)) return false;
        std::error_code ec;
        fs::remove_all(target, ec);
        if (ec) { err = ec.message(); return false; }
        return true;
    }

    bool move_or_copy(const std::string& src_p, const std::string& dst_dir_p, bool is_copy, std::string& err) const {
        fs::path src, dst_dir;
        if (!resolve_safe(src_p, src, err) || !resolve_safe(dst_dir_p, dst_dir, err)) return false;
        fs::path dst = dst_dir / src.filename();
        std::error_code ec;
        if (is_copy) fs::copy(src, dst, fs::copy_options::recursive | fs::copy_options::overwrite_existing, ec);
        else fs::rename(src, dst, ec);
        if (ec) { err = ec.message(); return false; }
        return true;
    }
};

} // namespace syncora
