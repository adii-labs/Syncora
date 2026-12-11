#pragma once
// Syncora v2.0 (C++17) — SHA-1, Base64, URL Codec, Secure Random, & Native QR SVG Generator
// Zero external dependencies!

#include <array>
#include <cstdint>
#include <cstring>
#include <map>
#include <random>
#include <sstream>
#include <string>
#include <vector>

namespace syncora {

// ---------------- Constant-Time Compare ----------------
inline bool ct_equal(const std::string& a, const std::string& b) {
    if (a.size() != b.size() || a.empty()) return false;
    unsigned char diff = 0;
    for (size_t i = 0; i < a.size(); ++i) {
        diff |= static_cast<unsigned char>(a[i] ^ b[i]);
    }
    return diff == 0;
}

// ---------------- Secure Random ----------------
inline std::string random_token(size_t len = 22) {
    static const char alphabet[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    std::random_device rd;
    std::mt19937_64 gen(rd());
    std::uniform_int_distribution<size_t> dist(0, sizeof(alphabet) - 2);
    std::string out;
    out.reserve(len);
    for (size_t i = 0; i < len; ++i) out.push_back(alphabet[dist(gen)]);
    return out;
}

inline std::string random_digits(size_t len = 6) {
    std::random_device rd;
    std::mt19937_64 gen(rd());
    std::uniform_int_distribution<int> dist(0, 9);
    std::string out;
    out.reserve(len);
    for (size_t i = 0; i < len; ++i) out.push_back(static_cast<char>('0' + dist(gen)));
    return out;
}

inline std::string random_hex(size_t bytes = 8) {
    static const char hex[] = "0123456789abcdef";
    std::random_device rd;
    std::mt19937_64 gen(rd());
    std::uniform_int_distribution<int> dist(0, 255);
    std::string out;
    out.reserve(bytes * 2);
    for (size_t i = 0; i < bytes; ++i) {
        int v = dist(gen);
        out.push_back(hex[(v >> 4) & 0xF]);
        out.push_back(hex[v & 0xF]);
    }
    return out;
}

// ---------------- SHA-1 (RFC 3174, for WebSocket Handshake) ----------------
inline std::array<uint8_t, 20> sha1(const std::string& data) {
    uint32_t h0 = 0x67452301, h1 = 0xEFCDAB89, h2 = 0x98BADCFE, h3 = 0x10325476, h4 = 0xC3D2E1F0;
    std::vector<uint8_t> msg(data.begin(), data.end());
    uint64_t bit_len = static_cast<uint64_t>(msg.size()) * 8ULL;
    msg.push_back(0x80);
    while ((msg.size() % 64) != 56) msg.push_back(0x00);
    for (int i = 7; i >= 0; --i) msg.push_back(static_cast<uint8_t>((bit_len >> (i * 8)) & 0xFF));

    auto rol = [](uint32_t v, int b) { return (v << b) | (v >> (32 - b)); };

    for (size_t chunk = 0; chunk < msg.size(); chunk += 64) {
        uint32_t w[80];
        for (int i = 0; i < 16; ++i) {
            w[i] = (static_cast<uint32_t>(msg[chunk + i * 4]) << 24) |
                   (static_cast<uint32_t>(msg[chunk + i * 4 + 1]) << 16) |
                   (static_cast<uint32_t>(msg[chunk + i * 4 + 2]) << 8) |
                   (static_cast<uint32_t>(msg[chunk + i * 4 + 3]));
        }
        for (int i = 16; i < 80; ++i) w[i] = rol(w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16], 1);

        uint32_t a = h0, b = h1, c = h2, d = h3, e = h4;
        for (int i = 0; i < 80; ++i) {
            uint32_t f, k;
            if (i < 20)      { f = (b & c) | ((~b) & d); k = 0x5A827999; }
            else if (i < 40) { f = b ^ c ^ d;            k = 0x6ED9EBA1; }
            else if (i < 60) { f = (b & c) | (b & d) | (c & d); k = 0x8F1BBCDC; }
            else             { f = b ^ c ^ d;            k = 0xCA62C1D6; }
            uint32_t temp = rol(a, 5) + f + e + k + w[i];
            e = d; d = c; c = rol(b, 30); b = a; a = temp;
        }
        h0 += a; h1 += b; h2 += c; h3 += d; h4 += e;
    }

    std::array<uint8_t, 20> out{};
    uint32_t hs[5] = {h0, h1, h2, h3, h4};
    for (int i = 0; i < 5; ++i) {
        out[i * 4 + 0] = static_cast<uint8_t>((hs[i] >> 24) & 0xFF);
        out[i * 4 + 1] = static_cast<uint8_t>((hs[i] >> 16) & 0xFF);
        out[i * 4 + 2] = static_cast<uint8_t>((hs[i] >> 8) & 0xFF);
        out[i * 4 + 3] = static_cast<uint8_t>(hs[i] & 0xFF);
    }
    return out;
}

// ---------------- Base64 ----------------
inline std::string base64_encode(const uint8_t* data, size_t len) {
    static const char tbl[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string out;
    out.reserve(((len + 2) / 3) * 4);
    for (size_t i = 0; i < len; i += 3) {
        uint32_t v = static_cast<uint32_t>(data[i]) << 16;
        if (i + 1 < len) v |= static_cast<uint32_t>(data[i + 1]) << 8;
        if (i + 2 < len) v |= static_cast<uint32_t>(data[i + 2]);
        out.push_back(tbl[(v >> 18) & 0x3F]);
        out.push_back(tbl[(v >> 12) & 0x3F]);
        out.push_back(i + 1 < len ? tbl[(v >> 6) & 0x3F] : '=');
        out.push_back(i + 2 < len ? tbl[v & 0x3F] : '=');
    }
    return out;
}

inline std::string ws_accept_key(const std::string& client_key) {
    auto digest = sha1(client_key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11");
    return base64_encode(digest.data(), digest.size());
}

// ---------------- URL Codec & Query Parsing ----------------
inline std::string url_decode(const std::string& in) {
    std::string out;
    out.reserve(in.size());
    for (size_t i = 0; i < in.size(); ++i) {
        if (in[i] == '%' && i + 2 < in.size()) {
            auto hexv = [](char c) -> int {
                if (c >= '0' && c <= '9') return c - '0';
                if (c >= 'a' && c <= 'f') return c - 'a' + 10;
                if (c >= 'A' && c <= 'F') return c - 'A' + 10;
                return -1;
            };
            int hi = hexv(in[i + 1]), lo = hexv(in[i + 2]);
            if (hi >= 0 && lo >= 0) {
                out.push_back(static_cast<char>((hi << 4) | lo));
                i += 2;
                continue;
            }
        } else if (in[i] == '+') {
            out.push_back(' ');
            continue;
        }
        out.push_back(in[i]);
    }
    return out;
}

inline std::string url_encode(const std::string& in) {
    static const char hex[] = "0123456789ABCDEF";
    std::string out;
    out.reserve(in.size() * 2);
    for (unsigned char c : in) {
        if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
            c == '-' || c == '_' || c == '.' || c == '~') {
            out.push_back(static_cast<char>(c));
        } else {
            out.push_back('%');
            out.push_back(hex[(c >> 4) & 0xF]);
            out.push_back(hex[c & 0xF]);
        }
    }
    return out;
}

inline std::map<std::string, std::string> parse_query(const std::string& qs) {
    std::map<std::string, std::string> res;
    size_t start = 0;
    while (start < qs.size()) {
        size_t amp = qs.find('&', start);
        if (amp == std::string::npos) amp = qs.size();
        std::string pair = qs.substr(start, amp - start);
        size_t eq = pair.find('=');
        if (eq != std::string::npos) {
            res[url_decode(pair.substr(0, eq))] = url_decode(pair.substr(eq + 1));
        } else if (!pair.empty()) {
            res[url_decode(pair)] = "";
        }
        start = amp + 1;
    }
    return res;
}

// ---------------- Pure C++17 QR Code (ECC-L, Byte Mode, Versions 1-6) ----------------
namespace qr_detail {
inline uint8_t gf_mul(uint8_t x, uint8_t y) {
    uint8_t z = 0;
    for (int i = 7; i >= 0; --i) {
        z = static_cast<uint8_t>((z << 1) ^ ((z >> 7) * 0x11D));
        if ((y >> i) & 1) z ^= x;
    }
    return z;
}

inline std::vector<uint8_t> rs_gen_poly(int degree) {
    std::vector<uint8_t> poly = {1};
    uint8_t root = 1;
    for (int i = 0; i < degree; ++i) {
        std::vector<uint8_t> next(poly.size() + 1, 0);
        for (size_t j = 0; j < poly.size(); ++j) {
            next[j] ^= poly[j];
            next[j + 1] ^= gf_mul(poly[j], root);
        }
        poly = std::move(next);
        root = gf_mul(root, 2);
    }
    return poly;
}

inline std::vector<uint8_t> rs_compute(const std::vector<uint8_t>& data, int ecc_len) {
    auto gen = rs_gen_poly(ecc_len);
    std::vector<uint8_t> rem(ecc_len, 0);
    for (uint8_t b : data) {
        uint8_t factor = b ^ rem[0];
        rem.erase(rem.begin());
        rem.push_back(0);
        for (int i = 0; i < ecc_len; ++i) rem[i] ^= gf_mul(gen[i + 1], factor);
    }
    return rem;
}
} // namespace qr_detail

inline std::string make_qr_svg(const std::string& text, const std::string& fg = "#0a0f1f", const std::string& bg = "#ffffff") {
    // Version table (ECC-L, 1 block for V1-V5, 2 blocks for V6): {ver, data_codewords, ecc_per_block, blocks, align_pos}
    struct VerInfo { int ver; int data_cw; int ecc_cw; int blocks; int align; };
    static const VerInfo VERS[] = {
        {1, 19,  7, 1, 0},
        {2, 34, 10, 1, 18},
        {3, 55, 15, 1, 22},
        {4, 80, 20, 1, 26},
        {5, 108, 26, 1, 30},
        {6, 136, 18, 2, 34},
    };
    const VerInfo* vi = &VERS[5];
    for (const auto& v : VERS) {
        if (static_cast<int>(text.size()) + 2 <= v.data_cw) { vi = &v; break; }
    }
    int ver = vi->ver;
    int sz = ver * 4 + 17;

    // Build bitstream (Byte mode 0100 + 8-bit length + bytes + terminator + pad)
    std::vector<uint8_t> bits;
    auto push_bits = [&](uint32_t val, int n) {
        for (int i = n - 1; i >= 0; --i) bits.push_back(static_cast<uint8_t>((val >> i) & 1));
    };
    push_bits(0x4, 4);
    size_t pay_len = std::min(text.size(), static_cast<size_t>(vi->data_cw - 2));
    push_bits(static_cast<uint32_t>(pay_len), 8);
    for (size_t i = 0; i < pay_len; ++i) push_bits(static_cast<uint8_t>(text[i]), 8);
    int cap_bits = vi->data_cw * 8;
    for (int i = 0; i < 4 && static_cast<int>(bits.size()) < cap_bits; ++i) bits.push_back(0);
    while (bits.size() % 8 != 0) bits.push_back(0);
    std::vector<uint8_t> codewords;
    for (size_t i = 0; i < bits.size(); i += 8) {
        uint8_t b = 0;
        for (int j = 0; j < 8; ++j) b = static_cast<uint8_t>((b << 1) | bits[i + j]);
        codewords.push_back(b);
    }
    static const uint8_t PADS[2] = {0xEC, 0x11};
    int pad_i = 0;
    while (static_cast<int>(codewords.size()) < vi->data_cw) {
        codewords.push_back(PADS[pad_i++ & 1]);
    }

    // Interleave blocks + RS ECC
    int blk_data = vi->data_cw / vi->blocks;
    std::vector<std::vector<uint8_t>> dblocks, eblocks;
    for (int b = 0; b < vi->blocks; ++b) {
        std::vector<uint8_t> db(codewords.begin() + b * blk_data, codewords.begin() + (b + 1) * blk_data);
        eblocks.push_back(qr_detail::rs_compute(db, vi->ecc_cw));
        dblocks.push_back(std::move(db));
    }
    std::vector<uint8_t> final_cw;
    for (int i = 0; i < blk_data; ++i)
        for (int b = 0; b < vi->blocks; ++b) final_cw.push_back(dblocks[b][i]);
    for (int i = 0; i < vi->ecc_cw; ++i)
        for (int b = 0; b < vi->blocks; ++b) final_cw.push_back(eblocks[b][i]);

    std::vector<std::vector<uint8_t>> mat(sz, std::vector<uint8_t>(sz, 0));
    std::vector<std::vector<bool>> func(sz, std::vector<bool>(sz, false));

    auto set_func = [&](int r, int c, uint8_t v) {
        if (r >= 0 && r < sz && c >= 0 && c < sz) { mat[r][c] = v; func[r][c] = true; }
    };
    auto draw_finder = [&](int r0, int c0) {
        for (int dr = -1; dr <= 7; ++dr) {
            for (int dc = -1; dc <= 7; ++dc) {
                int r = r0 + dr, c = c0 + dc;
                if (r < 0 || r >= sz || c < 0 || c >= sz) continue;
                bool dark = (dr >= 0 && dr <= 6 && dc >= 0 && dc <= 6) &&
                            (dr == 0 || dr == 6 || dc == 0 || dc == 6 || (dr >= 2 && dr <= 4 && dc >= 2 && dc <= 4));
                set_func(r, c, dark ? 1 : 0);
            }
        }
    };
    draw_finder(0, 0);
    draw_finder(0, sz - 7);
    draw_finder(sz - 7, 0);

    for (int i = 8; i < sz - 8; ++i) {
        set_func(6, i, (i % 2 == 0) ? 1 : 0);
        set_func(i, 6, (i % 2 == 0) ? 1 : 0);
    }
    if (vi->align > 0) {
        int a = vi->align;
        for (int dr = -2; dr <= 2; ++dr)
            for (int dc = -2; dc <= 2; ++dc)
                set_func(a + dr, a + dc, (std::max(std::abs(dr), std::abs(dc)) != 1) ? 1 : 0);
    }
    set_func(4 * ver + 9, 8, 1);
    for (int i = 0; i < 9; ++i) { if (i != 6) { set_func(8, i, 0); set_func(i, 8, 0); } }
    for (int i = 0; i < 8; ++i) { set_func(8, sz - 1 - i, 0); set_func(sz - 1 - i, 8, 0); }

    // Place data bits (mask 0: (r + c) % 2 == 0)
    size_t bit_idx = 0;
    size_t total_bits = final_cw.size() * 8;
    bool upward = true;
    for (int right = sz - 1; right >= 1; right -= 2) {
        if (right == 6) right = 5;
        for (int v = 0; v < sz; ++v) {
            int r = upward ? (sz - 1 - v) : v;
            for (int j = 0; j < 2; ++j) {
                int c = right - j;
                if (func[r][c]) continue;
                uint8_t bit = 0;
                if (bit_idx < total_bits) {
                    bit = (final_cw[bit_idx >> 3] >> (7 - (bit_idx & 7))) & 1;
                    ++bit_idx;
                }
                if (((r + c) & 1) == 0) bit ^= 1;
                mat[r][c] = bit;
            }
        }
        upward = !upward;
    }

    // Format info for ECC-L (01) + Mask 0 (000) = 01000 -> 15-bit BCH + mask 101010000010010 = 0x77C4
    const uint16_t fmt = 0x77C4;
    for (int i = 0; i <= 5; ++i) mat[8][i] = (fmt >> (14 - i)) & 1;
    mat[8][7] = (fmt >> 8) & 1;
    mat[8][8] = (fmt >> 7) & 1;
    mat[7][8] = (fmt >> 6) & 1;
    for (int i = 9; i < 15; ++i) mat[14 - i][8] = (fmt >> (14 - i)) & 1;
    for (int i = 0; i < 8; ++i) mat[8][sz - 1 - i] = (fmt >> i) & 1;
    for (int i = 0; i < 7; ++i) mat[sz - 7 + i][8] = (fmt >> (14 - i)) & 1;

    int quiet = 2;
    int full = sz + quiet * 2;
    std::ostringstream svg;
    svg << "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 " << full << " " << full
        << "\" shape-rendering=\"crispEdges\">"
        << "<rect width=\"100%\" height=\"100%\" fill=\"" << bg << "\"/>"
        << "<path fill=\"" << fg << "\" d=\"";
    for (int r = 0; r < sz; ++r) {
        for (int c = 0; c < sz; ++c) {
            if (mat[r][c]) {
                svg << "M" << (c + quiet) << "," << (r + quiet) << "h1v1h-1z";
            }
        }
    }
    svg << "\"/></svg>";
    return svg.str();
}

} // namespace syncora
