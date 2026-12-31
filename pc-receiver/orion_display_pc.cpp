// Standalone Windows PC / Laptop receiver for Orion Display Link.
// Connects over LAN / Phone Hotspot UDP, decodes H.264 + AAC via built-in Windows Media
// Foundation, renders via Direct3D 11 NV12 shader (with GDI fallback), and forwards mouse touch
// plus XInput controller state back to the Orion host phone. Zero external DLLs required.

#ifndef UNICODE
#define UNICODE
#endif
#ifndef _UNICODE
#define _UNICODE
#endif
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#define WINVER 0x0A00
#define _WIN32_WINNT 0x0A00

#include <winsock2.h>
#include <ws2tcpip.h>
#include <iphlpapi.h>
#include <windows.h>
#include <windowsx.h>
#include <commctrl.h>
#include <mmsystem.h>
#include <d3d11.h>
#include <dxgi.h>
#include <d3dcompiler.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mftransform.h>
#include <mferror.h>
#include <wmcodecdsp.h>
#include <codecapi.h>
#include <xinput.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <deque>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace {

constexpr uint16_t DEFAULT_STREAM_PORT = 47984;
constexpr uint16_t DISCOVERY_PORT = 47985;
constexpr uint8_t MAGIC_0 = 0x4F; // 'O'
constexpr uint8_t MAGIC_1 = 0x44; // 'D'
constexpr size_t HEADER_BYTES = 16;

constexpr uint8_t TYPE_HELLO = 1;
constexpr uint8_t TYPE_HELLO_ACK = 2;
constexpr uint8_t TYPE_VIDEO_FRAG = 3;
constexpr uint8_t TYPE_AUDIO_AAC = 4;
constexpr uint8_t TYPE_REQ_IDR = 5;
constexpr uint8_t TYPE_PING = 6;
constexpr uint8_t TYPE_PONG = 7;
constexpr uint8_t TYPE_BYE = 8;
constexpr uint8_t TYPE_TOUCH = 9;
constexpr uint8_t TYPE_DISCOVER_BEACON = 11;
constexpr uint8_t TYPE_DISCOVER_PROBE = 12;
constexpr uint8_t TYPE_GAMEPAD = 13;

constexpr uint8_t FLAG_KEY_FRAME = 1 << 0;
constexpr uint8_t FLAG_HAS_CONFIG = 1 << 1;

constexpr uint8_t TOUCH_DOWN = 0;
constexpr uint8_t TOUCH_MOVE = 1;
constexpr uint8_t TOUCH_UP = 2;

constexpr uint8_t DPAD_UP_BIT = 1 << 0;
constexpr uint8_t DPAD_RIGHT_BIT = 1 << 1;
constexpr uint8_t DPAD_DOWN_BIT = 1 << 2;
constexpr uint8_t DPAD_LEFT_BIT = 1 << 3;

constexpr UINT WM_APP_HOSTS = WM_APP + 1;
constexpr UINT WM_APP_STATUS = WM_APP + 2;
constexpr UINT WM_APP_STATE = WM_APP + 3;
constexpr UINT WM_APP_FRAME = WM_APP + 4;

enum CtrlId {
    ID_BTN_CONNECT = 1001,
    ID_BTN_ADB,
    ID_BTN_DISCONNECT,
    ID_BTN_FIT,
    ID_BTN_TOUCH,
    ID_BTN_MUTE,
    ID_BTN_FULLSCREEN,
    ID_BTN_SYNC,
    ID_BTN_SHARP,
    ID_BTN_COLOR,
    ID_LIST_HOSTS,
    ID_EDIT_IP,
    ID_EDIT_PIN,
};

uint64_t nowMs() {
    using namespace std::chrono;
    return static_cast<uint64_t>(duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count());
}

void writeU16BE(uint8_t* p, uint16_t v) {
    p[0] = static_cast<uint8_t>((v >> 8) & 0xFF);
    p[1] = static_cast<uint8_t>(v & 0xFF);
}

void writeU32BE(uint8_t* p, uint32_t v) {
    p[0] = static_cast<uint8_t>((v >> 24) & 0xFF);
    p[1] = static_cast<uint8_t>((v >> 16) & 0xFF);
    p[2] = static_cast<uint8_t>((v >> 8) & 0xFF);
    p[3] = static_cast<uint8_t>(v & 0xFF);
}

void writeU64BE(uint8_t* p, uint64_t v) {
    writeU32BE(p, static_cast<uint32_t>(v >> 32));
    writeU32BE(p + 4, static_cast<uint32_t>(v & 0xFFFFFFFFULL));
}

uint16_t readU16BE(const uint8_t* p) {
    return static_cast<uint16_t>((uint16_t(p[0]) << 8) | uint16_t(p[1]));
}

uint32_t readU32BE(const uint8_t* p) {
    return (uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | uint32_t(p[3]);
}

uint64_t readU64BE(const uint8_t* p) {
    return (uint64_t(readU32BE(p)) << 32) | uint64_t(readU32BE(p + 4));
}

struct PacketHeader {
    uint8_t type = 0;
    uint8_t flags = 0;
    int32_t frameSeq = 0;
    uint16_t fragIdx = 0;
    uint16_t fragCount = 0;
    int32_t stampMs = 0;
    size_t payloadOffset = HEADER_BYTES;
    size_t payloadLength = 0;
};

std::vector<uint8_t> packPacket(
    uint8_t type,
    uint8_t flags = 0,
    int32_t frameSeq = 0,
    uint16_t fragIdx = 0,
    uint16_t fragCount = 1,
    int32_t stampMs = 0,
    const uint8_t* payload = nullptr,
    size_t payloadLen = 0
) {
    std::vector<uint8_t> out(HEADER_BYTES + payloadLen);
    out[0] = MAGIC_0;
    out[1] = MAGIC_1;
    out[2] = type;
    out[3] = flags;
    writeU32BE(out.data() + 4, static_cast<uint32_t>(frameSeq));
    writeU16BE(out.data() + 8, fragIdx);
    writeU16BE(out.data() + 10, fragCount);
    writeU32BE(out.data() + 12, static_cast<uint32_t>(stampMs));
    if (payload && payloadLen > 0) {
        std::memcpy(out.data() + HEADER_BYTES, payload, payloadLen);
    }
    return out;
}

bool parseHeader(const uint8_t* buf, size_t len, PacketHeader& hdr) {
    if (len < HEADER_BYTES) return false;
    if (buf[0] != MAGIC_0 || buf[1] != MAGIC_1) return false;
    hdr.type = buf[2];
    hdr.flags = buf[3];
    hdr.frameSeq = static_cast<int32_t>(readU32BE(buf + 4));
    hdr.fragIdx = readU16BE(buf + 8);
    hdr.fragCount = readU16BE(buf + 10);
    hdr.stampMs = static_cast<int32_t>(readU32BE(buf + 12));
    hdr.payloadOffset = HEADER_BYTES;
    hdr.payloadLength = len - HEADER_BYTES;
    return true;
}

// Lightweight safe JSON helpers tailored to Orion Display Link small control objects
std::string jsonEscape(const std::string& s) {
    std::string out;
    out.reserve(s.size() + 8);
    for (unsigned char c : s) {
        if (c == '"' || c == '\\') {
            out.push_back('\\');
            out.push_back(static_cast<char>(c));
        } else if (c >= 0x20) {
            out.push_back(static_cast<char>(c));
        }
    }
    return out;
}

bool findJsonValuePos(const std::string& json, const std::string& key, size_t& valPos) {
    std::string pat = "\"" + key + "\"";
    size_t pos = 0;
    while ((pos = json.find(pat, pos)) != std::string::npos) {
        size_t p = pos + pat.size();
        while (p < json.size() && (json[p] == ' ' || json[p] == '\t')) ++p;
        if (p < json.size() && json[p] == ':') {
            ++p;
            while (p < json.size() && (json[p] == ' ' || json[p] == '\t')) ++p;
            valPos = p;
            return true;
        }
        pos += pat.size();
    }
    return false;
}

std::string jsonString(const std::string& json, const std::string& key, const std::string& defVal = "") {
    size_t p = 0;
    if (!findJsonValuePos(json, key, p) || p >= json.size() || json[p] != '"') return defVal;
    ++p;
    std::string out;
    while (p < json.size()) {
        char c = json[p++];
        if (c == '\\' && p < json.size()) {
            char esc = json[p++];
            if (esc == 'n') out.push_back('\n');
            else if (esc == 'r') out.push_back('\r');
            else if (esc == 't') out.push_back('\t');
            else out.push_back(esc);
        } else if (c == '"') {
            return out;
        } else {
            out.push_back(c);
        }
    }
    return defVal;
}

int jsonInt(const std::string& json, const std::string& key, int defVal = 0) {
    size_t p = 0;
    if (!findJsonValuePos(json, key, p) || p >= json.size()) return defVal;
    char* endp = nullptr;
    long v = std::strtol(json.c_str() + p, &endp, 10);
    return endp != json.c_str() + p ? static_cast<int>(v) : defVal;
}

bool jsonBool(const std::string& json, const std::string& key, bool defVal = false) {
    size_t p = 0;
    if (!findJsonValuePos(json, key, p) || p >= json.size()) return defVal;
    if (json.compare(p, 4, "true") == 0) return true;
    if (json.compare(p, 5, "false") == 0) return false;
    return defVal;
}

std::vector<uint8_t> decodeBase64(const std::string& in) {
    static int T[256];
    static bool init = false;
    if (!init) {
        std::fill(std::begin(T), std::end(T), -1);
        const char* chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        for (int i = 0; i < 64; ++i) T[static_cast<unsigned char>(chars[i])] = i;
        init = true;
    }
    std::vector<uint8_t> out;
    int val = 0, valb = -8;
    for (unsigned char c : in) {
        int d = T[c];
        if (d == -1) continue;
        val = (val << 6) + d;
        valb += 6;
        if (valb >= 0) {
            out.push_back(static_cast<uint8_t>((val >> valb) & 0xFF));
            valb -= 8;
        }
    }
    return out;
}

std::wstring utf8ToWide(const std::string& s) {
    if (s.empty()) return {};
    int needed = MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), nullptr, 0);
    if (needed <= 0) return std::wstring(s.begin(), s.end());
    std::wstring out(needed, L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), out.data(), needed);
    return out;
}

std::string wideToUtf8(const std::wstring& s) {
    if (s.empty()) return {};
    int needed = WideCharToMultiByte(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), nullptr, 0, nullptr, nullptr);
    if (needed <= 0) return {};
    std::string out(needed, '\0');
    WideCharToMultiByte(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), out.data(), needed, nullptr, nullptr);
    return out;
}

struct DiscoveredHost {
    std::string id;
    std::string address;
    std::string name;
    std::string game;
    int port = DEFAULT_STREAM_PORT;
    int width = 1280;
    int height = 720;
    int fps = 60;
    bool pinRequired = false;
    bool audio = false;
    uint64_t seenAtMs = 0;
};

struct HelloAck {
    bool ok = false;
    std::string error;
    int width = 0;
    int height = 0;
    int fps = 60;
    bool audio = false;
    std::vector<uint8_t> spsPps;
    std::vector<uint8_t> audioConfig;
};

class VideoFrameAssembler {
public:
    struct StepResult {
        bool hasFrame = false;
        int32_t frameSeq = 0;
        bool keyFrame = false;
        bool hasConfig = false;
        int32_t stampMs = 0;
        std::vector<uint8_t> data;
        int droppedFrames = 0;
        bool requestIdr = false;
    };

    void reset() {
        hasSeq_ = false;
        expectedCount_ = 0;
        receivedCount_ = 0;
        totalBytes_ = 0;
        chunks_.clear();
        needKeyframe_ = true;
    }

    StepResult feed(const PacketHeader& hdr, const uint8_t* packet, uint64_t nowMs) {
        StepResult res;
        if (hdr.type != TYPE_VIDEO_FRAG || hdr.fragCount == 0 || hdr.fragCount > 512) return res;
        if (hdr.fragIdx >= hdr.fragCount || hdr.payloadLength == 0) return res;

        if (!hasSeq_) {
            startSlot(hdr);
        } else {
            int32_t delta = hdr.frameSeq - currentSeq_;
            if (delta < 0) return res;
            if (delta > 0) {
                if (receivedCount_ < expectedCount_) {
                    res.droppedFrames += 1 + std::max(0, delta - 1);
                    needKeyframe_ = true;
                    if (maybeAskIdr(nowMs)) res.requestIdr = true;
                } else if (delta > 1) {
                    res.droppedFrames += delta - 1;
                    needKeyframe_ = true;
                    if (maybeAskIdr(nowMs)) res.requestIdr = true;
                }
                startSlot(hdr);
            }
        }

        if (hdr.fragCount != expectedCount_) {
            needKeyframe_ = true;
            res.droppedFrames += 1;
            if (maybeAskIdr(nowMs)) res.requestIdr = true;
            return res;
        }

        if (chunks_[hdr.fragIdx].empty()) {
            chunks_[hdr.fragIdx].assign(packet + hdr.payloadOffset, packet + hdr.payloadOffset + hdr.payloadLength);
            receivedCount_++;
            totalBytes_ += hdr.payloadLength;
            currentFlags_ |= hdr.flags;
        }

        if (receivedCount_ == expectedCount_) {
            bool isKey = (currentFlags_ & FLAG_KEY_FRAME) != 0;
            bool hasCfg = (currentFlags_ & FLAG_HAS_CONFIG) != 0;
            std::vector<uint8_t> out;
            out.reserve(totalBytes_);
            for (const auto& c : chunks_) {
                if (c.empty()) return res;
                out.insert(out.end(), c.begin(), c.end());
            }
            chunks_.clear();
            expectedCount_ = 0;
            receivedCount_ = 0;

            if (needKeyframe_ && !isKey) {
                res.droppedFrames += 1;
                if (maybeAskIdr(nowMs)) res.requestIdr = true;
                return res;
            }
            needKeyframe_ = false;
            res.hasFrame = true;
            res.frameSeq = currentSeq_;
            res.keyFrame = isKey;
            res.hasConfig = hasCfg;
            res.stampMs = currentStampMs_;
            res.data = std::move(out);
            return res;
        }
        return res;
    }

private:
    bool maybeAskIdr(uint64_t nowMs) {
        if (lastIdrRequestMs_ == 0 || nowMs - lastIdrRequestMs_ >= 220) {
            lastIdrRequestMs_ = nowMs;
            return true;
        }
        return false;
    }

    void startSlot(const PacketHeader& hdr) {
        hasSeq_ = true;
        currentSeq_ = hdr.frameSeq;
        expectedCount_ = hdr.fragCount;
        receivedCount_ = 0;
        totalBytes_ = 0;
        currentFlags_ = hdr.flags;
        currentStampMs_ = hdr.stampMs;
        chunks_.assign(expectedCount_, {});
    }

    bool hasSeq_ = false;
    int32_t currentSeq_ = 0;
    uint16_t expectedCount_ = 0;
    uint16_t receivedCount_ = 0;
    size_t totalBytes_ = 0;
    uint8_t currentFlags_ = 0;
    int32_t currentStampMs_ = 0;
    std::vector<std::vector<uint8_t>> chunks_;
    bool needKeyframe_ = true;
    uint64_t lastIdrRequestMs_ = 0;
};

struct DecodedFrame {
    int width = 0;
    int height = 0;
    std::vector<uint8_t> yPlane;
    std::vector<uint8_t> uvPlane;
    std::vector<uint8_t> bgraFallback; // used if YUY2 or GDI fallback
    bool isNv12 = false;
};

class MFVideoDecoder {
public:
    ~MFVideoDecoder() { release(); }

    bool init(int width, int height, const std::vector<uint8_t>& spsPps) {
        release();
        width_ = std::max(16, width);
        height_ = std::max(16, height);
        spsPps_ = spsPps;

        static constexpr GUID kClsidH264Dec = {0x62ce7e72, 0x4c71, 0x4d20, {0xb1, 0x5d, 0x45, 0x28, 0x31, 0xa8, 0x7d, 0x9d}};
        HRESULT hr = CoCreateInstance(kClsidH264Dec, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&mft_));
        if (FAILED(hr) || !mft_) return false;

        IMFAttributes* attrs = nullptr;
        if (SUCCEEDED(mft_->GetAttributes(&attrs)) && attrs) {
            attrs->SetUINT32(MF_LOW_LATENCY, TRUE);
            attrs->Release();
        }
        ICodecAPI* codecApi = nullptr;
        if (SUCCEEDED(mft_->QueryInterface(IID_ICodecAPI, reinterpret_cast<void**>(&codecApi))) && codecApi) {
            VARIANT v;
            VariantInit(&v);
            v.vt = VT_UI4;
            v.ulVal = 1;
            if (FAILED(codecApi->SetValue(&CODECAPI_AVLowLatencyMode, &v))) {
                VariantClear(&v);
                v.vt = VT_BOOL;
                v.boolVal = VARIANT_TRUE;
                codecApi->SetValue(&CODECAPI_AVLowLatencyMode, &v);
            }
            VariantClear(&v);
            codecApi->Release();
        }

        IMFMediaType* inType = nullptr;
        if (FAILED(MFCreateMediaType(&inType)) || !inType) {
            release();
            return false;
        }
        inType->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
        inType->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_H264);
        MFSetAttributeSize(inType, MF_MT_FRAME_SIZE, width_, height_);
        inType->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
        hr = mft_->SetInputType(0, inType, 0);
        inType->Release();
        if (FAILED(hr)) {
            release();
            return false;
        }

        if (!configureOutputType()) {
            release();
            return false;
        }

        mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
        mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
        ready_ = true;
        return true;
    }

    bool decode(const uint8_t* data, size_t len, int32_t stampMs, bool isKey, DecodedFrame& outFrame) {
        if (!ready_ || !mft_ || !data || len == 0) return false;

        std::vector<uint8_t> combined;
        const uint8_t* feedPtr = data;
        size_t feedLen = len;
        if (isKey && !spsPps_.empty() && (len < spsPps_.size() || std::memcmp(data, spsPps_.data(), spsPps_.size()) != 0)) {
            combined.reserve(spsPps_.size() + len);
            combined.insert(combined.end(), spsPps_.begin(), spsPps_.end());
            combined.insert(combined.end(), data, data + len);
            feedPtr = combined.data();
            feedLen = combined.size();
        }

        IMFSample* inSample = nullptr;
        IMFMediaBuffer* inBuf = nullptr;
        if (FAILED(MFCreateMemoryBuffer(static_cast<DWORD>(feedLen), &inBuf)) || !inBuf) return false;
        BYTE* dst = nullptr;
        if (SUCCEEDED(inBuf->Lock(&dst, nullptr, nullptr)) && dst) {
            std::memcpy(dst, feedPtr, feedLen);
            inBuf->Unlock();
            inBuf->SetCurrentLength(static_cast<DWORD>(feedLen));
        } else {
            inBuf->Release();
            return false;
        }
        if (FAILED(MFCreateSample(&inSample)) || !inSample) {
            inBuf->Release();
            return false;
        }
        inSample->AddBuffer(inBuf);
        inBuf->Release();
        inSample->SetSampleTime(static_cast<LONGLONG>(static_cast<uint32_t>(stampMs)) * 10000LL);
        inSample->SetSampleDuration(166667LL);

        HRESULT hr = mft_->ProcessInput(0, inSample, 0);
        inSample->Release();
        if (hr == MF_E_NOTACCEPTING) {
            drainOutputs(outFrame);
            // Retry input once after draining
            if (SUCCEEDED(MFCreateMemoryBuffer(static_cast<DWORD>(feedLen), &inBuf)) && inBuf) {
                if (SUCCEEDED(inBuf->Lock(&dst, nullptr, nullptr)) && dst) {
                    std::memcpy(dst, feedPtr, feedLen);
                    inBuf->Unlock();
                    inBuf->SetCurrentLength(static_cast<DWORD>(feedLen));
                    if (SUCCEEDED(MFCreateSample(&inSample)) && inSample) {
                        inSample->AddBuffer(inBuf);
                        inSample->SetSampleTime(static_cast<LONGLONG>(static_cast<uint32_t>(stampMs)) * 10000LL);
                        hr = mft_->ProcessInput(0, inSample, 0);
                        inSample->Release();
                    }
                }
                inBuf->Release();
            }
        }
        if (FAILED(hr)) return false;

        return drainOutputs(outFrame);
    }

    void release() {
        ready_ = false;
        if (mft_) {
            mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
            mft_->Release();
            mft_ = nullptr;
        }
        outW_ = outH_ = 0;
        outStride_ = 0;
        outSubtype_ = GUID_NULL;
    }

private:
    bool configureOutputType() {
        const GUID preferred[] = {MFVideoFormat_NV12, MFVideoFormat_IYUV, MFVideoFormat_YV12, MFVideoFormat_YUY2};
        for (const GUID& want : preferred) {
            for (DWORD i = 0;; ++i) {
                IMFMediaType* avail = nullptr;
                HRESULT hr = mft_->GetOutputAvailableType(0, i, &avail);
                if (hr == MF_E_NO_MORE_TYPES || FAILED(hr)) break;
                GUID sub = GUID_NULL;
                avail->GetGUID(MF_MT_SUBTYPE, &sub);
                if (sub == want) {
                    HRESULT setHr = mft_->SetOutputType(0, avail, 0);
                    if (SUCCEEDED(setHr)) {
                        UINT32 w = 0, h = 0;
                        MFGetAttributeSize(avail, MF_MT_FRAME_SIZE, &w, &h);
                        outW_ = w > 0 ? static_cast<int>(w) : width_;
                        outH_ = h > 0 ? static_cast<int>(h) : height_;
                        UINT32 stride = 0;
                        if (SUCCEEDED(avail->GetUINT32(MF_MT_DEFAULT_STRIDE, &stride))) {
                            outStride_ = static_cast<int>(stride);
                        } else {
                            outStride_ = (want == MFVideoFormat_YUY2) ? outW_ * 2 : outW_;
                        }
                        outSubtype_ = want;
                        avail->Release();
                        return true;
                    }
                }
                avail->Release();
            }
        }
        return false;
    }

    bool drainOutputs(DecodedFrame& latest) {
        bool gotAny = false;
        while (true) {
            MFT_OUTPUT_STREAM_INFO info{};
            if (FAILED(mft_->GetOutputStreamInfo(0, &info))) break;

            IMFSample* outSample = nullptr;
            bool callerAllocated = (info.dwFlags & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES)) == 0;
            if (callerAllocated) {
                IMFMediaBuffer* buf = nullptr;
                DWORD needSize = std::max<DWORD>(info.cbSize, static_cast<DWORD>(outW_ * outH_ * 2));
                if (FAILED(MFCreateMemoryBuffer(needSize, &buf)) || !buf) break;
                if (FAILED(MFCreateSample(&outSample)) || !outSample) {
                    buf->Release();
                    break;
                }
                outSample->AddBuffer(buf);
                buf->Release();
            }

            MFT_OUTPUT_DATA_BUFFER outData{};
            outData.dwStreamID = 0;
            outData.pSample = outSample;
            DWORD status = 0;
            HRESULT hr = mft_->ProcessOutput(0, 1, &outData, &status);
            if (outData.pEvents) outData.pEvents->Release();

            if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
                if (outSample) outSample->Release();
                if (!configureOutputType()) break;
                continue;
            }
            if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT || FAILED(hr)) {
                if (outSample) outSample->Release();
                if (outData.pSample && outData.pSample != outSample) outData.pSample->Release();
                break;
            }

            IMFSample* sampleToRead = outData.pSample ? outData.pSample : outSample;
            if (sampleToRead) {
                if (extractFrame(sampleToRead, latest)) {
                    gotAny = true;
                }
                sampleToRead->Release();
            }
        }
        return gotAny;
    }

    bool extractFrame(IMFSample* sample, DecodedFrame& out) {
        IMFMediaBuffer* buf = nullptr;
        if (FAILED(sample->ConvertToContiguousBuffer(&buf)) || !buf) return false;

        BYTE* data = nullptr;
        DWORD maxLen = 0, curLen = 0;
        LONG pitch = outStride_ > 0 ? outStride_ : outW_;

        IMF2DBuffer* buf2d = nullptr;
        bool locked2d = false;
        if (SUCCEEDED(buf->QueryInterface(IID_PPV_ARGS(&buf2d))) && buf2d) {
            if (SUCCEEDED(buf2d->Lock2D(&data, &pitch))) {
                locked2d = true;
            } else {
                buf2d->Release();
                buf2d = nullptr;
            }
        }
        if (!locked2d) {
            if (FAILED(buf->Lock(&data, &maxLen, &curLen)) || !data) {
                buf->Release();
                return false;
            }
        }

        int w = outW_;
        int h = outH_;
        int stride = std::abs(static_cast<int>(pitch));
        bool ok = false;

        if (w > 0 && h > 0 && stride >= w) {
            if (outSubtype_ == MFVideoFormat_NV12) {
                out.width = w;
                out.height = h;
                out.isNv12 = true;
                out.yPlane.resize(static_cast<size_t>(w) * h);
                out.uvPlane.resize(static_cast<size_t>(w) * (h / 2));
                for (int r = 0; r < h; ++r) {
                    std::memcpy(out.yPlane.data() + static_cast<size_t>(r) * w, data + static_cast<size_t>(r) * stride, w);
                }
                const uint8_t* uvSrc = data + static_cast<size_t>(h) * stride;
                for (int r = 0; r < h / 2; ++r) {
                    std::memcpy(out.uvPlane.data() + static_cast<size_t>(r) * w, uvSrc + static_cast<size_t>(r) * stride, w);
                }
                ok = true;
            } else if (outSubtype_ == MFVideoFormat_IYUV || outSubtype_ == MFVideoFormat_YV12) {
                out.width = w;
                out.height = h;
                out.isNv12 = true;
                out.yPlane.resize(static_cast<size_t>(w) * h);
                out.uvPlane.resize(static_cast<size_t>(w) * (h / 2));
                for (int r = 0; r < h; ++r) {
                    std::memcpy(out.yPlane.data() + static_cast<size_t>(r) * w, data + static_cast<size_t>(r) * stride, w);
                }
                int uvStride = stride / 2;
                const uint8_t* p1 = data + static_cast<size_t>(h) * stride;
                const uint8_t* p2 = p1 + static_cast<size_t>(h / 2) * uvStride;
                const uint8_t* uPlane = (outSubtype_ == MFVideoFormat_IYUV) ? p1 : p2;
                const uint8_t* vPlane = (outSubtype_ == MFVideoFormat_IYUV) ? p2 : p1;
                for (int r = 0; r < h / 2; ++r) {
                    const uint8_t* ur = uPlane + static_cast<size_t>(r) * uvStride;
                    const uint8_t* vr = vPlane + static_cast<size_t>(r) * uvStride;
                    uint8_t* dstRow = out.uvPlane.data() + static_cast<size_t>(r) * w;
                    for (int c = 0; c < w / 2; ++c) {
                        dstRow[c * 2] = ur[c];
                        dstRow[c * 2 + 1] = vr[c];
                    }
                }
                ok = true;
            } else if (outSubtype_ == MFVideoFormat_YUY2) {
                out.width = w;
                out.height = h;
                out.isNv12 = false;
                out.bgraFallback.resize(static_cast<size_t>(w) * h * 4);
                auto clampByte = [](int v) -> uint8_t { return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v)); };
                for (int r = 0; r < h; ++r) {
                    const uint8_t* srcRow = data + static_cast<size_t>(r) * stride;
                    uint8_t* dstRow = out.bgraFallback.data() + static_cast<size_t>(r) * w * 4;
                    for (int c = 0; c < w; c += 2) {
                        int y0 = srcRow[c * 2 + 0] - 16;
                        int u  = srcRow[c * 2 + 1] - 128;
                        int y1 = srcRow[c * 2 + 2] - 16;
                        int v  = srcRow[c * 2 + 3] - 128;
                        int c0 = 298 * y0;
                        int c1 = 298 * y1;
                        dstRow[c * 4 + 0] = clampByte((c0 + 516 * u + 128) >> 8);
                        dstRow[c * 4 + 1] = clampByte((c0 - 100 * u - 208 * v + 128) >> 8);
                        dstRow[c * 4 + 2] = clampByte((c0 + 409 * v + 128) >> 8);
                        dstRow[c * 4 + 3] = 255;
                        dstRow[c * 4 + 4] = clampByte((c1 + 516 * u + 128) >> 8);
                        dstRow[c * 4 + 5] = clampByte((c1 - 100 * u - 208 * v + 128) >> 8);
                        dstRow[c * 4 + 6] = clampByte((c1 + 409 * v + 128) >> 8);
                        dstRow[c * 4 + 7] = 255;
                    }
                }
                ok = true;
            }
        }

        if (locked2d) {
            buf2d->Unlock2D();
            buf2d->Release();
        } else {
            buf->Unlock();
        }
        buf->Release();
        return ok;
    }

    IMFTransform* mft_ = nullptr;
    bool ready_ = false;
    int width_ = 0, height_ = 0;
    int outW_ = 0, outH_ = 0, outStride_ = 0;
    GUID outSubtype_ = GUID_NULL;
    std::vector<uint8_t> spsPps_;
};

class MFAudioPlayer {
public:
    ~MFAudioPlayer() { stop(); }

    bool start(const std::vector<uint8_t>& audioCfg) {
        stop();
        std::vector<uint8_t> asc = audioCfg.empty() ? std::vector<uint8_t>{0x11, 0x90} : audioCfg;

        static constexpr GUID kClsidAacDec = {0x32d186a7, 0x218f, 0x4c75, {0x88, 0x76, 0xdd, 0x77, 0x27, 0x3a, 0x89, 0x99}};
        HRESULT hr = CoCreateInstance(kClsidAacDec, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&mft_));
        if (FAILED(hr) || !mft_) return false;

        // MSAACDecMFT raw AAC input expects 12-byte HEAACWAVEINFO prefix + AudioSpecificConfig
        std::vector<uint8_t> userData(12 + asc.size(), 0);
        userData[2] = 0xFE; // wAudioProfileLevelIndication
        std::memcpy(userData.data() + 12, asc.data(), asc.size());

        IMFMediaType* inType = nullptr;
        if (FAILED(MFCreateMediaType(&inType)) || !inType) {
            stop();
            return false;
        }
        inType->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Audio);
        inType->SetGUID(MF_MT_SUBTYPE, MFAudioFormat_AAC);
        inType->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, 48000);
        inType->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS, 2);
        inType->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, 16);
        inType->SetUINT32(MF_MT_AAC_PAYLOAD_TYPE, 0);
        inType->SetBlob(MF_MT_USER_DATA, userData.data(), static_cast<UINT32>(userData.size()));
        hr = mft_->SetInputType(0, inType, 0);
        inType->Release();
        if (FAILED(hr)) {
            stop();
            return false;
        }

        if (!configurePcmOutput()) {
            stop();
            return false;
        }

        WAVEFORMATEX wfx{};
        wfx.wFormatTag = WAVE_FORMAT_PCM;
        wfx.nChannels = 2;
        wfx.nSamplesPerSec = 48000;
        wfx.wBitsPerSample = 16;
        wfx.nBlockAlign = 4;
        wfx.nAvgBytesPerSec = 48000 * 4;
        if (waveOutOpen(&waveOut_, WAVE_MAPPER, &wfx, 0, 0, CALLBACK_NULL) != MMSYSERR_NOERROR) {
            stop();
            return false;
        }

        mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
        mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
        active_ = true;
        return true;
    }

    void setMuted(bool m) { muted_.store(m); }
    bool isMuted() const { return muted_.load(); }
    bool isActive() const { return active_.load(); }

    void offer(const uint8_t* data, size_t len) {
        if (!active_.load() || !mft_ || !waveOut_ || !data || len == 0) return;

        std::lock_guard<std::mutex> lock(mtx_);
        reclaimCompletedHeaders();

        IMFSample* inSample = nullptr;
        IMFMediaBuffer* inBuf = nullptr;
        if (FAILED(MFCreateMemoryBuffer(static_cast<DWORD>(len), &inBuf)) || !inBuf) return;
        BYTE* dst = nullptr;
        if (SUCCEEDED(inBuf->Lock(&dst, nullptr, nullptr)) && dst) {
            std::memcpy(dst, data, len);
            inBuf->Unlock();
            inBuf->SetCurrentLength(static_cast<DWORD>(len));
        } else {
            inBuf->Release();
            return;
        }
        if (FAILED(MFCreateSample(&inSample)) || !inSample) {
            inBuf->Release();
            return;
        }
        inSample->AddBuffer(inBuf);
        inBuf->Release();

        HRESULT hr = mft_->ProcessInput(0, inSample, 0);
        inSample->Release();
        if (FAILED(hr)) return;

        while (true) {
            MFT_OUTPUT_STREAM_INFO info{};
            if (FAILED(mft_->GetOutputStreamInfo(0, &info))) break;
            IMFSample* outSample = nullptr;
            bool callerAllocated = (info.dwFlags & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES)) == 0;
            if (callerAllocated) {
                IMFMediaBuffer* buf = nullptr;
                DWORD sz = std::max<DWORD>(info.cbSize, 16384);
                if (FAILED(MFCreateMemoryBuffer(sz, &buf)) || !buf) break;
                if (FAILED(MFCreateSample(&outSample)) || !outSample) {
                    buf->Release();
                    break;
                }
                outSample->AddBuffer(buf);
                buf->Release();
            }
            MFT_OUTPUT_DATA_BUFFER outData{};
            outData.pSample = outSample;
            DWORD status = 0;
            hr = mft_->ProcessOutput(0, 1, &outData, &status);
            if (outData.pEvents) outData.pEvents->Release();
            if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
                if (outSample) outSample->Release();
                if (!configurePcmOutput()) break;
                continue;
            }
            if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT || FAILED(hr)) {
                if (outSample) outSample->Release();
                if (outData.pSample && outData.pSample != outSample) outData.pSample->Release();
                break;
            }
            IMFSample* ready = outData.pSample ? outData.pSample : outSample;
            if (ready) {
                IMFMediaBuffer* pcmBuf = nullptr;
                if (SUCCEEDED(ready->ConvertToContiguousBuffer(&pcmBuf)) && pcmBuf) {
                    BYTE* p = nullptr;
                    DWORD pLen = 0;
                    if (SUCCEEDED(pcmBuf->Lock(&p, nullptr, &pLen)) && p && pLen > 0) {
                        if (!muted_.load() && pendingHeaders_.size() < 10) {
                            auto* hdr = new WaveChunk();
                            hdr->pcm.assign(p, p + pLen);
                            hdr->wh.lpData = reinterpret_cast<LPSTR>(hdr->pcm.data());
                            hdr->wh.dwBufferLength = static_cast<DWORD>(hdr->pcm.size());
                            if (waveOutPrepareHeader(waveOut_, &hdr->wh, sizeof(WAVEHDR)) == MMSYSERR_NOERROR) {
                                if (waveOutWrite(waveOut_, &hdr->wh, sizeof(WAVEHDR)) == MMSYSERR_NOERROR) {
                                    pendingHeaders_.push_back(hdr);
                                } else {
                                    waveOutUnprepareHeader(waveOut_, &hdr->wh, sizeof(WAVEHDR));
                                    delete hdr;
                                }
                            } else {
                                delete hdr;
                            }
                        }
                        pcmBuf->Unlock();
                    }
                    pcmBuf->Release();
                }
                ready->Release();
            }
        }
    }

    void stop() {
        active_.store(false);
        std::lock_guard<std::mutex> lock(mtx_);
        if (waveOut_) {
            waveOutReset(waveOut_);
            for (WaveChunk* h : pendingHeaders_) {
                waveOutUnprepareHeader(waveOut_, &h->wh, sizeof(WAVEHDR));
                delete h;
            }
            pendingHeaders_.clear();
            waveOutClose(waveOut_);
            waveOut_ = nullptr;
        }
        if (mft_) {
            mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
            mft_->Release();
            mft_ = nullptr;
        }
    }

private:
    struct WaveChunk {
        WAVEHDR wh{};
        std::vector<uint8_t> pcm;
    };

    bool configurePcmOutput() {
        for (DWORD i = 0;; ++i) {
            IMFMediaType* avail = nullptr;
            HRESULT hr = mft_->GetOutputAvailableType(0, i, &avail);
            if (hr == MF_E_NO_MORE_TYPES || FAILED(hr)) break;
            GUID sub = GUID_NULL;
            avail->GetGUID(MF_MT_SUBTYPE, &sub);
            UINT32 ch = 0, sr = 0, bits = 0;
            avail->GetUINT32(MF_MT_AUDIO_NUM_CHANNELS, &ch);
            avail->GetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, &sr);
            avail->GetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, &bits);
            if (sub == MFAudioFormat_PCM && ch == 2 && sr == 48000 && bits == 16) {
                HRESULT setHr = mft_->SetOutputType(0, avail, 0);
                avail->Release();
                if (SUCCEEDED(setHr)) return true;
            } else {
                avail->Release();
            }
        }
        return false;
    }

    void reclaimCompletedHeaders() {
        while (!pendingHeaders_.empty()) {
            WaveChunk* front = pendingHeaders_.front();
            if ((front->wh.dwFlags & WHDR_DONE) == 0) break;
            waveOutUnprepareHeader(waveOut_, &front->wh, sizeof(WAVEHDR));
            delete front;
            pendingHeaders_.pop_front();
        }
    }

    std::mutex mtx_;
    IMFTransform* mft_ = nullptr;
    HWAVEOUT waveOut_ = nullptr;
    std::deque<WaveChunk*> pendingHeaders_;
    std::atomic<bool> active_{false};
    std::atomic<bool> muted_{false};
};

// Direct3D 11 NV12 GPU presenter with automatic GDI BT.709 software fallback
class VideoRenderer {
public:
    ~VideoRenderer() { shutdown(); }

    void attachWindow(HWND hwnd) {
        std::lock_guard<std::mutex> lock(mtx_);
        hwnd_ = hwnd;
        initD3DLocked();
    }

    void resize(int width, int height) {
        std::lock_guard<std::mutex> lock(mtx_);
        viewW_ = std::max(1, width);
        viewH_ = std::max(1, height);
        if (swapChain_ && d3dContext_) {
            d3dContext_->OMSetRenderTargets(0, nullptr, nullptr);
            if (rtv_) { rtv_->Release(); rtv_ = nullptr; }
            if (SUCCEEDED(swapChain_->ResizeBuffers(0, viewW_, viewH_, DXGI_FORMAT_UNKNOWN, 0))) {
                ID3D11Texture2D* back = nullptr;
                if (SUCCEEDED(swapChain_->GetBuffer(0, IID_PPV_ARGS(&back))) && back) {
                    d3dDevice_->CreateRenderTargetView(back, nullptr, &rtv_);
                    back->Release();
                }
            }
        }
    }

    void renderFrame(const DecodedFrame& frame, bool fillScreen, int sharpMode = 1, int colorMode = 0) {
        std::lock_guard<std::mutex> lock(mtx_);
        if (!hwnd_ || viewW_ <= 0 || viewH_ <= 0 || frame.width <= 0 || frame.height <= 0) return;

        if (d3dReady_ && frame.isNv12) {
            if (renderD3DNv12Locked(frame, fillScreen, sharpMode, colorMode)) return;
        }
        renderGdiFallbackLocked(frame, fillScreen);
    }

    void computeTargetRect(int srcW, int srcH, bool fillScreen, RECT& outRect) const {
        if (viewW_ <= 0 || viewH_ <= 0 || srcW <= 0 || srcH <= 0) {
            outRect = {0, 0, viewW_, viewH_};
            return;
        }
        if (fillScreen) {
            outRect = {0, 0, viewW_, viewH_};
            return;
        }
        double scale = std::min(static_cast<double>(viewW_) / srcW, static_cast<double>(viewH_) / srcH);
        int rw = std::max(1, static_cast<int>(srcW * scale + 0.5));
        int rh = std::max(1, static_cast<int>(srcH * scale + 0.5));
        int rx = (viewW_ - rw) / 2;
        int ry = (viewH_ - rh) / 2;
        outRect = {rx, ry, rx + rw, ry + rh};
    }

    void shutdown() {
        std::lock_guard<std::mutex> lock(mtx_);
        releaseTexturesLocked();
        if (psCb_) { psCb_->Release(); psCb_ = nullptr; }
        if (sampler_) { sampler_->Release(); sampler_ = nullptr; }
        if (ps_) { ps_->Release(); ps_ = nullptr; }
        if (vs_) { vs_->Release(); vs_ = nullptr; }
        if (rtv_) { rtv_->Release(); rtv_ = nullptr; }
        if (swapChain_) { swapChain_->Release(); swapChain_ = nullptr; }
        if (d3dContext_) { d3dContext_->Release(); d3dContext_ = nullptr; }
        if (d3dDevice_) { d3dDevice_->Release(); d3dDevice_ = nullptr; }
        d3dReady_ = false;
    }

private:
    struct ColorPreset {
        float black, white, contrast, saturation;
        float vibrance, lift, vignette, scanlines;
        float tint[3];
        float shadow[3];
        float light[3];
    };

    static const ColorPreset& colorPresetFor(int mode) {
        static const ColorPreset kPresets[8] = {
            {0.000f, 1.000f, 1.00f, 1.00f, 0.00f, 0.00f, 0.00f, 0.00f, {1.00f, 1.00f, 1.00f}, {0.00f, 0.00f, 0.00f}, {0.00f, 0.00f, 0.00f}}, // Off
            {0.000f, 1.000f, 1.07f, 1.28f, 0.36f, 0.00f, 0.00f, 0.00f, {1.00f, 1.00f, 1.00f}, {0.00f, 0.00f, 0.00f}, {0.00f, 0.00f, 0.00f}}, // Vivid
            {0.015f, 0.985f, 1.24f, 1.14f, 0.00f, 0.00f, 0.00f, 0.00f, {1.00f, 1.00f, 1.00f}, {0.00f, 0.00f, 0.00f}, {0.00f, 0.00f, 0.00f}}, // Punchy
            {0.000f, 1.000f, 1.00f, 1.10f, 0.18f, 0.14f, 0.00f, 0.00f, {1.00f, 1.00f, 1.00f}, {0.00f, 0.00f, 0.00f}, {0.00f, 0.00f, 0.00f}}, // Bright
            {0.025f, 1.000f, 1.08f, 0.94f, 0.00f, 0.00f, 0.12f, 0.00f, {1.00f, 1.00f, 1.00f}, {0.00f, 0.02f, 0.04f}, {0.05f, 0.02f, -0.02f}}, // Cinema
            {0.000f, 1.000f, 1.00f, 1.05f, 0.00f, 0.00f, 0.00f, 0.00f, {1.07f, 1.00f, 0.89f}, {0.00f, 0.00f, 0.00f}, {0.00f, 0.00f, 0.00f}}, // Warm
            {0.000f, 1.000f, 1.00f, 1.04f, 0.00f, 0.00f, 0.00f, 0.00f, {0.91f, 1.00f, 1.09f}, {0.00f, 0.00f, 0.00f}, {0.00f, 0.00f, 0.00f}}, // Cool
            {0.000f, 1.000f, 1.06f, 1.14f, 0.00f, 0.00f, 0.18f, 0.18f, {1.00f, 1.00f, 1.00f}, {0.00f, 0.00f, 0.00f}, {0.00f, 0.00f, 0.00f}}, // Retro
        };
        int idx = (mode >= 0 && mode < 8) ? mode : 0;
        return kPresets[idx];
    }

    struct CasConstants {
        float texelW;
        float texelH;
        float colorOn;
        float mode;
        float gradeA[4];
        float gradeB[4];
        float gradeTint[4];
        float gradeShadow[4];
        float gradeLight[4];
        float gradeRows;
        float pad0;
        float pad1;
        float pad2;
    };
    static_assert(sizeof(CasConstants) % 16 == 0, "D3D11 cbuffer size must be 16-byte aligned");

    void releaseTexturesLocked() {
        if (ySrv_) { ySrv_->Release(); ySrv_ = nullptr; }
        if (uvSrv_) { uvSrv_->Release(); uvSrv_ = nullptr; }
        if (yTex_) { yTex_->Release(); yTex_ = nullptr; }
        if (uvTex_) { uvTex_->Release(); uvTex_ = nullptr; }
        texW_ = texH_ = 0;
    }

    void initD3DLocked() {
        if (!hwnd_ || d3dReady_) return;
        HMODULE compilerMod = LoadLibraryA("d3dcompiler_47.dll");
        if (!compilerMod) return;
        auto compileFn = reinterpret_cast<pD3DCompile>(reinterpret_cast<void*>(GetProcAddress(compilerMod, "D3DCompile")));
        if (!compileFn) return;

        DXGI_SWAP_CHAIN_DESC scd{};
        scd.BufferCount = 2;
        scd.BufferDesc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
        scd.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
        scd.OutputWindow = hwnd_;
        scd.SampleDesc.Count = 1;
        scd.Windowed = TRUE;
        scd.SwapEffect = DXGI_SWAP_EFFECT_DISCARD;

        D3D_FEATURE_LEVEL levels[] = {D3D_FEATURE_LEVEL_11_0, D3D_FEATURE_LEVEL_10_0, D3D_FEATURE_LEVEL_9_1};
        D3D_FEATURE_LEVEL chosen{};
        if (FAILED(D3D11CreateDeviceAndSwapChain(
                nullptr, D3D_DRIVER_TYPE_HARDWARE, nullptr, 0,
                levels, 3, D3D11_SDK_VERSION, &scd, &swapChain_, &d3dDevice_, &chosen, &d3dContext_))) {
            return;
        }

        ID3D11Texture2D* back = nullptr;
        if (SUCCEEDED(swapChain_->GetBuffer(0, IID_PPV_ARGS(&back))) && back) {
            d3dDevice_->CreateRenderTargetView(back, nullptr, &rtv_);
            back->Release();
        }

        static const char* kVsSrc = R"(
            struct VSOut { float4 pos : SV_POSITION; float2 uv : TEXCOORD0; };
            VSOut main(uint id : SV_VertexID) {
                float2 p = float2((id << 1) & 2, id & 2);
                VSOut o;
                o.pos = float4(p * float2(2.0, -2.0) + float2(-1.0, 1.0), 0.0, 1.0);
                o.uv = p;
                return o;
            }
        )";
        static const char* kPsSrc = R"(
            cbuffer CasCB : register(b0) {
                float2 uTexel;
                float uColorOn;
                float uMode;
                float4 uGradeA;
                float4 uGradeB;
                float4 uGradeTint;
                float4 uGradeShadow;
                float4 uGradeLight;
                float uGradeRows;
                float3 uGradePad;
            };
            Texture2D<float> texY : register(t0);
            Texture2D<float2> texUV : register(t1);
            SamplerState samp : register(s0);

            float sampleY(float2 uvCoord) {
                return saturate(1.16438 * (texY.Sample(samp, clamp(uvCoord, 0.0, 1.0)) - 0.0625));
            }

            float casLuma(float e, float b, float d, float f, float h, float mn, float mx, float sharp) {
                float amp = clamp(min(mn, 2.0 - mx) / max(mx, 0.001), 0.0, 1.0);
                amp = sqrt(amp);
                float peak = -1.0 / lerp(8.0, 5.0, saturate(sharp));
                float w = amp * peak;
                float rcpW = 1.0 / max(1.0 + 4.0 * w, 0.001);
                return saturate((b * w + d * w + f * w + h * w + e) * rcpW);
            }

            float3 gradeColor(float3 c, float2 uv) {
                if (uColorOn < 0.5) return c;
                c = clamp((c - uGradeA.x) * uGradeA.y, 0.0, 1.0);
                float y = dot(c, float3(0.2126, 0.7152, 0.0722));
                float chroma = max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b));
                c = y + (c - y) * (uGradeA.w + uGradeB.x * (1.0 - chroma));
                c = (c - 0.5) * uGradeA.z + 0.5;
                c *= uGradeTint.xyz;
                y = dot(c, float3(0.2126, 0.7152, 0.0722));
                float dark = 1.0 - y;
                c += uGradeShadow.xyz * (dark * dark) + uGradeLight.xyz * (y * y);
                float3 up = 1.0 - clamp(c, 0.0, 1.0);
                c += uGradeB.y * (up * up);
                if (uGradeB.z + uGradeB.w > 0.001) {
                    float2 p = uv * 2.0 - 1.0;
                    c *= 1.0 - uGradeB.z * dot(p, p);
                    c *= 1.0 - uGradeB.w * abs(frac(uv.y * uGradeRows) - 0.5) * 2.0;
                }
                return saturate(c);
            }

            float4 main(float4 pos : SV_POSITION, float2 uv : TEXCOORD0) : SV_TARGET {
                float2 sampleUv = uv;
                float e = sampleY(sampleUv);
                float yOut = e;
                float2 dx = float2(uTexel.x, 0.0);
                float2 dy = float2(0.0, uTexel.y);

                if (uMode > 3.5) {
                    // 4: Pixel (Hermite crisp sub-pixel scaler)
                    float2 res = float2(1.0, 1.0) / max(uTexel, float2(0.0002, 0.0002));
                    float2 p = uv * res + float2(0.5, 0.5);
                    float2 fl = floor(p);
                    float2 fr = p - fl;
                    float2 f3 = fr * fr * (3.0 - 2.0 * fr);
                    sampleUv = clamp((fl + lerp(fr, f3, 0.88) - float2(0.5, 0.5)) * uTexel, 0.0, 1.0);
                    float crisp = sampleY(sampleUv);
                    float nb = (
                        sampleY(sampleUv - dx) + sampleY(sampleUv + dx) +
                        sampleY(sampleUv - dy) + sampleY(sampleUv + dy)
                    ) * 0.25;
                    yOut = saturate(crisp + (crisp - nb) * 0.35);
                } else if (uMode > 0.5) {
                    float b = sampleY(uv - dy);
                    float h = sampleY(uv + dy);
                    float d = sampleY(uv - dx);
                    float f = sampleY(uv + dx);
                    float mn = min(min(min(d, e), min(f, b)), h);
                    float mx = max(max(max(d, e), max(f, b)), h);

                    if (uMode < 1.5) {
                        // 1: AMD FidelityFX CAS
                        yOut = casLuma(e, b, d, f, h, mn, mx, 0.65);
                    } else {
                        float a = sampleY(uv - dx - dy);
                        float c = sampleY(uv + dx - dy);
                        float g = sampleY(uv - dx + dy);
                        float i = sampleY(uv + dx + dy);
                        float mnAll = min(mn, min(min(a, c), min(g, i)));
                        float mxAll = max(mx, max(max(a, c), max(g, i)));

                        if (uMode < 2.5) {
                            // 2: AMD FSR 1.0 style (Directional EASU + RCAS)
                            float gx = (f - d) + 0.5 * ((c - a) + (i - g));
                            float gy = (h - b) + 0.5 * ((g - a) + (i - c));
                            float len = sqrt(gx * gx + gy * gy);
                            float edgeW = clamp(len * 2.2, 0.0, 1.0);
                            float2 tan = (len > 0.002) ? (float2(-gy, gx) / len) : float2(1.0, 0.0);
                            float t1 = sampleY(uv - tan * uTexel * 0.45);
                            float t2 = sampleY(uv + tan * uTexel * 0.45);
                            float easu = lerp(e, clamp(0.60 * e + 0.20 * (t1 + t2), mnAll, mxAll), edgeW * 0.85);
                            yOut = clamp(casLuma(easu, b, d, f, h, (mn + mnAll) * 0.5, (mx + mxAll) * 0.5, 0.88), mnAll, mxAll);
                        } else {
                            // 3: NVIDIA NIS style (Directional 4-angle sharpen)
                            float hR = abs(d - e) + abs(f - e);
                            float vR = abs(b - e) + abs(h - e);
                            float d1R = abs(a - e) + abs(i - e);
                            float d2R = abs(c - e) + abs(g - e);
                            float wH = 1.0 / max(0.02 + hR * 6.0, 0.001);
                            float wV = 1.0 / max(0.02 + vR * 6.0, 0.001);
                            float wD1 = 0.7 / max(0.02 + d1R * 6.0, 0.001);
                            float wD2 = 0.7 / max(0.02 + d2R * 6.0, 0.001);
                            float sm = ((d + f) * (0.5 * wH) + (b + h) * (0.5 * wV) +
                                        (a + i) * (0.5 * wD1) + (c + g) * (0.5 * wD2)) /
                                       max(wH + wV + wD1 + wD2, 0.001);
                            yOut = clamp(e + (e - sm) * 0.72, mnAll * 0.96, min(1.0, mxAll * 1.04));
                        }
                    }
                }
                float2 uvp = texUV.Sample(samp, sampleUv) - float2(0.5, 0.5);
                float r = yOut + 1.59603 * uvp.y;
                float g = yOut - 0.39176 * uvp.x - 0.81297 * uvp.y;
                float bOut = yOut + 2.01723 * uvp.x;
                float3 rgb = saturate(float3(r, g, bOut));
                return float4(gradeColor(rgb, uv), 1.0);
            }
        )";

        ID3DBlob* vsBlob = nullptr;
        ID3DBlob* psBlob = nullptr;
        ID3DBlob* errBlob = nullptr;
        if (FAILED(compileFn(kVsSrc, std::strlen(kVsSrc), nullptr, nullptr, nullptr, "main", "vs_4_0", 0, 0, &vsBlob, &errBlob))) {
            if (errBlob) errBlob->Release();
            return;
        }
        if (FAILED(compileFn(kPsSrc, std::strlen(kPsSrc), nullptr, nullptr, nullptr, "main", "ps_4_0", 0, 0, &psBlob, &errBlob))) {
            if (errBlob) errBlob->Release();
            vsBlob->Release();
            return;
        }

        d3dDevice_->CreateVertexShader(vsBlob->GetBufferPointer(), vsBlob->GetBufferSize(), nullptr, &vs_);
        d3dDevice_->CreatePixelShader(psBlob->GetBufferPointer(), psBlob->GetBufferSize(), nullptr, &ps_);
        vsBlob->Release();
        psBlob->Release();

        D3D11_BUFFER_DESC cbd{};
        cbd.ByteWidth = sizeof(CasConstants);
        cbd.Usage = D3D11_USAGE_DYNAMIC;
        cbd.BindFlags = D3D11_BIND_CONSTANT_BUFFER;
        cbd.CPUAccessFlags = D3D11_CPU_ACCESS_WRITE;
        d3dDevice_->CreateBuffer(&cbd, nullptr, &psCb_);

        D3D11_SAMPLER_DESC sd{};
        sd.Filter = D3D11_FILTER_MIN_MAG_MIP_LINEAR;
        sd.AddressU = D3D11_TEXTURE_ADDRESS_CLAMP;
        sd.AddressV = D3D11_TEXTURE_ADDRESS_CLAMP;
        sd.AddressW = D3D11_TEXTURE_ADDRESS_CLAMP;
        d3dDevice_->CreateSamplerState(&sd, &sampler_);

        d3dReady_ = (vs_ && ps_ && psCb_ && sampler_ && rtv_);
    }

    bool renderD3DNv12Locked(const DecodedFrame& f, bool fillScreen, int sharpMode, int colorMode) {
        if (!d3dDevice_ || !d3dContext_ || !swapChain_ || !rtv_) return false;
        if (texW_ != f.width || texH_ != f.height || !yTex_ || !uvTex_) {
            releaseTexturesLocked();
            D3D11_TEXTURE2D_DESC td{};
            td.Width = f.width;
            td.Height = f.height;
            td.MipLevels = 1;
            td.ArraySize = 1;
            td.Format = DXGI_FORMAT_R8_UNORM;
            td.SampleDesc.Count = 1;
            td.Usage = D3D11_USAGE_DYNAMIC;
            td.BindFlags = D3D11_BIND_SHADER_RESOURCE;
            td.CPUAccessFlags = D3D11_CPU_ACCESS_WRITE;
            if (FAILED(d3dDevice_->CreateTexture2D(&td, nullptr, &yTex_))) return false;
            d3dDevice_->CreateShaderResourceView(yTex_, nullptr, &ySrv_);

            td.Width = std::max(1, f.width / 2);
            td.Height = std::max(1, f.height / 2);
            td.Format = DXGI_FORMAT_R8G8_UNORM;
            if (FAILED(d3dDevice_->CreateTexture2D(&td, nullptr, &uvTex_))) return false;
            d3dDevice_->CreateShaderResourceView(uvTex_, nullptr, &uvSrv_);
            texW_ = f.width;
            texH_ = f.height;
        }

        D3D11_MAPPED_SUBRESOURCE mr{};
        if (SUCCEEDED(d3dContext_->Map(yTex_, 0, D3D11_MAP_WRITE_DISCARD, 0, &mr))) {
            for (int r = 0; r < f.height; ++r) {
                std::memcpy(static_cast<uint8_t*>(mr.pData) + static_cast<size_t>(r) * mr.RowPitch,
                            f.yPlane.data() + static_cast<size_t>(r) * f.width, f.width);
            }
            d3dContext_->Unmap(yTex_, 0);
        }
        if (SUCCEEDED(d3dContext_->Map(uvTex_, 0, D3D11_MAP_WRITE_DISCARD, 0, &mr))) {
            int uvH = f.height / 2;
            for (int r = 0; r < uvH; ++r) {
                std::memcpy(static_cast<uint8_t*>(mr.pData) + static_cast<size_t>(r) * mr.RowPitch,
                            f.uvPlane.data() + static_cast<size_t>(r) * f.width, f.width);
            }
            d3dContext_->Unmap(uvTex_, 0);
        }

        RECT dst{};
        computeTargetRect(f.width, f.height, fillScreen, dst);
        if (psCb_ && SUCCEEDED(d3dContext_->Map(psCb_, 0, D3D11_MAP_WRITE_DISCARD, 0, &mr))) {
            auto* cb = static_cast<CasConstants*>(mr.pData);
            cb->texelW = 1.0f / static_cast<float>(std::max(16, f.width));
            cb->texelH = 1.0f / static_cast<float>(std::max(16, f.height));
            cb->colorOn = (colorMode > 0 && colorMode < 8) ? 1.0f : 0.0f;
            cb->mode = static_cast<float>(sharpMode);
            const ColorPreset& cp = colorPresetFor(colorMode);
            float whiteSpan = std::max(0.05f, cp.white - cp.black);
            cb->gradeA[0] = cp.black;
            cb->gradeA[1] = 1.0f / whiteSpan;
            cb->gradeA[2] = cp.contrast;
            cb->gradeA[3] = cp.saturation;
            cb->gradeB[0] = cp.vibrance;
            cb->gradeB[1] = cp.lift;
            cb->gradeB[2] = cp.vignette;
            cb->gradeB[3] = cp.scanlines;
            cb->gradeTint[0] = cp.tint[0];
            cb->gradeTint[1] = cp.tint[1];
            cb->gradeTint[2] = cp.tint[2];
            cb->gradeTint[3] = 0.0f;
            cb->gradeShadow[0] = cp.shadow[0];
            cb->gradeShadow[1] = cp.shadow[1];
            cb->gradeShadow[2] = cp.shadow[2];
            cb->gradeShadow[3] = 0.0f;
            cb->gradeLight[0] = cp.light[0];
            cb->gradeLight[1] = cp.light[1];
            cb->gradeLight[2] = cp.light[2];
            cb->gradeLight[3] = 0.0f;
            cb->gradeRows = static_cast<float>(std::max<long>(16L, dst.bottom - dst.top)) * 0.5f;
            cb->pad0 = cb->pad1 = cb->pad2 = 0.0f;
            d3dContext_->Unmap(psCb_, 0);
        }

        float clearColor[4] = {0.02f, 0.03f, 0.05f, 1.0f};
        d3dContext_->OMSetRenderTargets(1, &rtv_, nullptr);
        d3dContext_->ClearRenderTargetView(rtv_, clearColor);

        D3D11_VIEWPORT vp{};
        vp.TopLeftX = static_cast<float>(dst.left);
        vp.TopLeftY = static_cast<float>(dst.top);
        vp.Width = static_cast<float>(dst.right - dst.left);
        vp.Height = static_cast<float>(dst.bottom - dst.top);
        vp.MaxDepth = 1.0f;
        d3dContext_->RSSetViewports(1, &vp);

        ID3D11ShaderResourceView* srvs[2] = {ySrv_, uvSrv_};
        d3dContext_->IASetPrimitiveTopology(D3D11_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
        d3dContext_->IASetInputLayout(nullptr);
        d3dContext_->VSSetShader(vs_, nullptr, 0);
        d3dContext_->PSSetShader(ps_, nullptr, 0);
        d3dContext_->PSSetConstantBuffers(0, 1, &psCb_);
        d3dContext_->PSSetShaderResources(0, 2, srvs);
        d3dContext_->PSSetSamplers(0, 1, &sampler_);
        d3dContext_->Draw(3, 0);
        swapChain_->Present(0, 0);
        return true;
    }

    void renderGdiFallbackLocked(const DecodedFrame& f, bool fillScreen) {
        int w = f.width, h = f.height;
        const std::vector<uint8_t>* bgra = &f.bgraFallback;
        std::vector<uint8_t> conv;
        if (f.isNv12) {
            conv.resize(static_cast<size_t>(w) * h * 4);
            auto clampByte = [](int v) -> uint8_t { return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v)); };
            for (int r = 0; r < h; ++r) {
                const uint8_t* yRow = f.yPlane.data() + static_cast<size_t>(r) * w;
                const uint8_t* uvRow = f.uvPlane.data() + static_cast<size_t>(r / 2) * w;
                uint8_t* dstRow = conv.data() + static_cast<size_t>(r) * w * 4;
                for (int c = 0; c < w; ++c) {
                    int y = 298 * (static_cast<int>(yRow[c]) - 16);
                    int u = static_cast<int>(uvRow[(c & ~1) + 0]) - 128;
                    int v = static_cast<int>(uvRow[(c & ~1) + 1]) - 128;
                    dstRow[c * 4 + 0] = clampByte((y + 516 * u + 128) >> 8);
                    dstRow[c * 4 + 1] = clampByte((y - 100 * u - 208 * v + 128) >> 8);
                    dstRow[c * 4 + 2] = clampByte((y + 409 * v + 128) >> 8);
                    dstRow[c * 4 + 3] = 255;
                }
            }
            bgra = &conv;
        }
        if (bgra->empty()) return;

        HDC hdc = GetDC(hwnd_);
        if (!hdc) return;
        BITMAPINFO bmi{};
        bmi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
        bmi.bmiHeader.biWidth = w;
        bmi.bmiHeader.biHeight = -h; // top-down
        bmi.bmiHeader.biPlanes = 1;
        bmi.bmiHeader.biBitCount = 32;
        bmi.bmiHeader.biCompression = BI_RGB;

        RECT dst{};
        computeTargetRect(w, h, fillScreen, dst);
        if (!fillScreen) {
            RECT full{0, 0, viewW_, viewH_};
            HBRUSH bg = CreateSolidBrush(RGB(5, 8, 13));
            FillRect(hdc, &full, bg);
            DeleteObject(bg);
        }
        SetStretchBltMode(hdc, HALFTONE);
        StretchDIBits(hdc, dst.left, dst.top, dst.right - dst.left, dst.bottom - dst.top,
                      0, 0, w, h, bgra->data(), &bmi, DIB_RGB_COLORS, SRCCOPY);
        ReleaseDC(hwnd_, hdc);
    }

    std::mutex mtx_;
    HWND hwnd_ = nullptr;
    int viewW_ = 0, viewH_ = 0;
    bool d3dReady_ = false;
    ID3D11Device* d3dDevice_ = nullptr;
    ID3D11DeviceContext* d3dContext_ = nullptr;
    IDXGISwapChain* swapChain_ = nullptr;
    ID3D11RenderTargetView* rtv_ = nullptr;
    ID3D11VertexShader* vs_ = nullptr;
    ID3D11PixelShader* ps_ = nullptr;
    ID3D11Buffer* psCb_ = nullptr;
    ID3D11SamplerState* sampler_ = nullptr;
    ID3D11Texture2D* yTex_ = nullptr;
    ID3D11Texture2D* uvTex_ = nullptr;
    ID3D11ShaderResourceView* ySrv_ = nullptr;
    ID3D11ShaderResourceView* uvSrv_ = nullptr;
    int texW_ = 0, texH_ = 0;
};

std::vector<sockaddr_in> getBroadcastTargets() {
    std::vector<sockaddr_in> targets;
    ULONG bufLen = 16384;
    std::vector<uint8_t> buf(bufLen);
    if (GetAdaptersAddresses(AF_INET, GAA_FLAG_INCLUDE_PREFIX, nullptr,
                             reinterpret_cast<PIP_ADAPTER_ADDRESSES>(buf.data()), &bufLen) == NO_ERROR) {
        for (auto* a = reinterpret_cast<PIP_ADAPTER_ADDRESSES>(buf.data()); a; a = a->Next) {
            if (a->OperStatus != IfOperStatusUp || a->IfType == IF_TYPE_SOFTWARE_LOOPBACK) continue;
            for (auto* ua = a->FirstUnicastAddress; ua; ua = ua->Next) {
                if (ua->Address.lpSockaddr->sa_family != AF_INET) continue;
                auto* sin = reinterpret_cast<sockaddr_in*>(ua->Address.lpSockaddr);
                uint32_t ip = ntohl(sin->sin_addr.s_addr);
                uint8_t prefixLen = std::min<uint8_t>(ua->OnLinkPrefixLength, 32);
                uint32_t mask = prefixLen == 0 ? 0 : (0xFFFFFFFFu << (32 - prefixLen));
                uint32_t bcast = ip | (~mask);
                sockaddr_in b{};
                b.sin_family = AF_INET;
                b.sin_port = htons(DISCOVERY_PORT);
                b.sin_addr.s_addr = htonl(bcast);
                targets.push_back(b);
            }
        }
    }
    sockaddr_in globalBcast{};
    globalBcast.sin_family = AF_INET;
    globalBcast.sin_port = htons(DISCOVERY_PORT);
    globalBcast.sin_addr.s_addr = INADDR_BROADCAST;
    targets.push_back(globalBcast);
    return targets;
}

std::string getLocalIpSummary() {
    std::string out;
    ULONG bufLen = 16384;
    std::vector<uint8_t> buf(bufLen);
    if (GetAdaptersAddresses(AF_INET, 0, nullptr, reinterpret_cast<PIP_ADAPTER_ADDRESSES>(buf.data()), &bufLen) == NO_ERROR) {
        for (auto* a = reinterpret_cast<PIP_ADAPTER_ADDRESSES>(buf.data()); a; a = a->Next) {
            if (a->OperStatus != IfOperStatusUp || a->IfType == IF_TYPE_SOFTWARE_LOOPBACK) continue;
            for (auto* ua = a->FirstUnicastAddress; ua; ua = ua->Next) {
                if (ua->Address.lpSockaddr->sa_family != AF_INET) continue;
                char ipStr[INET_ADDRSTRLEN]{};
                auto* sin = reinterpret_cast<sockaddr_in*>(ua->Address.lpSockaddr);
                inet_ntop(AF_INET, &sin->sin_addr, ipStr, sizeof(ipStr));
                if (!out.empty()) out += ", ";
                out += ipStr;
            }
        }
    }
    return out.empty() ? "Connect PC to Wi-Fi or Phone Hotspot" : out;
}

// Application controller owning discovery, UDP streaming, Media Foundation decoding, and XInput
class PcReceiverApp {
public:
    HWND mainHwnd = nullptr;
    HWND lobbyPanel = nullptr;
    HWND playPanel = nullptr;
    HWND videoCanvas = nullptr;
    HWND listHosts = nullptr;
    HWND editIp = nullptr;
    HWND editPin = nullptr;
    HWND labelStatus = nullptr;
    HWND labelLocalIp = nullptr;
    HWND labelStats = nullptr;
    HWND btnFit = nullptr;
    HWND btnSharp = nullptr;
    HWND btnColor = nullptr;
    HWND btnTouch = nullptr;
    HWND btnMute = nullptr;
    HWND btnFullscreen = nullptr;
    HFONT uiFont = nullptr;
    HFONT boldFont = nullptr;

    std::atomic<bool> running{true};
    std::atomic<bool> streaming{false};
    std::atomic<bool> fillScreen{false};
    std::atomic<int> sharpMode{1}; // 0=Off, 1=CAS, 2=FSR1, 3=NIS, 4=Pixel
    std::atomic<int> colorMode{0}; // 0=Off .. 7=Retro
    std::atomic<bool> touchEnabled{true};
    std::atomic<bool> padEnabled{true};
    std::atomic<bool> gamepadSeen{false};

    VideoRenderer renderer;
    MFVideoDecoder videoDecoder;
    MFAudioPlayer audioPlayer;

    std::mutex hostsMtx;
    std::vector<DiscoveredHost> hosts;

    std::mutex frameMtx;
    DecodedFrame latestFrame;
    std::atomic<bool> frameReady{false};

    std::mutex statsMtx;
    std::string pendingStatusMsg;
    std::string pendingStatsText = "Display Link";
    int currentStreamW = 1280;
    int currentStreamH = 720;

    SOCKET streamSock = INVALID_SOCKET;
    sockaddr_in hostAddr{};
    std::atomic<bool> tcpMode{false};
    std::mutex tcpSendMtx;
    std::atomic<int> pingMs{0};
    std::atomic<int> droppedTotal{0};
    std::atomic<int> pendingDrops{0};

    std::thread discThread;
    std::thread streamThread;
    std::thread pingThread;
    std::thread xinputThread;

    typedef DWORD (WINAPI* PFN_XInputGetState)(DWORD, XINPUT_STATE*);
    PFN_XInputGetState pfnXInputGetState = nullptr;

    void initXInput() {
        HMODULE mod = LoadLibraryA("xinput1_4.dll");
        if (!mod) mod = LoadLibraryA("xinput9_1_0.dll");
        if (mod) {
            pfnXInputGetState = reinterpret_cast<PFN_XInputGetState>(reinterpret_cast<void*>(GetProcAddress(mod, "XInputGetState")));
        }
    }

    void startDiscovery() {
        if (discThread.joinable()) return;
        discThread = std::thread([this] { discoveryLoop(); });
    }

    void connect(const std::string& ip, int port, const std::string& pin) {
        disconnect();
        tcpMode.store(false);
        streaming.store(true);
        droppedTotal.store(0);
        pendingDrops.store(0);
        pingMs.store(0);
        setStatus("Connecting to " + ip + ":" + std::to_string(port) + "...");
        streamThread = std::thread([this, ip, port, pin] { runStreamLoop(ip, port, pin); });
    }

    void connectAdb(const std::string& pin) {
        disconnect();
        tcpMode.store(true);
        streaming.store(true);
        droppedTotal.store(0);
        pendingDrops.store(0);
        pingMs.store(0);
        setStatus("Setting up USB (ADB) tunnel...");
        streamThread = std::thread([this, pin] { runAdbStreamLoop(pin); });
    }

    void sendControlPacket(const std::vector<uint8_t>& pkt) {
        if (streamSock == INVALID_SOCKET) return;
        if (tcpMode.load()) {
            std::lock_guard<std::mutex> lock(tcpSendMtx);
            if (streamSock == INVALID_SOCKET) return;
            uint8_t lenBuf[4];
            writeU32BE(lenBuf, static_cast<uint32_t>(pkt.size()));
            send(streamSock, reinterpret_cast<const char*>(lenBuf), 4, 0);
            send(streamSock, reinterpret_cast<const char*>(pkt.data()), static_cast<int>(pkt.size()), 0);
        } else {
            sendto(streamSock, reinterpret_cast<const char*>(pkt.data()), static_cast<int>(pkt.size()), 0,
                   reinterpret_cast<const sockaddr*>(&hostAddr), sizeof(hostAddr));
        }
    }

    void disconnect() {
        bool wasStreaming = streaming.exchange(false);
        if (wasStreaming && streamSock != INVALID_SOCKET) {
            auto bye = packPacket(TYPE_BYE);
            sendControlPacket(bye);
            uint8_t gp[13]{};
            auto gpRelease = packPacket(TYPE_GAMEPAD, 0, 0, 0, 1, 0, gp, sizeof(gp));
            sendControlPacket(gpRelease);
        }
        if (streamSock != INVALID_SOCKET) {
            closesocket(streamSock);
            streamSock = INVALID_SOCKET;
        }
        if (pingThread.joinable()) pingThread.join();
        if (xinputThread.joinable()) xinputThread.join();
        if (streamThread.joinable()) streamThread.join();
        audioPlayer.stop();
        videoDecoder.release();
        gamepadSeen.store(false);
        PostMessageW(mainHwnd, WM_APP_STATE, 0, 0);
    }

    void shutdown() {
        running.store(false);
        disconnect();
        if (discThread.joinable()) discThread.join();
        renderer.shutdown();
    }

    void sendTouch(uint8_t action, int mouseX, int mouseY) {
        if (!streaming.load() || !touchEnabled.load() || streamSock == INVALID_SOCKET) return;
        RECT r{};
        renderer.computeTargetRect(currentStreamW, currentStreamH, fillScreen.load(), r);
        int rw = std::max(1L, r.right - r.left);
        int rh = std::max(1L, r.bottom - r.top);
        float xn = std::clamp(static_cast<float>(mouseX - r.left) / rw, 0.0f, 1.0f);
        float yn = std::clamp(static_cast<float>(mouseY - r.top) / rh, 0.0f, 1.0f);

        uint8_t payload[9];
        payload[0] = action;
        uint32_t xb, yb;
        std::memcpy(&xb, &xn, 4);
        std::memcpy(&yb, &yn, 4);
        writeU32BE(payload + 1, xb);
        writeU32BE(payload + 5, yb);
        auto pkt = packPacket(TYPE_TOUCH, 0, 0, 0, 1, 0, payload, sizeof(payload));
        sendControlPacket(pkt);
    }

    void requestKeyframe() {
        if (!streaming.load() || streamSock == INVALID_SOCKET) return;
        auto pkt = packPacket(TYPE_REQ_IDR);
        sendControlPacket(pkt);
    }

private:
    void setStatus(const std::string& msg) {
        {
            std::lock_guard<std::mutex> lock(statsMtx);
            pendingStatusMsg = msg;
        }
        if (mainHwnd) PostMessageW(mainHwnd, WM_APP_STATUS, 0, 0);
    }

    void discoveryLoop() {
        SOCKET sock = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
        if (sock == INVALID_SOCKET) return;
        BOOL yes = TRUE;
        setsockopt(sock, SOL_SOCKET, SO_REUSEADDR, reinterpret_cast<const char*>(&yes), sizeof(yes));
        setsockopt(sock, SOL_SOCKET, SO_BROADCAST, reinterpret_cast<const char*>(&yes), sizeof(yes));
        DWORD timeoutMs = 800;
        setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char*>(&timeoutMs), sizeof(timeoutMs));

        sockaddr_in bindAddr{};
        bindAddr.sin_family = AF_INET;
        bindAddr.sin_port = htons(DISCOVERY_PORT);
        bindAddr.sin_addr.s_addr = INADDR_ANY;
        if (bind(sock, reinterpret_cast<sockaddr*>(&bindAddr), sizeof(bindAddr)) == SOCKET_ERROR) {
            bindAddr.sin_port = 0;
            bind(sock, reinterpret_cast<sockaddr*>(&bindAddr), sizeof(bindAddr));
        }

        auto probe = packPacket(TYPE_DISCOVER_PROBE);
        uint64_t lastProbe = 0;
        uint8_t buf[2048];

        while (running.load()) {
            if (streaming.load()) {
                Sleep(250);
                continue;
            }
            uint64_t now = nowMs();
            if (now - lastProbe >= 1200) {
                lastProbe = now;
                for (const auto& tgt : getBroadcastTargets()) {
                    sendto(sock, reinterpret_cast<const char*>(probe.data()), static_cast<int>(probe.size()), 0,
                           reinterpret_cast<const sockaddr*>(&tgt), sizeof(tgt));
                }
                std::lock_guard<std::mutex> lock(hostsMtx);
                size_t prev = hosts.size();
                hosts.erase(std::remove_if(hosts.begin(), hosts.end(),
                                           [now](const DiscoveredHost& h) { return now - h.seenAtMs > 4500; }),
                            hosts.end());
                if (hosts.size() != prev && mainHwnd) PostMessageW(mainHwnd, WM_APP_HOSTS, 0, 0);
            }

            sockaddr_in from{};
            int fromLen = sizeof(from);
            int n = recvfrom(sock, reinterpret_cast<char*>(buf), sizeof(buf), 0,
                             reinterpret_cast<sockaddr*>(&from), &fromLen);
            if (n <= 0) continue;
            PacketHeader hdr{};
            if (!parseHeader(buf, static_cast<size_t>(n), hdr) || hdr.type != TYPE_DISCOVER_BEACON) continue;

            char ipBuf[INET_ADDRSTRLEN]{};
            inet_ntop(AF_INET, &from.sin_addr, ipBuf, sizeof(ipBuf));
            std::string json(reinterpret_cast<const char*>(buf + hdr.payloadOffset), hdr.payloadLength);

            DiscoveredHost h;
            h.id = jsonString(json, "id", ipBuf);
            h.address = ipBuf;
            h.name = jsonString(json, "name", "Orion Phone");
            h.game = jsonString(json, "game", "Game");
            h.port = jsonInt(json, "port", DEFAULT_STREAM_PORT);
            h.width = jsonInt(json, "w", 1280);
            h.height = jsonInt(json, "h", 720);
            h.fps = jsonInt(json, "fps", 60);
            h.pinRequired = jsonBool(json, "pin", false);
            h.audio = jsonBool(json, "aud", false);
            h.seenAtMs = nowMs();

            {
                std::lock_guard<std::mutex> lock(hostsMtx);
                bool updated = false;
                for (auto& existing : hosts) {
                    if (existing.id == h.id) {
                        existing = h;
                        updated = true;
                        break;
                    }
                }
                if (!updated) hosts.push_back(h);
            }
            if (mainHwnd) PostMessageW(mainHwnd, WM_APP_HOSTS, 0, 0);
        }
        closesocket(sock);
    }

    static bool recvExact(SOCKET s, uint8_t* dst, size_t len) {
        size_t got = 0;
        while (got < len) {
            int n = recv(s, reinterpret_cast<char*>(dst + got), static_cast<int>(len - got), 0);
            if (n <= 0) return false;
            got += static_cast<size_t>(n);
        }
        return true;
    }

    static bool readTcpFrame(SOCKET s, std::vector<uint8_t>& out) {
        uint8_t hdr[4];
        if (!recvExact(s, hdr, 4)) return false;
        uint32_t len = readU32BE(hdr);
        if (len < HEADER_BYTES || len > 1048576u) return false;
        out.resize(len);
        return recvExact(s, out.data(), len);
    }

    void runAdbStreamLoop(const std::string& pin) {
        CoInitializeEx(nullptr, COINIT_MULTITHREADED);

        STARTUPINFOW si{};
        si.cb = sizeof(si);
        PROCESS_INFORMATION pi{};
        std::wstring cmd = L"adb.exe forward tcp:" + std::to_wstring(DEFAULT_STREAM_PORT) + L" tcp:" + std::to_wstring(DEFAULT_STREAM_PORT);
        if (CreateProcessW(nullptr, cmd.data(), nullptr, nullptr, FALSE, CREATE_NO_WINDOW, nullptr, nullptr, &si, &pi)) {
            WaitForSingleObject(pi.hProcess, 4000);
            DWORD exitCode = 1;
            GetExitCodeProcess(pi.hProcess, &exitCode);
            CloseHandle(pi.hProcess);
            CloseHandle(pi.hThread);
            if (exitCode != 0) {
                setStatus("ADB forward failed. Enable USB Debugging on phone & connect USB cable.");
                streaming.store(false);
                CoUninitialize();
                return;
            }
        } else {
            setStatus("adb.exe not found. Put adb.exe in PATH or this folder (or use Wi-Fi / USB Tethering).");
            streaming.store(false);
            CoUninitialize();
            return;
        }

        SOCKET sock = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
        if (sock == INVALID_SOCKET) {
            setStatus("Failed to open TCP socket");
            streaming.store(false);
            CoUninitialize();
            return;
        }
        BOOL nodelay = TRUE;
        setsockopt(sock, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char*>(&nodelay), sizeof(nodelay));
        int rcvBuf = 1024 * 1024;
        setsockopt(sock, SOL_SOCKET, SO_RCVBUF, reinterpret_cast<const char*>(&rcvBuf), sizeof(rcvBuf));

        sockaddr_in dst{};
        dst.sin_family = AF_INET;
        dst.sin_port = htons(DEFAULT_STREAM_PORT);
        inet_pton(AF_INET, "127.0.0.1", &dst.sin_addr);
        if (::connect(sock, reinterpret_cast<sockaddr*>(&dst), sizeof(dst)) == SOCKET_ERROR) {
            closesocket(sock);
            setStatus("Could not reach Orion Display Link over USB. Start streaming in Orion first.");
            streaming.store(false);
            CoUninitialize();
            return;
        }
        streamSock = sock;

        char pcName[MAX_COMPUTERNAME_LENGTH + 1]{};
        DWORD pcLen = sizeof(pcName);
        GetComputerNameA(pcName, &pcLen);
        std::string devName = (pcName[0] ? std::string(pcName) : "Windows PC") + " (USB)";
        std::string helloJson = "{\"v\":1,\"name\":\"" + jsonEscape(devName) + "\",\"pin\":\"" + jsonEscape(pin) + "\"}";
        auto helloPkt = packPacket(TYPE_HELLO, 0, 0, 0, 1, 0,
                                   reinterpret_cast<const uint8_t*>(helloJson.data()), helloJson.size());
        sendControlPacket(helloPkt);

        HelloAck ack{};
        std::vector<uint8_t> frame;
        if (!readTcpFrame(sock, frame)) {
            closesocket(sock);
            streamSock = INVALID_SOCKET;
            setStatus("USB (ADB) handshake failed");
            streaming.store(false);
            CoUninitialize();
            return;
        }
        PacketHeader ackHdr{};
        if (parseHeader(frame.data(), frame.size(), ackHdr) && ackHdr.type == TYPE_HELLO_ACK) {
            std::string json(reinterpret_cast<const char*>(frame.data() + ackHdr.payloadOffset), ackHdr.payloadLength);
            if (!jsonBool(json, "ok", false)) {
                setStatus(jsonString(json, "error", "Host rejected connection"));
                closesocket(sock);
                streamSock = INVALID_SOCKET;
                streaming.store(false);
                CoUninitialize();
                return;
            }
            ack.ok = true;
            ack.width = jsonInt(json, "width", 1280);
            ack.height = jsonInt(json, "height", 720);
            ack.fps = jsonInt(json, "fps", 60);
            ack.audio = jsonBool(json, "audio", false);
            ack.spsPps = decodeBase64(jsonString(json, "spsPps", ""));
            ack.audioConfig = decodeBase64(jsonString(json, "audioCfg", ""));
        }

        if (!streaming.load() || !ack.ok) {
            closesocket(sock);
            streamSock = INVALID_SOCKET;
            streaming.store(false);
            CoUninitialize();
            return;
        }

        currentStreamW = std::max(16, ack.width);
        currentStreamH = std::max(16, ack.height);
        if (!videoDecoder.init(currentStreamW, currentStreamH, ack.spsPps)) {
            setStatus("Windows H.264 decoder failed to initialize");
            closesocket(sock);
            streamSock = INVALID_SOCKET;
            streaming.store(false);
            CoUninitialize();
            return;
        }

        if (ack.audio) audioPlayer.start(ack.audioConfig);
        PostMessageW(mainHwnd, WM_APP_STATE, 1, 0);
        requestKeyframe();

        pingThread = std::thread([this] { pingLoop(); });
        xinputThread = std::thread([this] { xinputLoop(); });

        DecodedFrame decoded;
        uint64_t statStart = nowMs();
        int framesInWin = 0;
        uint64_t bytesInWin = 0;

        while (streaming.load() && readTcpFrame(sock, frame)) {
            uint64_t now = nowMs();
            bytesInWin += frame.size();
            PacketHeader hdr{};
            if (!parseHeader(frame.data(), frame.size(), hdr)) continue;

            if (hdr.type == TYPE_VIDEO_FRAG) {
                bool isKey = (hdr.flags & FLAG_KEY_FRAME) != 0;
                if (videoDecoder.decode(frame.data() + hdr.payloadOffset, hdr.payloadLength, hdr.stampMs, isKey, decoded)) {
                    currentStreamW = decoded.width;
                    currentStreamH = decoded.height;
                    {
                        std::lock_guard<std::mutex> lock(frameMtx);
                        latestFrame = std::move(decoded);
                        frameReady.store(true);
                    }
                    PostMessageW(mainHwnd, WM_APP_FRAME, 0, 0);
                    ++framesInWin;
                } else {
                    requestKeyframe();
                }
            } else if (hdr.type == TYPE_AUDIO_AAC) {
                if (hdr.payloadLength > 0) {
                    if ((hdr.flags & FLAG_HAS_CONFIG) != 0) {
                        if (!audioPlayer.isActive()) {
                            std::vector<uint8_t> cfg(frame.data() + hdr.payloadOffset, frame.data() + hdr.payloadOffset + hdr.payloadLength);
                            audioPlayer.start(cfg);
                        }
                    } else {
                        if (!audioPlayer.isActive()) audioPlayer.start(ack.audioConfig);
                        audioPlayer.offer(frame.data() + hdr.payloadOffset, hdr.payloadLength);
                    }
                }
            } else if (hdr.type == TYPE_PONG) {
                if (hdr.payloadLength >= 8) {
                    uint64_t sentAt = readU64BE(frame.data() + hdr.payloadOffset);
                    pingMs.store(static_cast<int>(std::clamp<int64_t>(static_cast<int64_t>(now - sentAt), 0, 9999)));
                }
            } else if (hdr.type == TYPE_BYE) {
                setStatus("Host stopped Display Link");
                break;
            }

            if (now - statStart >= 500) {
                int fpsNow = static_cast<int>(framesInWin * 1000.0 / (now - statStart));
                double mbpsNow = (bytesInWin * 8.0 / ((now - statStart) / 1000.0)) / 1000000.0;
                char buf[160];
                std::snprintf(buf, sizeof(buf), "USB %dp %d FPS · %dms · %.1f Mbps%s",
                              currentStreamH, fpsNow, pingMs.load(), mbpsNow,
                              gamepadSeen.load() ? " · XInput ON" : "");
                {
                    std::lock_guard<std::mutex> lock(statsMtx);
                    pendingStatsText = buf;
                }
                PostMessageW(mainHwnd, WM_APP_STATUS, 1, 0);
                framesInWin = 0;
                bytesInWin = 0;
                statStart = now;
            }
        }

        streaming.store(false);
        if (streamSock != INVALID_SOCKET) {
            closesocket(streamSock);
            streamSock = INVALID_SOCKET;
        }
        audioPlayer.stop();
        videoDecoder.release();
        PostMessageW(mainHwnd, WM_APP_STATE, 0, 0);
        CoUninitialize();
    }

    void runStreamLoop(const std::string& ip, int port, const std::string& pin) {
        CoInitializeEx(nullptr, COINIT_MULTITHREADED);

        SOCKET sock = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
        if (sock == INVALID_SOCKET) {
            setStatus("Failed to open UDP socket");
            streaming.store(false);
            CoUninitialize();
            return;
        }
        int rcvBuf = 1024 * 1024;
        setsockopt(sock, SOL_SOCKET, SO_RCVBUF, reinterpret_cast<const char*>(&rcvBuf), sizeof(rcvBuf));
        DWORD timeoutMs = 400;
        setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char*>(&timeoutMs), sizeof(timeoutMs));

        sockaddr_in dst{};
        dst.sin_family = AF_INET;
        dst.sin_port = htons(static_cast<uint16_t>(port));
        if (inet_pton(AF_INET, ip.c_str(), &dst.sin_addr) != 1) {
            closesocket(sock);
            setStatus("Invalid IP address: " + ip);
            streaming.store(false);
            CoUninitialize();
            return;
        }
        hostAddr = dst;
        streamSock = sock;

        char pcName[MAX_COMPUTERNAME_LENGTH + 1]{};
        DWORD pcLen = sizeof(pcName);
        GetComputerNameA(pcName, &pcLen);
        std::string devName = pcName[0] ? std::string(pcName) : "Windows PC";
        std::string helloJson = "{\"v\":1,\"name\":\"" + jsonEscape(devName) + "\",\"pin\":\"" + jsonEscape(pin) + "\"}";
        auto helloPkt = packPacket(TYPE_HELLO, 0, 0, 0, 1, 0,
                                   reinterpret_cast<const uint8_t*>(helloJson.data()), helloJson.size());

        HelloAck ack{};
        uint8_t rxBuf[4096];
        uint64_t startMs = nowMs();
        uint64_t lastHello = 0;

        while (streaming.load() && !ack.ok) {
            uint64_t now = nowMs();
            if (now - startMs > 5000) {
                setStatus("Timed out waiting for Orion host (" + ip + ":" + std::to_string(port) + "). Check Wi-Fi / Hotspot.");
                closesocket(sock);
                streamSock = INVALID_SOCKET;
                streaming.store(false);
                CoUninitialize();
                return;
            }
            if (now - lastHello >= 350) {
                lastHello = now;
                sendto(sock, reinterpret_cast<const char*>(helloPkt.data()), static_cast<int>(helloPkt.size()), 0,
                       reinterpret_cast<const sockaddr*>(&dst), sizeof(dst));
            }
            sockaddr_in from{};
            int fromLen = sizeof(from);
            int n = recvfrom(sock, reinterpret_cast<char*>(rxBuf), sizeof(rxBuf), 0,
                             reinterpret_cast<sockaddr*>(&from), &fromLen);
            if (n <= 0) continue;
            PacketHeader hdr{};
            if (!parseHeader(rxBuf, static_cast<size_t>(n), hdr) || hdr.type != TYPE_HELLO_ACK) continue;

            std::string json(reinterpret_cast<const char*>(rxBuf + hdr.payloadOffset), hdr.payloadLength);
            bool ok = jsonBool(json, "ok", false);
            if (!ok) {
                std::string err = jsonString(json, "error", "Host rejected connection");
                setStatus(err);
                closesocket(sock);
                streamSock = INVALID_SOCKET;
                streaming.store(false);
                CoUninitialize();
                return;
            }
            ack.ok = true;
            ack.width = jsonInt(json, "width", 1280);
            ack.height = jsonInt(json, "height", 720);
            ack.fps = jsonInt(json, "fps", 60);
            ack.audio = jsonBool(json, "audio", false);
            ack.spsPps = decodeBase64(jsonString(json, "spsPps", ""));
            ack.audioConfig = decodeBase64(jsonString(json, "audioCfg", ""));
        }

        if (!streaming.load() || !ack.ok) {
            closesocket(sock);
            streamSock = INVALID_SOCKET;
            CoUninitialize();
            return;
        }

        currentStreamW = std::max(16, ack.width);
        currentStreamH = std::max(16, ack.height);
        if (!videoDecoder.init(currentStreamW, currentStreamH, ack.spsPps)) {
            setStatus("Windows H.264 decoder failed to initialize");
            closesocket(sock);
            streamSock = INVALID_SOCKET;
            streaming.store(false);
            CoUninitialize();
            return;
        }

        if (ack.audio) audioPlayer.start(ack.audioConfig);
        PostMessageW(mainHwnd, WM_APP_STATE, 1, 0);
        requestKeyframe();

        pingThread = std::thread([this] { pingLoop(); });
        xinputThread = std::thread([this] { xinputLoop(); });

        VideoFrameAssembler assembler;
        DecodedFrame decoded;
        uint64_t statStart = nowMs();
        uint64_t lastRx = statStart;
        int framesInWin = 0;
        uint64_t bytesInWin = 0;

        while (streaming.load()) {
            sockaddr_in from{};
            int fromLen = sizeof(from);
            int n = recvfrom(sock, reinterpret_cast<char*>(rxBuf), sizeof(rxBuf), 0,
                             reinterpret_cast<sockaddr*>(&from), &fromLen);
            uint64_t now = nowMs();
            if (n <= 0) {
                if (now - lastRx > 7000) {
                    setStatus("Lost connection to Orion host");
                    break;
                }
                continue;
            }
            lastRx = now;
            bytesInWin += static_cast<uint64_t>(n);

            PacketHeader hdr{};
            if (!parseHeader(rxBuf, static_cast<size_t>(n), hdr)) continue;

            if (hdr.type == TYPE_VIDEO_FRAG) {
                auto step = assembler.feed(hdr, rxBuf, now);
                if (step.droppedFrames > 0) {
                    droppedTotal += step.droppedFrames;
                    pendingDrops += step.droppedFrames;
                }
                if (step.requestIdr) requestKeyframe();
                if (step.hasFrame) {
                    if (videoDecoder.decode(step.data.data(), step.data.size(), step.stampMs, step.keyFrame, decoded)) {
                        currentStreamW = decoded.width;
                        currentStreamH = decoded.height;
                        {
                            std::lock_guard<std::mutex> lock(frameMtx);
                            latestFrame = std::move(decoded);
                            frameReady.store(true);
                        }
                        PostMessageW(mainHwnd, WM_APP_FRAME, 0, 0);
                        ++framesInWin;
                    } else {
                        requestKeyframe();
                    }
                }
            } else if (hdr.type == TYPE_AUDIO_AAC) {
                if (hdr.payloadLength > 0) {
                    if ((hdr.flags & FLAG_HAS_CONFIG) != 0) {
                        if (!audioPlayer.isActive()) {
                            std::vector<uint8_t> cfg(rxBuf + hdr.payloadOffset, rxBuf + hdr.payloadOffset + hdr.payloadLength);
                            audioPlayer.start(cfg);
                        }
                    } else {
                        if (!audioPlayer.isActive()) audioPlayer.start(ack.audioConfig);
                        audioPlayer.offer(rxBuf + hdr.payloadOffset, hdr.payloadLength);
                    }
                }
            } else if (hdr.type == TYPE_PONG) {
                if (hdr.payloadLength >= 8) {
                    uint64_t sentAt = readU64BE(rxBuf + hdr.payloadOffset);
                    int rtt = static_cast<int>(std::clamp<int64_t>(static_cast<int64_t>(now - sentAt), 0, 9999));
                    pingMs.store(rtt);
                }
            } else if (hdr.type == TYPE_BYE) {
                setStatus("Host stopped Display Link");
                break;
            }

            if (now - statStart >= 500) {
                int fpsNow = static_cast<int>(framesInWin * 1000.0 / (now - statStart));
                double mbpsNow = (bytesInWin * 8.0 / ((now - statStart) / 1000.0)) / 1000000.0;
                char buf[160];
                std::snprintf(buf, sizeof(buf), "Wi-Fi %dp %d FPS · %dms · %.1f Mbps%s",
                              currentStreamH, fpsNow, pingMs.load(), mbpsNow,
                              gamepadSeen.load() ? " · XInput ON" : "");
                {
                    std::lock_guard<std::mutex> lock(statsMtx);
                    pendingStatsText = buf;
                }
                PostMessageW(mainHwnd, WM_APP_STATUS, 1, 0);
                framesInWin = 0;
                bytesInWin = 0;
                statStart = now;
            }
        }

        streaming.store(false);
        if (streamSock != INVALID_SOCKET) {
            closesocket(streamSock);
            streamSock = INVALID_SOCKET;
        }
        audioPlayer.stop();
        videoDecoder.release();
        PostMessageW(mainHwnd, WM_APP_STATE, 0, 0);
        CoUninitialize();
    }

    void pingLoop() {
        while (streaming.load()) {
            if (streamSock != INVALID_SOCKET) {
                int drops = pendingDrops.exchange(0);
                uint8_t payload[12];
                writeU64BE(payload, nowMs());
                writeU32BE(payload + 8, static_cast<uint32_t>(std::max(0, drops)));
                auto pkt = packPacket(TYPE_PING, 0, 0, 0, 1, 0, payload, sizeof(payload));
                sendControlPacket(pkt);
            }
            for (int i = 0; i < 10 && streaming.load(); ++i) Sleep(100);
        }
    }

    void xinputLoop() {
        if (!pfnXInputGetState) return;
        XINPUT_GAMEPAD prev{};
        bool hadState = false;
        while (streaming.load()) {
            if (padEnabled.load() && streamSock != INVALID_SOCKET) {
                XINPUT_STATE st{};
                bool gotPad = false;
                for (DWORD slot = 0; slot < 4; ++slot) {
                    if (pfnXInputGetState(slot, &st) == ERROR_SUCCESS) {
                        gotPad = true;
                        break;
                    }
                }
                if (gotPad) {
                    const auto& g = st.Gamepad;
                    if (!hadState || std::memcmp(&g, &prev, sizeof(g)) != 0) {
                        prev = g;
                        hadState = true;
                        gamepadSeen.store(true);

                        uint16_t btns = 0;
                        if (g.wButtons & XINPUT_GAMEPAD_A) btns |= (1 << 0);
                        if (g.wButtons & XINPUT_GAMEPAD_B) btns |= (1 << 1);
                        if (g.wButtons & XINPUT_GAMEPAD_X) btns |= (1 << 2);
                        if (g.wButtons & XINPUT_GAMEPAD_Y) btns |= (1 << 3);
                        if (g.wButtons & XINPUT_GAMEPAD_LEFT_SHOULDER) btns |= (1 << 4);
                        if (g.wButtons & XINPUT_GAMEPAD_RIGHT_SHOULDER) btns |= (1 << 5);
                        if (g.wButtons & XINPUT_GAMEPAD_BACK) btns |= (1 << 6);
                        if (g.wButtons & XINPUT_GAMEPAD_START) btns |= (1 << 7);
                        if (g.wButtons & XINPUT_GAMEPAD_LEFT_THUMB) btns |= (1 << 8);
                        if (g.wButtons & XINPUT_GAMEPAD_RIGHT_THUMB) btns |= (1 << 9);
                        if (g.bLeftTrigger > 128) btns |= (1 << 10);
                        if (g.bRightTrigger > 128) btns |= (1 << 11);

                        uint8_t dpad = 0;
                        if (g.wButtons & XINPUT_GAMEPAD_DPAD_UP) dpad |= DPAD_UP_BIT;
                        if (g.wButtons & XINPUT_GAMEPAD_DPAD_RIGHT) dpad |= DPAD_RIGHT_BIT;
                        if (g.wButtons & XINPUT_GAMEPAD_DPAD_DOWN) dpad |= DPAD_DOWN_BIT;
                        if (g.wButtons & XINPUT_GAMEPAD_DPAD_LEFT) dpad |= DPAD_LEFT_BIT;

                        auto normThumb = [](SHORT v, SHORT dead) -> float {
                            if (std::abs(v) <= dead) return 0.0f;
                            float f = v >= 0 ? (v / 32767.0f) : (v / 32768.0f);
                            return std::clamp(f, -1.0f, 1.0f);
                        };
                        float lx = normThumb(g.sThumbLX, XINPUT_GAMEPAD_LEFT_THUMB_DEADZONE);
                        float ly = -normThumb(g.sThumbLY, XINPUT_GAMEPAD_LEFT_THUMB_DEADZONE);
                        float rx = normThumb(g.sThumbRX, XINPUT_GAMEPAD_RIGHT_THUMB_DEADZONE);
                        float ry = -normThumb(g.sThumbRY, XINPUT_GAMEPAD_RIGHT_THUMB_DEADZONE);
                        uint8_t lt = g.bLeftTrigger > XINPUT_GAMEPAD_TRIGGER_THRESHOLD ? g.bLeftTrigger : 0;
                        uint8_t rt = g.bRightTrigger > XINPUT_GAMEPAD_TRIGGER_THRESHOLD ? g.bRightTrigger : 0;

                        uint8_t payload[13];
                        writeU16BE(payload + 0, btns);
                        payload[2] = dpad;
                        writeU16BE(payload + 3, static_cast<uint16_t>(static_cast<int16_t>(lx * 32767.0f)));
                        writeU16BE(payload + 5, static_cast<uint16_t>(static_cast<int16_t>(ly * 32767.0f)));
                        writeU16BE(payload + 7, static_cast<uint16_t>(static_cast<int16_t>(rx * 32767.0f)));
                        writeU16BE(payload + 9, static_cast<uint16_t>(static_cast<int16_t>(ry * 32767.0f)));
                        payload[11] = lt;
                        payload[12] = rt;

                        auto pkt = packPacket(TYPE_GAMEPAD, 0, 0, 0, 1, 0, payload, sizeof(payload));
                        sendControlPacket(pkt);
                    }
                } else if (hadState) {
                    hadState = false;
                    gamepadSeen.store(false);
                    uint8_t empty[13]{};
                    auto pkt = packPacket(TYPE_GAMEPAD, 0, 0, 0, 1, 0, empty, sizeof(empty));
                    sendControlPacket(pkt);
                }
            }
            Sleep(8);
        }
    }
};

PcReceiverApp g_app;
bool g_isFullscreen = false;
WINDOWPLACEMENT g_prevPlacement{sizeof(g_prevPlacement)};

void toggleFullscreen(HWND hwnd) {
    DWORD style = GetWindowLong(hwnd, GWL_STYLE);
    if (!g_isFullscreen) {
        MONITORINFO mi{sizeof(mi)};
        if (GetWindowPlacement(hwnd, &g_prevPlacement) &&
            GetMonitorInfo(MonitorFromWindow(hwnd, MONITOR_DEFAULTTOPRIMARY), &mi)) {
            SetWindowLong(hwnd, GWL_STYLE, style & ~WS_OVERLAPPEDWINDOW);
            SetWindowPos(hwnd, HWND_TOP,
                         mi.rcMonitor.left, mi.rcMonitor.top,
                         mi.rcMonitor.right - mi.rcMonitor.left,
                         mi.rcMonitor.bottom - mi.rcMonitor.top,
                         SWP_NOOWNERZORDER | SWP_FRAMECHANGED);
            g_isFullscreen = true;
            SetWindowTextW(g_app.btnFullscreen, L"Windowed");
        }
    } else {
        SetWindowLong(hwnd, GWL_STYLE, style | WS_OVERLAPPEDWINDOW);
        SetWindowPlacement(hwnd, &g_prevPlacement);
        SetWindowPos(hwnd, nullptr, 0, 0, 0, 0,
                     SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_NOOWNERZORDER | SWP_FRAMECHANGED);
        g_isFullscreen = false;
        SetWindowTextW(g_app.btnFullscreen, L"Fullscreen");
    }
}

LRESULT CALLBACK VideoCanvasProc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
    switch (msg) {
        case WM_LBUTTONDOWN:
            SetCapture(hwnd);
            g_app.sendTouch(TOUCH_DOWN, GET_X_LPARAM(lp), GET_Y_LPARAM(lp));
            return 0;
        case WM_MOUSEMOVE:
            if (wp & MK_LBUTTON) g_app.sendTouch(TOUCH_MOVE, GET_X_LPARAM(lp), GET_Y_LPARAM(lp));
            return 0;
        case WM_LBUTTONUP:
            ReleaseCapture();
            g_app.sendTouch(TOUCH_UP, GET_X_LPARAM(lp), GET_Y_LPARAM(lp));
            return 0;
        case WM_LBUTTONDBLCLK:
            toggleFullscreen(g_app.mainHwnd);
            return 0;
        case WM_ERASEBKGND:
            return 1;
    }
    return DefWindowProcW(hwnd, msg, wp, lp);
}

void layoutWindows(int w, int h) {
    if (!g_app.lobbyPanel || !g_app.playPanel) return;
    MoveWindow(g_app.lobbyPanel, 0, 0, w, h, TRUE);
    MoveWindow(g_app.playPanel, 0, 0, w, h, TRUE);

    const int barH = 38;
    MoveWindow(g_app.videoCanvas, 0, barH, w, std::max(1, h - barH), TRUE);
    g_app.renderer.resize(w, std::max(1, h - barH));

    MoveWindow(GetDlgItem(g_app.playPanel, ID_BTN_DISCONNECT), 8, 6, 82, 26, TRUE);
    MoveWindow(g_app.btnFit, 95, 6, 44, 26, TRUE);
    MoveWindow(g_app.btnSharp, 144, 6, 86, 26, TRUE);
    MoveWindow(g_app.btnColor, 235, 6, 94, 26, TRUE);
    MoveWindow(g_app.btnTouch, 334, 6, 80, 26, TRUE);
    MoveWindow(g_app.btnMute, 419, 6, 58, 26, TRUE);
    MoveWindow(g_app.btnFullscreen, 482, 6, 80, 26, TRUE);
    MoveWindow(GetDlgItem(g_app.playPanel, ID_BTN_SYNC), 567, 6, 48, 26, TRUE);
    MoveWindow(g_app.labelStats, 622, 10, std::max(100, w - 632), 20, TRUE);
}

LRESULT CALLBACK PanelProc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
    switch (msg) {
        case WM_COMMAND:
        case WM_CTLCOLORSTATIC:
        case WM_CTLCOLORBTN:
        case WM_CTLCOLORLISTBOX:
        case WM_CTLCOLOREDIT:
            return SendMessageW(GetParent(hwnd), msg, wp, lp);
        case WM_ERASEBKGND: {
            HDC hdc = reinterpret_cast<HDC>(wp);
            RECT rc{};
            GetClientRect(hwnd, &rc);
            HBRUSH br = CreateSolidBrush(RGB(12, 18, 30));
            FillRect(hdc, &rc, br);
            DeleteObject(br);
            return 1;
        }
    }
    return DefWindowProcW(hwnd, msg, wp, lp);
}

LRESULT CALLBACK MainWndProc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
    static HBRUSH bgBrush = nullptr;
    static HBRUSH editBrush = nullptr;
    if (!bgBrush) bgBrush = CreateSolidBrush(RGB(12, 18, 30));
    if (!editBrush) editBrush = CreateSolidBrush(RGB(20, 29, 46));

    switch (msg) {
        case WM_CREATE: {
            g_app.mainHwnd = hwnd;
            g_app.uiFont = CreateFontW(-15, 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE, DEFAULT_CHARSET,
                                       OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS, CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Segoe UI");
            g_app.boldFont = CreateFontW(-18, 0, 0, 0, FW_SEMIBOLD, FALSE, FALSE, FALSE, DEFAULT_CHARSET,
                                         OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS, CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Segoe UI");

            WNDCLASSW pwc{};
            pwc.lpfnWndProc = PanelProc;
            pwc.hInstance = GetModuleHandleW(nullptr);
            pwc.lpszClassName = L"OrionPanel";
            pwc.hCursor = LoadCursorW(nullptr, IDC_ARROW);
            RegisterClassW(&pwc);

            g_app.lobbyPanel = CreateWindowW(L"OrionPanel", L"", WS_CHILD | WS_VISIBLE, 0, 0, 760, 500, hwnd, nullptr, nullptr, nullptr);
            HWND title = CreateWindowW(L"STATIC", L"Orion Display Link — PC Receiver", WS_CHILD | WS_VISIBLE,
                                       24, 18, 520, 28, g_app.lobbyPanel, nullptr, nullptr, nullptr);
            SendMessageW(title, WM_SETFONT, reinterpret_cast<WPARAM>(g_app.boldFont), TRUE);

            std::wstring ipTxt = L"This PC IPs: " + utf8ToWide(getLocalIpSummary()) + L"  (0 internet used · Wi-Fi or Phone Hotspot)";
            g_app.labelLocalIp = CreateWindowW(L"STATIC", ipTxt.c_str(), WS_CHILD | WS_VISIBLE,
                                               24, 48, 700, 20, g_app.lobbyPanel, nullptr, nullptr, nullptr);
            SendMessageW(g_app.labelLocalIp, WM_SETFONT, reinterpret_cast<WPARAM>(g_app.uiFont), TRUE);

            g_app.labelStatus = CreateWindowW(L"STATIC", L"Scanning local Wi-Fi & Hotspot for Orion phones...",
                                              WS_CHILD | WS_VISIBLE, 24, 76, 700, 22, g_app.lobbyPanel, nullptr, nullptr, nullptr);
            SendMessageW(g_app.labelStatus, WM_SETFONT, reinterpret_cast<WPARAM>(g_app.uiFont), TRUE);

            g_app.listHosts = CreateWindowW(L"LISTBOX", L"",
                                            WS_CHILD | WS_VISIBLE | WS_BORDER | WS_VSCROLL | WS_TABSTOP | LBS_NOTIFY | LBS_NOINTEGRALHEIGHT,
                                            24, 108, 700, 210, g_app.lobbyPanel, reinterpret_cast<HMENU>(ID_LIST_HOSTS), nullptr, nullptr);
            SendMessageW(g_app.listHosts, WM_SETFONT, reinterpret_cast<WPARAM>(g_app.uiFont), TRUE);

            HWND manLbl = CreateWindowW(L"STATIC", L"Host IP (e.g. 192.168.43.1):", WS_CHILD | WS_VISIBLE,
                                        24, 332, 360, 20, g_app.lobbyPanel, nullptr, nullptr, nullptr);
            SendMessageW(manLbl, WM_SETFONT, reinterpret_cast<WPARAM>(g_app.uiFont), TRUE);

            HWND pinLbl = CreateWindowW(L"STATIC", L"PIN (opt):", WS_CHILD | WS_VISIBLE,
                                        396, 332, 120, 20, g_app.lobbyPanel, nullptr, nullptr, nullptr);
            SendMessageW(pinLbl, WM_SETFONT, reinterpret_cast<WPARAM>(g_app.uiFont), TRUE);

            g_app.editIp = CreateWindowExW(WS_EX_CLIENTEDGE, L"EDIT", L"", WS_CHILD | WS_VISIBLE | WS_TABSTOP | ES_AUTOHSCROLL,
                                           24, 358, 360, 30, g_app.lobbyPanel, reinterpret_cast<HMENU>(ID_EDIT_IP), nullptr, nullptr);
            SendMessageW(g_app.editIp, WM_SETFONT, reinterpret_cast<WPARAM>(g_app.uiFont), TRUE);

            g_app.editPin = CreateWindowExW(WS_EX_CLIENTEDGE, L"EDIT", L"", WS_CHILD | WS_VISIBLE | WS_TABSTOP | ES_NUMBER,
                                            396, 358, 120, 30, g_app.lobbyPanel, reinterpret_cast<HMENU>(ID_EDIT_PIN), nullptr, nullptr);
            SendMessageW(g_app.editPin, WM_SETFONT, reinterpret_cast<WPARAM>(g_app.uiFont), TRUE);

            HWND btnConn = CreateWindowW(L"BUTTON", L"Connect", WS_CHILD | WS_VISIBLE | WS_TABSTOP | BS_DEFPUSHBUTTON,
                                         530, 356, 94, 34, g_app.lobbyPanel, reinterpret_cast<HMENU>(ID_BTN_CONNECT), nullptr, nullptr);
            SendMessageW(btnConn, WM_SETFONT, reinterpret_cast<WPARAM>(g_app.uiFont), TRUE);

            HWND btnAdb = CreateWindowW(L"BUTTON", L"USB (ADB)", WS_CHILD | WS_VISIBLE | WS_TABSTOP | BS_PUSHBUTTON,
                                        630, 356, 94, 34, g_app.lobbyPanel, reinterpret_cast<HMENU>(ID_BTN_ADB), nullptr, nullptr);
            SendMessageW(btnAdb, WM_SETFONT, reinterpret_cast<WPARAM>(g_app.uiFont), TRUE);

            HWND tip = CreateWindowW(L"STATIC",
                                     L"Tip: Plug in any Xbox / XInput / Bluetooth PC controller — it automatically controls your phone's game.\nDouble-click video or press F11 for Fullscreen. Esc disconnects.",
                                     WS_CHILD | WS_VISIBLE, 24, 405, 700, 42, g_app.lobbyPanel, nullptr, nullptr, nullptr);
            SendMessageW(tip, WM_SETFONT, reinterpret_cast<WPARAM>(g_app.uiFont), TRUE);

            // Playback container (hidden initially)
            g_app.playPanel = CreateWindowW(L"OrionPanel", L"", WS_CHILD, 0, 0, 960, 560, hwnd, nullptr, nullptr, nullptr);
            HWND bDisc = CreateWindowW(L"BUTTON", L"Disconnect", WS_CHILD | WS_VISIBLE, 8, 6, 82, 26, g_app.playPanel,
                                       reinterpret_cast<HMENU>(ID_BTN_DISCONNECT), nullptr, nullptr);
            g_app.btnFit = CreateWindowW(L"BUTTON", L"Fit", WS_CHILD | WS_VISIBLE, 95, 6, 44, 26, g_app.playPanel,
                                         reinterpret_cast<HMENU>(ID_BTN_FIT), nullptr, nullptr);
            g_app.btnSharp = CreateWindowW(L"BUTTON", L"Scale: CAS", WS_CHILD | WS_VISIBLE, 144, 6, 86, 26, g_app.playPanel,
                                           reinterpret_cast<HMENU>(ID_BTN_SHARP), nullptr, nullptr);
            g_app.btnColor = CreateWindowW(L"BUTTON", L"Color: Off", WS_CHILD | WS_VISIBLE, 235, 6, 94, 26, g_app.playPanel,
                                           reinterpret_cast<HMENU>(ID_BTN_COLOR), nullptr, nullptr);
            g_app.btnTouch = CreateWindowW(L"BUTTON", L"Touch: ON", WS_CHILD | WS_VISIBLE, 334, 6, 80, 26, g_app.playPanel,
                                           reinterpret_cast<HMENU>(ID_BTN_TOUCH), nullptr, nullptr);
            g_app.btnMute = CreateWindowW(L"BUTTON", L"Mute", WS_CHILD | WS_VISIBLE, 419, 6, 58, 26, g_app.playPanel,
                                          reinterpret_cast<HMENU>(ID_BTN_MUTE), nullptr, nullptr);
            g_app.btnFullscreen = CreateWindowW(L"BUTTON", L"Fullscreen", WS_CHILD | WS_VISIBLE, 482, 6, 80, 26, g_app.playPanel,
                                                reinterpret_cast<HMENU>(ID_BTN_FULLSCREEN), nullptr, nullptr);
            HWND bSync = CreateWindowW(L"BUTTON", L"Sync", WS_CHILD | WS_VISIBLE, 567, 6, 48, 26, g_app.playPanel,
                                       reinterpret_cast<HMENU>(ID_BTN_SYNC), nullptr, nullptr);
            g_app.labelStats = CreateWindowW(L"STATIC", L"Connecting...", WS_CHILD | WS_VISIBLE | SS_RIGHT,
                                             622, 10, 328, 20, g_app.playPanel, nullptr, nullptr, nullptr);

            for (HWND c : {bDisc, g_app.btnFit, g_app.btnSharp, g_app.btnColor, g_app.btnTouch, g_app.btnMute, g_app.btnFullscreen, bSync, g_app.labelStats}) {
                SendMessageW(c, WM_SETFONT, reinterpret_cast<WPARAM>(g_app.uiFont), TRUE);
            }

            WNDCLASSW wc{};
            wc.lpfnWndProc = VideoCanvasProc;
            wc.hInstance = GetModuleHandleW(nullptr);
            wc.lpszClassName = L"OrionVideoCanvas";
            wc.style = CS_DBLCLKS;
            wc.hCursor = LoadCursorW(nullptr, IDC_ARROW);
            RegisterClassW(&wc);

            g_app.videoCanvas = CreateWindowW(L"OrionVideoCanvas", L"", WS_CHILD | WS_VISIBLE,
                                              0, 38, 960, 522, g_app.playPanel, nullptr, GetModuleHandleW(nullptr), nullptr);
            g_app.renderer.attachWindow(g_app.videoCanvas);
            g_app.initXInput();
            g_app.startDiscovery();
            return 0;
        }

        case WM_SIZE:
            layoutWindows(LOWORD(lp), HIWORD(lp));
            return 0;

        case WM_CTLCOLORSTATIC:
        case WM_CTLCOLORBTN: {
            HDC hdc = reinterpret_cast<HDC>(wp);
            SetTextColor(hdc, RGB(226, 232, 240));
            SetBkColor(hdc, RGB(12, 18, 30));
            return reinterpret_cast<LRESULT>(bgBrush);
        }

        case WM_CTLCOLORLISTBOX:
        case WM_CTLCOLOREDIT: {
            HDC hdc = reinterpret_cast<HDC>(wp);
            SetTextColor(hdc, RGB(241, 245, 249));
            SetBkColor(hdc, RGB(20, 29, 46));
            return reinterpret_cast<LRESULT>(editBrush);
        }

        case WM_KEYDOWN:
            if (wp == VK_F11) toggleFullscreen(hwnd);
            else if (wp == VK_ESCAPE) {
                if (g_isFullscreen) toggleFullscreen(hwnd);
                else if (g_app.streaming.load()) g_app.disconnect();
            }
            return 0;

        case WM_COMMAND: {
            int id = LOWORD(wp);
            int notif = HIWORD(wp);
            if (id == ID_LIST_HOSTS && notif == LBN_SELCHANGE) {
                int sel = static_cast<int>(SendMessageW(g_app.listHosts, LB_GETCURSEL, 0, 0));
                std::lock_guard<std::mutex> lock(g_app.hostsMtx);
                if (sel >= 0 && sel < static_cast<int>(g_app.hosts.size())) {
                    std::wstring ipw = utf8ToWide(g_app.hosts[sel].address);
                    SetWindowTextW(g_app.editIp, ipw.c_str());
                }
            } else if ((id == ID_LIST_HOSTS && notif == LBN_DBLCLK) || id == ID_BTN_CONNECT) {
                wchar_t ipBuf[128]{}, pinBuf[32]{};
                GetWindowTextW(g_app.editIp, ipBuf, 128);
                GetWindowTextW(g_app.editPin, pinBuf, 32);
                std::string raw = wideToUtf8(ipBuf);
                std::string pin = wideToUtf8(pinBuf);
                if (raw.empty()) {
                    int sel = static_cast<int>(SendMessageW(g_app.listHosts, LB_GETCURSEL, 0, 0));
                    std::lock_guard<std::mutex> lock(g_app.hostsMtx);
                    if (sel >= 0 && sel < static_cast<int>(g_app.hosts.size())) {
                        g_app.connect(g_app.hosts[sel].address, g_app.hosts[sel].port, pin);
                        return 0;
                    }
                    SetWindowTextW(g_app.labelStatus, L"Select a discovered phone above or enter Host IP.");
                    return 0;
                }
                int port = DEFAULT_STREAM_PORT;
                auto colon = raw.find(':');
                if (colon != std::string::npos) {
                    port = std::max(1, std::atoi(raw.substr(colon + 1).c_str()));
                    raw = raw.substr(0, colon);
                }
                g_app.connect(raw, port, pin);
            } else if (id == ID_BTN_ADB) {
                wchar_t pinBuf[32]{};
                GetWindowTextW(g_app.editPin, pinBuf, 32);
                g_app.connectAdb(wideToUtf8(pinBuf));
            } else if (id == ID_BTN_DISCONNECT) {
                if (g_isFullscreen) toggleFullscreen(hwnd);
                g_app.disconnect();
            } else if (id == ID_BTN_FIT) {
                bool next = !g_app.fillScreen.load();
                g_app.fillScreen.store(next);
                SetWindowTextW(g_app.btnFit, next ? L"Fill" : L"Fit");
            } else if (id == ID_BTN_SHARP) {
                int next = (g_app.sharpMode.load() + 1) % 5;
                g_app.sharpMode.store(next);
                const wchar_t* lbl = (next == 1) ? L"Scale: CAS"
                    : (next == 2 ? L"Scale: FSR1"
                    : (next == 3 ? L"Scale: NIS"
                    : (next == 4 ? L"Scale: Pixel" : L"Scale: Off")));
                SetWindowTextW(g_app.btnSharp, lbl);
            } else if (id == ID_BTN_COLOR) {
                int next = (g_app.colorMode.load() + 1) % 8;
                g_app.colorMode.store(next);
                static const wchar_t* kColorLabels[8] = {
                    L"Color: Off", L"Color: Vivid", L"Color: Punchy", L"Color: Bright",
                    L"Color: Cinema", L"Color: Warm", L"Color: Cool", L"Color: Retro"
                };
                SetWindowTextW(g_app.btnColor, kColorLabels[next]);
            } else if (id == ID_BTN_TOUCH) {
                bool next = !g_app.touchEnabled.load();
                g_app.touchEnabled.store(next);
                SetWindowTextW(g_app.btnTouch, next ? L"Touch: ON" : L"Touch: OFF");
            } else if (id == ID_BTN_MUTE) {
                bool next = !g_app.audioPlayer.isMuted();
                g_app.audioPlayer.setMuted(next);
                SetWindowTextW(g_app.btnMute, next ? L"Unmute" : L"Mute");
            } else if (id == ID_BTN_FULLSCREEN) {
                toggleFullscreen(hwnd);
            } else if (id == ID_BTN_SYNC) {
                g_app.requestKeyframe();
            }
            return 0;
        }

        case WM_APP_HOSTS: {
            SendMessageW(g_app.listHosts, LB_RESETCONTENT, 0, 0);
            std::lock_guard<std::mutex> lock(g_app.hostsMtx);
            if (g_app.hosts.empty()) {
                SetWindowTextW(g_app.labelStatus, L"Scanning local Wi-Fi & Hotspot for Orion phones...");
            } else {
                SetWindowTextW(g_app.labelStatus, L"Found Orion host! Select and click Connect (or double-click):");
                for (const auto& h : g_app.hosts) {
                    std::string row = h.game + " — " + h.name + "  (" + h.address + ":" + std::to_string(h.port) +
                                      " · " + std::to_string(h.width) + "x" + std::to_string(h.height) + "@" +
                                      std::to_string(h.fps) + (h.pinRequired ? " · PIN)" : ")");
                    SendMessageW(g_app.listHosts, LB_ADDSTRING, 0, reinterpret_cast<LPARAM>(utf8ToWide(row).c_str()));
                }
            }
            return 0;
        }

        case WM_APP_STATUS: {
            std::string txt;
            {
                std::lock_guard<std::mutex> lock(g_app.statsMtx);
                txt = (wp == 1) ? g_app.pendingStatsText : g_app.pendingStatusMsg;
            }
            if (wp == 1) {
                SetWindowTextW(g_app.labelStats, utf8ToWide(txt).c_str());
            } else {
                SetWindowTextW(g_app.labelStatus, utf8ToWide(txt).c_str());
            }
            return 0;
        }

        case WM_APP_STATE: {
            bool play = (wp != 0);
            ShowWindow(g_app.lobbyPanel, play ? SW_HIDE : SW_SHOW);
            ShowWindow(g_app.playPanel, play ? SW_SHOW : SW_HIDE);
            if (play) {
                RECT rc{};
                GetClientRect(hwnd, &rc);
                layoutWindows(rc.right - rc.left, rc.bottom - rc.top);
            }
            return 0;
        }

        case WM_APP_FRAME: {
            if (g_app.frameReady.exchange(false)) {
                DecodedFrame f;
                {
                    std::lock_guard<std::mutex> lock(g_app.frameMtx);
                    f = std::move(g_app.latestFrame);
                }
                g_app.renderer.renderFrame(f, g_app.fillScreen.load(), g_app.sharpMode.load(), g_app.colorMode.load());
            }
            return 0;
        }

        case WM_DESTROY:
            g_app.shutdown();
            PostQuitMessage(0);
            return 0;
    }
    return DefWindowProcW(hwnd, msg, wp, lp);
}

} // namespace

int WINAPI wWinMain(HINSTANCE hInst, HINSTANCE, PWSTR, int nCmdShow) {
    SetProcessDPIAware();

    WSADATA wsa{};
    WSAStartup(MAKEWORD(2, 2), &wsa);
    MFStartup(MF_VERSION);

    INITCOMMONCONTROLSEX icc{sizeof(icc), ICC_STANDARD_CLASSES};
    InitCommonControlsEx(&icc);

    WNDCLASSW wc{};
    wc.lpfnWndProc = MainWndProc;
    wc.hInstance = hInst;
    wc.lpszClassName = L"OrionDisplayLinkPc";
    wc.hCursor = LoadCursorW(nullptr, IDC_ARROW);
    wc.hIcon = LoadIconW(nullptr, IDI_APPLICATION);
    RegisterClassW(&wc);

    HWND hwnd = CreateWindowW(
        L"OrionDisplayLinkPc",
        L"Orion Display Link — PC Receiver",
        WS_OVERLAPPEDWINDOW,
        CW_USEDEFAULT, CW_USEDEFAULT, 960, 560,
        nullptr, nullptr, hInst, nullptr
    );
    ShowWindow(hwnd, nCmdShow);
    UpdateWindow(hwnd);

    MSG msg{};
    while (GetMessageW(&msg, nullptr, 0, 0) > 0) {
        if (msg.message == WM_KEYDOWN && (msg.wParam == VK_F11 || msg.wParam == VK_ESCAPE)) {
            SendMessageW(hwnd, WM_KEYDOWN, msg.wParam, msg.lParam);
            continue;
        }
        if (!g_app.streaming.load() && g_app.lobbyPanel && IsDialogMessageW(g_app.lobbyPanel, &msg)) {
            continue;
        }
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }

    MFShutdown();
    WSACleanup();
    return static_cast<int>(msg.wParam);
}
