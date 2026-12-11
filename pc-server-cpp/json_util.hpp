#pragma once
// Syncora v2.0 (C++17) — Zero-Dependency Lightweight JSON Parser & Serializer
// Strict parser: returns false on malformed JSON so server responds 400 Bad Request (never crashes).

#include <cctype>
#include <cmath>
#include <cstdint>
#include <iomanip>
#include <map>
#include <sstream>
#include <string>
#include <vector>

namespace syncora {

struct Json {
    enum Type { Null, Bool, Number, String, Array, Object };
    Type type = Null;
    bool b = false;
    double n = 0.0;
    std::string s;
    std::vector<Json> arr;
    std::map<std::string, Json> obj;

    Json() : type(Null) {}
    Json(std::nullptr_t) : type(Null) {}
    Json(bool v) : type(Bool), b(v) {}
    Json(int v) : type(Number), n(static_cast<double>(v)) {}
    Json(int64_t v) : type(Number), n(static_cast<double>(v)) {}
    Json(uint64_t v) : type(Number), n(static_cast<double>(v)) {}
    Json(double v) : type(Number), n(v) {}
    Json(const char* v) : type(String), s(v ? v : "") {}
    Json(std::string v) : type(String), s(std::move(v)) {}

    static Json array() { Json j; j.type = Array; return j; }
    static Json object() { Json j; j.type = Object; return j; }

    void push(Json v) {
        if (type != Array) type = Array;
        arr.push_back(std::move(v));
    }

    Json& operator[](const std::string& key) {
        if (type != Object) type = Object;
        return obj[key];
    }

    bool has(const std::string& key) const {
        return type == Object && obj.find(key) != obj.end();
    }

    std::string get_str(const std::string& key, const std::string& def = "") const {
        if (!has(key)) return def;
        const auto& v = obj.at(key);
        if (v.type == String) return v.s;
        if (v.type == Number) {
            if (std::floor(v.n) == v.n) return std::to_string(static_cast<int64_t>(v.n));
            return std::to_string(v.n);
        }
        if (v.type == Bool) return v.b ? "true" : "false";
        return def;
    }

    bool get_bool(const std::string& key, bool def = false) const {
        if (!has(key)) return def;
        const auto& v = obj.at(key);
        if (v.type == Bool) return v.b;
        if (v.type == Number) return v.n != 0.0;
        if (v.type == String) return v.s == "true" || v.s == "1";
        return def;
    }

    double get_num(const std::string& key, double def = 0.0) const {
        if (!has(key)) return def;
        const auto& v = obj.at(key);
        if (v.type == Number) return v.n;
        if (v.type == String) {
            try { return std::stod(v.s); } catch (...) { return def; }
        }
        return def;
    }

    int64_t get_int(const std::string& key, int64_t def = 0) const {
        return static_cast<int64_t>(get_num(key, static_cast<double>(def)));
    }

    static std::string escape_str(const std::string& in) {
        std::string out;
        out.reserve(in.size() + 8);
        out.push_back('"');
        for (unsigned char c : in) {
            switch (c) {
                case '"':  out += "\\\""; break;
                case '\\': out += "\\\\"; break;
                case '\b': out += "\\b"; break;
                case '\f': out += "\\f"; break;
                case '\n': out += "\\n"; break;
                case '\r': out += "\\r"; break;
                case '\t': out += "\\t"; break;
                default:
                    if (c < 0x20) {
                        char buf[8];
                        std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                        out += buf;
                    } else {
                        out.push_back(static_cast<char>(c));
                    }
            }
        }
        out.push_back('"');
        return out;
    }

    std::string dump() const {
        switch (type) {
            case Null: return "null";
            case Bool: return b ? "true" : "false";
            case Number: {
                if (std::isnan(n) || std::isinf(n)) return "0";
                if (std::floor(n) == n && std::fabs(n) < 9e15) {
                    return std::to_string(static_cast<int64_t>(n));
                }
                std::ostringstream oss;
                oss << std::setprecision(6) << n;
                return oss.str();
            }
            case String: return escape_str(s);
            case Array: {
                std::string out = "[";
                for (size_t i = 0; i < arr.size(); ++i) {
                    if (i) out.push_back(',');
                    out += arr[i].dump();
                }
                out.push_back(']');
                return out;
            }
            case Object: {
                std::string out = "{";
                bool first = true;
                for (const auto& kv : obj) {
                    if (!first) out.push_back(',');
                    first = false;
                    out += escape_str(kv.first);
                    out.push_back(':');
                    out += kv.second.dump();
                }
                out.push_back('}');
                return out;
            }
        }
        return "null";
    }
};

class JsonParser {
    const std::string& src_;
    size_t pos_ = 0;
    int depth_ = 0;

    void skip_ws() {
        while (pos_ < src_.size() && (src_[pos_] == ' ' || src_[pos_] == '\t' || src_[pos_] == '\r' || src_[pos_] == '\n'))
            ++pos_;
    }

    bool parse_hex4(uint32_t& val) {
        if (pos_ + 4 > src_.size()) return false;
        val = 0;
        for (int i = 0; i < 4; ++i) {
            char c = src_[pos_++];
            val <<= 4;
            if (c >= '0' && c <= '9') val |= (c - '0');
            else if (c >= 'a' && c <= 'f') val |= (c - 'a' + 10);
            else if (c >= 'A' && c <= 'F') val |= (c - 'A' + 10);
            else return false;
        }
        return true;
    }

    static void append_utf8(std::string& out, uint32_t cp) {
        if (cp <= 0x7F) {
            out.push_back(static_cast<char>(cp));
        } else if (cp <= 0x7FF) {
            out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else if (cp <= 0xFFFF) {
            out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else {
            out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        }
    }

    bool parse_string(std::string& out) {
        if (pos_ >= src_.size() || src_[pos_] != '"') return false;
        ++pos_;
        out.clear();
        while (pos_ < src_.size()) {
            char c = src_[pos_++];
            if (c == '"') return true;
            if (static_cast<unsigned char>(c) < 0x20) return false;
            if (c == '\\') {
                if (pos_ >= src_.size()) return false;
                char e = src_[pos_++];
                switch (e) {
                    case '"': out.push_back('"'); break;
                    case '\\': out.push_back('\\'); break;
                    case '/': out.push_back('/'); break;
                    case 'b': out.push_back('\b'); break;
                    case 'f': out.push_back('\f'); break;
                    case 'n': out.push_back('\n'); break;
                    case 'r': out.push_back('\r'); break;
                    case 't': out.push_back('\t'); break;
                    case 'u': {
                        uint32_t cp = 0;
                        if (!parse_hex4(cp)) return false;
                        if (cp >= 0xD800 && cp <= 0xDBFF && pos_ + 2 <= src_.size() && src_[pos_] == '\\' && src_[pos_ + 1] == 'u') {
                            pos_ += 2;
                            uint32_t lo = 0;
                            if (!parse_hex4(lo)) return false;
                            if (lo >= 0xDC00 && lo <= 0xDFFF) {
                                cp = 0x10000 + (((cp - 0xD800) << 10) | (lo - 0xDC00));
                            }
                        }
                        append_utf8(out, cp);
                        break;
                    }
                    default: return false;
                }
            } else {
                out.push_back(c);
            }
        }
        return false;
    }

    bool parse_value(Json& out) {
        if (++depth_ > 64) return false;
        skip_ws();
        if (pos_ >= src_.size()) return false;
        char c = src_[pos_];
        bool ok = false;
        if (c == '"') {
            out.type = Json::String;
            ok = parse_string(out.s);
        } else if (c == '{') {
            out = Json::object();
            ++pos_;
            skip_ws();
            if (pos_ < src_.size() && src_[pos_] == '}') { ++pos_; ok = true; }
            else {
                while (true) {
                    skip_ws();
                    std::string k;
                    if (!parse_string(k)) { ok = false; break; }
                    skip_ws();
                    if (pos_ >= src_.size() || src_[pos_] != ':') { ok = false; break; }
                    ++pos_;
                    Json v;
                    if (!parse_value(v)) { ok = false; break; }
                    out.obj[std::move(k)] = std::move(v);
                    skip_ws();
                    if (pos_ < src_.size() && src_[pos_] == ',') { ++pos_; continue; }
                    if (pos_ < src_.size() && src_[pos_] == '}') { ++pos_; ok = true; break; }
                    ok = false; break;
                }
            }
        } else if (c == '[') {
            out = Json::array();
            ++pos_;
            skip_ws();
            if (pos_ < src_.size() && src_[pos_] == ']') { ++pos_; ok = true; }
            else {
                while (true) {
                    Json v;
                    if (!parse_value(v)) { ok = false; break; }
                    out.arr.push_back(std::move(v));
                    skip_ws();
                    if (pos_ < src_.size() && src_[pos_] == ',') { ++pos_; continue; }
                    if (pos_ < src_.size() && src_[pos_] == ']') { ++pos_; ok = true; break; }
                    ok = false; break;
                }
            }
        } else if (src_.compare(pos_, 4, "true") == 0) {
            pos_ += 4; out = Json(true); ok = true;
        } else if (src_.compare(pos_, 5, "false") == 0) {
            pos_ += 5; out = Json(false); ok = true;
        } else if (src_.compare(pos_, 4, "null") == 0) {
            pos_ += 4; out = Json(nullptr); ok = true;
        } else if (c == '-' || (c >= '0' && c <= '9')) {
            size_t start = pos_;
            if (src_[pos_] == '-') ++pos_;
            if (pos_ >= src_.size() || !std::isdigit(static_cast<unsigned char>(src_[pos_]))) { --depth_; return false; }
            while (pos_ < src_.size() && std::isdigit(static_cast<unsigned char>(src_[pos_]))) ++pos_;
            if (pos_ < src_.size() && src_[pos_] == '.') {
                ++pos_;
                if (pos_ >= src_.size() || !std::isdigit(static_cast<unsigned char>(src_[pos_]))) { --depth_; return false; }
                while (pos_ < src_.size() && std::isdigit(static_cast<unsigned char>(src_[pos_]))) ++pos_;
            }
            if (pos_ < src_.size() && (src_[pos_] == 'e' || src_[pos_] == 'E')) {
                ++pos_;
                if (pos_ < src_.size() && (src_[pos_] == '+' || src_[pos_] == '-')) ++pos_;
                if (pos_ >= src_.size() || !std::isdigit(static_cast<unsigned char>(src_[pos_]))) { --depth_; return false; }
                while (pos_ < src_.size() && std::isdigit(static_cast<unsigned char>(src_[pos_]))) ++pos_;
            }
            try {
                out = Json(std::stod(src_.substr(start, pos_ - start)));
                ok = true;
            } catch (...) { ok = false; }
        }
        --depth_;
        return ok;
    }

public:
    explicit JsonParser(const std::string& src) : src_(src) {}
    bool parse(Json& out) {
        if (!parse_value(out)) return false;
        skip_ws();
        return pos_ == src_.size();
    }
};

inline bool parse_json(const std::string& s, Json& out) {
    if (s.empty()) { out = Json::object(); return true; }
    JsonParser p(s);
    return p.parse(out);
}

} // namespace syncora
