#pragma once
// Syncora v2.0 (C++17) — Audio/Video Bridge (Virtual Camera + Virtual Mic + Phone Mirror)
// Features:
//  - Front/Back Camera JPEG buffers + Shared Memory feed for native C++ SyncoraVirtualCam.dll
//  - Silent Virtual Mic (VB-Cable) + Optional Speaker Monitor + Mic Gain (0.5x-3.0x) + Mute + Noise Gate
//  - Capped WAV Recorder (max 30 MB so RAM never overflows)
//  - Phone Mirror live JPEG buffer

#include "json_util.hpp"
#include "platform_os.hpp"
#include <algorithm>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

namespace syncora {

class AVBridge {
    static constexpr size_t MAX_WAV_BYTES = 30 * 1024 * 1024; // 30 MB cap (~15 min @ 16kHz 16-bit mono)

    mutable std::mutex mu_;
    std::condition_variable cam_cv_;
    std::condition_variable mirror_cv_;

    std::vector<uint8_t> latest_cam_;
    std::vector<uint8_t> front_cam_;
    std::vector<uint8_t> back_cam_;
    std::vector<uint8_t> mirror_jpeg_;

    double last_cam_ts_ = 0.0, last_front_ts_ = 0.0, last_back_ts_ = 0.0;
    double last_mic_ts_ = 0.0, last_mirror_ts_ = 0.0;
    double cam_fps_ = 0.0;
    std::string cam_facing_ = "front";

    bool cam_active_ = false;
    bool mic_active_ = false;
    bool mic_monitor_ = false;
    bool mic_muted_ = false;
    double mic_gain_ = 1.0;
    bool mic_recording_ = false;
    int mic_level_ = 0;
    int rec_sr_ = 16000;
    std::vector<uint8_t> rec_pcm_;
    std::vector<uint8_t> last_wav_;

    PlatformAV pav_;

    static double now_sec() {
        using namespace std::chrono;
        return duration<double>(steady_clock::now().time_since_epoch()).count();
    }

    static std::vector<uint8_t> build_wav(const std::vector<uint8_t>& pcm, int sr) {
        std::vector<uint8_t> wav;
        uint32_t data_sz = static_cast<uint32_t>(pcm.size());
        uint32_t riff_sz = 36 + data_sz;
        uint32_t byte_rate = static_cast<uint32_t>(sr) * 2;
        wav.reserve(44 + data_sz);
        auto push_str = [&](const char* s) { wav.insert(wav.end(), s, s + 4); };
        auto push_u32 = [&](uint32_t v) { for (int i = 0; i < 4; ++i) wav.push_back(static_cast<uint8_t>((v >> (i * 8)) & 0xFF)); };
        auto push_u16 = [&](uint16_t v) { wav.push_back(static_cast<uint8_t>(v & 0xFF)); wav.push_back(static_cast<uint8_t>((v >> 8) & 0xFF)); };
        push_str("RIFF"); push_u32(riff_sz); push_str("WAVE");
        push_str("fmt "); push_u32(16); push_u16(1); push_u16(1);
        push_u32(static_cast<uint32_t>(sr)); push_u32(byte_rate); push_u16(2); push_u16(16);
        push_str("data"); push_u32(data_sz);
        wav.insert(wav.end(), pcm.begin(), pcm.end());
        return wav;
    }

public:
    void push_camera_frame(const std::vector<uint8_t>& jpeg, const std::string& facing) {
        if (jpeg.empty()) return;
        bool is_back = false;
        {
            std::lock_guard<std::mutex> lk(mu_);
            if (facing == "front" || facing == "back") cam_facing_ = facing;
            is_back = (cam_facing_ == "back");
            double t = now_sec();
            if (last_cam_ts_ > 0.0) {
                double dt = std::max(0.01, t - last_cam_ts_);
                cam_fps_ = 0.8 * cam_fps_ + 0.2 * (1.0 / dt);
            }
            last_cam_ts_ = t;
            cam_active_ = true;
            latest_cam_ = jpeg;
            if (is_back) { back_cam_ = jpeg; last_back_ts_ = t; }
            else         { front_cam_ = jpeg; last_front_ts_ = t; }
        }
        cam_cv_.notify_all();
        pav_.push_vcam_jpeg(jpeg, is_back);
    }

    int push_mic_pcm(const uint8_t* data, size_t len, int sr = 16000) {
        if (!data || len < 2) return 0;
        size_t n = len / 2;
        std::vector<int16_t> samples(n);
        std::memcpy(samples.data(), data, n * 2);

        bool monitor = false;
        bool muted = false;
        double gain = 1.0;
        {
            std::lock_guard<std::mutex> lk(mu_);
            monitor = mic_monitor_;
            muted = mic_muted_;
            gain = mic_gain_;
        }

        double sum_sq = 0.0;
        for (size_t i = 0; i < n; ++i) {
            double v = muted ? 0.0 : (static_cast<double>(samples[i]) * gain);
            v = std::clamp(v, -32768.0, 32767.0);
            samples[i] = static_cast<int16_t>(v);
            sum_sq += v * v;
        }
        double rms = std::sqrt(sum_sq / static_cast<double>(std::max<size_t>(1, n)));
        // Gentle noise gate for tiny floor hiss
        if (rms < 45.0) {
            std::fill(samples.begin(), samples.end(), 0);
            rms = 0.0;
        }
        int lvl = std::min(100, static_cast<int>((rms / 12000.0) * 100.0));

        {
            std::lock_guard<std::mutex> lk(mu_);
            last_mic_ts_ = now_sec();
            mic_active_ = true;
            mic_level_ = lvl;
            rec_sr_ = sr;
            if (mic_recording_ && rec_pcm_.size() + n * 2 <= MAX_WAV_BYTES) {
                const uint8_t* bp = reinterpret_cast<const uint8_t*>(samples.data());
                rec_pcm_.insert(rec_pcm_.end(), bp, bp + n * 2);
            }
        }
        pav_.play_mic_pcm(samples.data(), n, sr, monitor);
        return lvl;
    }

    void push_mirror_frame(const std::vector<uint8_t>& jpeg) {
        if (jpeg.empty()) return;
        {
            std::lock_guard<std::mutex> lk(mu_);
            mirror_jpeg_ = jpeg;
            last_mirror_ts_ = now_sec();
        }
        mirror_cv_.notify_all();
    }

    void set_mic_monitor(bool on) {
        std::lock_guard<std::mutex> lk(mu_);
        mic_monitor_ = on;
    }

    void set_mic_settings(double gain, bool muted) {
        std::lock_guard<std::mutex> lk(mu_);
        mic_gain_ = std::clamp(gain, 0.25, 3.0);
        mic_muted_ = muted;
    }

    Json set_mic_recording(bool on) {
        std::lock_guard<std::mutex> lk(mu_);
        if (on) {
            rec_pcm_.clear();
            mic_recording_ = true;
        } else if (mic_recording_) {
            mic_recording_ = false;
            last_wav_ = build_wav(rec_pcm_, rec_sr_);
            rec_pcm_.clear();
        }
        Json j = Json::object();
        j["ok"] = true;
        j["recording"] = mic_recording_;
        j["has_wav"] = !last_wav_.empty();
        j["wav_bytes"] = static_cast<int64_t>(last_wav_.size());
        return j;
    }

    std::vector<uint8_t> get_last_wav() const {
        std::lock_guard<std::mutex> lk(mu_);
        return last_wav_;
    }

    void stop_camera(const std::string& facing = "all") {
        std::lock_guard<std::mutex> lk(mu_);
        if (facing == "front") {
            front_cam_.clear(); last_front_ts_ = 0.0;
            if (now_sec() - last_back_ts_ >= 4.0) cam_active_ = false;
        } else if (facing == "back") {
            back_cam_.clear(); last_back_ts_ = 0.0;
            if (now_sec() - last_front_ts_ >= 4.0) cam_active_ = false;
        } else {
            cam_active_ = false; front_cam_.clear(); back_cam_.clear(); latest_cam_.clear();
            last_front_ts_ = last_back_ts_ = last_cam_ts_ = 0.0; cam_fps_ = 0.0;
        }
    }

    void stop_mic() {
        {
            std::lock_guard<std::mutex> lk(mu_);
            mic_active_ = false;
            mic_monitor_ = false;
            mic_level_ = 0;
        }
        pav_.stop_mic();
    }

    bool is_mirror_live() const {
        std::lock_guard<std::mutex> lk(mu_);
        return !mirror_jpeg_.empty() && (now_sec() - last_mirror_ts_ < 4.0);
    }

    std::vector<uint8_t> wait_cam_frame(const std::string& facing, int timeout_ms = 1500) {
        std::unique_lock<std::mutex> lk(mu_);
        cam_cv_.wait_for(lk, std::chrono::milliseconds(timeout_ms));
        if (facing == "front" && !front_cam_.empty()) return front_cam_;
        if (facing == "back" && !back_cam_.empty()) return back_cam_;
        return latest_cam_;
    }

    std::vector<uint8_t> wait_mirror_frame(int timeout_ms = 1500) {
        std::unique_lock<std::mutex> lk(mu_);
        mirror_cv_.wait_for(lk, std::chrono::milliseconds(timeout_ms));
        return mirror_jpeg_;
    }

    Json get_status() const {
        std::lock_guard<std::mutex> lk(mu_);
        double t = now_sec();
        bool f_live = !front_cam_.empty() && (t - last_front_ts_ < 4.0);
        bool b_live = !back_cam_.empty() && (t - last_back_ts_ < 4.0);
        bool c_live = cam_active_ && (t - last_cam_ts_ < 4.0);
        bool m_live = mic_active_ && (t - last_mic_ts_ < 3.0);
        Json j = Json::object();
        j["cam_live"] = c_live;
        j["cam_active"] = cam_active_;
        j["cam_facing"] = cam_facing_;
        j["front_live"] = f_live;
        j["back_live"] = b_live;
        j["cam_fps"] = std::round(cam_fps_ * 10.0) / 10.0;
        j["mic_live"] = m_live;
        j["mic_level"] = m_live ? mic_level_ : 0;
        j["mic_monitor"] = mic_monitor_;
        j["mic_muted"] = mic_muted_;
        j["mic_gain"] = mic_gain_;
        j["mic_recording"] = mic_recording_;
        j["has_wav"] = !last_wav_.empty();
        j["vcam_device"] = "Syncora Native Virtual Cam (Shared Memory)";
        j["vmic_device"] = pav_.vmic_device_name();
        return j;
    }
};

} // namespace syncora
