// Syncora v1.0.0 — Native Windows DirectShow Virtual Camera Filter (C++17)
// Registers TWO standalone Windows Virtual Webcams with ZERO third-party software (no OBS needed!):
//   1. "Syncora Front Camera" -> reads live BGR24 frames from Shared Memory "Local\\SyncoraCamFront"
//   2. "Syncora Back Camera"  -> reads live BGR24 frames from Shared Memory "Local\\SyncoraCamBack"
//
// Build (x64 MSVC on Windows / GitHub Actions):
//   cl /LD /O2 /EHsc /DUNICODE /D_UNICODE SyncoraVirtualCam.cpp SyncoraVirtualCam.def ^
//      ole32.lib oleaut32.lib uuid.lib advapi32.lib strmiids.lib /Fe:SyncoraVirtualCam.dll
// Register (Run as Administrator):
//   regsvr32 SyncoraVirtualCam.dll

#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <dshow.h>
#include <objbase.h>
#include <initguid.h>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <cwchar>
#include <thread>

// Unique CLSIDs for Syncora Front Camera & Syncora Back Camera
// {9C4A1B20-7E31-4D8A-9F12-100000000001}
DEFINE_GUID(CLSID_SyncoraFrontCam, 0x9c4a1b20, 0x7e31, 0x4d8a, 0x9f, 0x12, 0x10, 0x00, 0x00, 0x00, 0x00, 0x01);
// {9C4A1B20-7E31-4D8A-9F12-100000000002}
DEFINE_GUID(CLSID_SyncoraBackCam,  0x9c4a1b20, 0x7e31, 0x4d8a, 0x9f, 0x12, 0x10, 0x00, 0x00, 0x00, 0x00, 0x02);

static constexpr int CAM_W = 640;
static constexpr int CAM_H = 480;
static constexpr int FRAME_BYTES = CAM_W * CAM_H * 3;
static constexpr uint32_t SHM_MAGIC = 0x53594E43; // 'SYNC'

#pragma pack(push, 1)
struct SyncoraShmHeader {
    uint32_t magic;
    uint32_t width;
    uint32_t height;
    uint32_t seq;
    uint8_t  pixels[FRAME_BYTES]; // bottom-up BGR24 (native DirectShow RGB24)
};
#pragma pack(pop)

static HINSTANCE g_hInst = nullptr;
static std::atomic<long> g_cLocks{0};

static AM_MEDIA_TYPE* CreateVideoMediaType() {
    AM_MEDIA_TYPE* pmt = (AM_MEDIA_TYPE*)CoTaskMemAlloc(sizeof(AM_MEDIA_TYPE));
    if (!pmt) return nullptr;
    ZeroMemory(pmt, sizeof(AM_MEDIA_TYPE));
    VIDEOINFOHEADER* vih = (VIDEOINFOHEADER*)CoTaskMemAlloc(sizeof(VIDEOINFOHEADER));
    if (!vih) { CoTaskMemFree(pmt); return nullptr; }
    ZeroMemory(vih, sizeof(VIDEOINFOHEADER));

    vih->AvgTimePerFrame = 400000; // 25 FPS (100ns units)
    vih->bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    vih->bmiHeader.biWidth = CAM_W;
    vih->bmiHeader.biHeight = CAM_H;
    vih->bmiHeader.biPlanes = 1;
    vih->bmiHeader.biBitCount = 24;
    vih->bmiHeader.biCompression = BI_RGB;
    vih->bmiHeader.biSizeImage = FRAME_BYTES;

    pmt->majortype = MEDIATYPE_Video;
    pmt->subtype = MEDIASUBTYPE_RGB24;
    pmt->bFixedSizeSamples = TRUE;
    pmt->bTemporalCompression = FALSE;
    pmt->lSampleSize = FRAME_BYTES;
    pmt->formattype = FORMAT_VideoInfo;
    pmt->cbFormat = sizeof(VIDEOINFOHEADER);
    pmt->pbFormat = (BYTE*)vih;
    return pmt;
}

static void FreeMediaTypeData(AM_MEDIA_TYPE& mt) {
    if (mt.cbFormat != 0 && mt.pbFormat) { CoTaskMemFree(mt.pbFormat); mt.pbFormat = nullptr; mt.cbFormat = 0; }
    if (mt.pUnk) { mt.pUnk->Release(); mt.pUnk = nullptr; }
}

class SyncoraFilter;
class SyncoraPin;

// ---------------- IEnumMediaTypes ----------------
class SyncoraEnumMediaTypes : public IEnumMediaTypes {
    std::atomic<long> ref_{1};
    int idx_{0};
public:
    SyncoraEnumMediaTypes(int start = 0) : idx_(start) { g_cLocks++; }
    ~SyncoraEnumMediaTypes() { g_cLocks--; }
    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == IID_IEnumMediaTypes) { *ppv = static_cast<IEnumMediaTypes*>(this); AddRef(); return S_OK; }
        *ppv = nullptr; return E_NOINTERFACE;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return ++ref_; }
    STDMETHODIMP_(ULONG) Release() override { long r = --ref_; if (!r) delete this; return r; }
    STDMETHODIMP Next(ULONG c, AM_MEDIA_TYPE** pp, ULONG* fetched) override {
        if (!pp) return E_POINTER;
        ULONG got = 0;
        if (c > 0 && idx_ == 0) { pp[0] = CreateVideoMediaType(); idx_ = 1; got = 1; }
        if (fetched) *fetched = got;
        return (got == c) ? S_OK : S_FALSE;
    }
    STDMETHODIMP Skip(ULONG c) override { idx_ += (int)c; return (idx_ <= 1) ? S_OK : S_FALSE; }
    STDMETHODIMP Reset() override { idx_ = 0; return S_OK; }
    STDMETHODIMP Clone(IEnumMediaTypes** pp) override { if (!pp) return E_POINTER; *pp = new SyncoraEnumMediaTypes(idx_); return S_OK; }
};

// ---------------- IEnumPins ----------------
class SyncoraEnumPins : public IEnumPins {
    std::atomic<long> ref_{1};
    IPin* pin_;
    int idx_{0};
public:
    SyncoraEnumPins(IPin* p, int start = 0) : pin_(p), idx_(start) { if (pin_) pin_->AddRef(); g_cLocks++; }
    ~SyncoraEnumPins() { if (pin_) pin_->Release(); g_cLocks--; }
    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == IID_IEnumPins) { *ppv = static_cast<IEnumPins*>(this); AddRef(); return S_OK; }
        *ppv = nullptr; return E_NOINTERFACE;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return ++ref_; }
    STDMETHODIMP_(ULONG) Release() override { long r = --ref_; if (!r) delete this; return r; }
    STDMETHODIMP Next(ULONG c, IPin** pp, ULONG* fetched) override {
        if (!pp) return E_POINTER;
        ULONG got = 0;
        if (c > 0 && idx_ == 0 && pin_) { pp[0] = pin_; pin_->AddRef(); idx_ = 1; got = 1; }
        if (fetched) *fetched = got;
        return (got == c) ? S_OK : S_FALSE;
    }
    STDMETHODIMP Skip(ULONG c) override { idx_ += (int)c; return (idx_ <= 1) ? S_OK : S_FALSE; }
    STDMETHODIMP Reset() override { idx_ = 0; return S_OK; }
    STDMETHODIMP Clone(IEnumPins** pp) override { if (!pp) return E_POINTER; *pp = new SyncoraEnumPins(pin_, idx_); return S_OK; }
};

// ---------------- Output Pin (IPin + IAMStreamConfig + IKsPropertySet) ----------------
class SyncoraPin : public IPin, public IAMStreamConfig, public IKsPropertySet {
    std::atomic<long> ref_{1};
    SyncoraFilter* filter_;
    const wchar_t* shmName_;
    IPin* connected_{nullptr};
    IMemInputPin* memInput_{nullptr};
    IMemAllocator* allocator_{nullptr};
    AM_MEDIA_TYPE mt_{};
    std::atomic<bool> running_{false};
    std::thread worker_;
    HANDLE hMap_{nullptr};
    SyncoraShmHeader* shmView_{nullptr};

    void EnsureShm() {
        if (shmView_) return;
        hMap_ = OpenFileMappingW(FILE_MAP_READ, FALSE, shmName_);
        if (hMap_) shmView_ = (SyncoraShmHeader*)MapViewOfFile(hMap_, FILE_MAP_READ, 0, 0, sizeof(SyncoraShmHeader));
    }
    void CloseShm() {
        if (shmView_) { UnmapViewOfFile(shmView_); shmView_ = nullptr; }
        if (hMap_) { CloseHandle(hMap_); hMap_ = nullptr; }
    }

    void StreamLoop() {
        REFERENCE_TIME rt = 0;
        const REFERENCE_TIME step = 400000; // 25 FPS
        while (running_.load()) {
            EnsureShm();
            if (allocator_ && memInput_) {
                IMediaSample* sample = nullptr;
                if (SUCCEEDED(allocator_->GetBuffer(&sample, nullptr, nullptr, 0)) && sample) {
                    BYTE* dst = nullptr;
                    if (SUCCEEDED(sample->GetPointer(&dst)) && dst && sample->GetSize() >= FRAME_BYTES) {
                        if (shmView_ && shmView_->magic == SHM_MAGIC && shmView_->width == CAM_W && shmView_->height == CAM_H) {
                            std::memcpy(dst, shmView_->pixels, FRAME_BYTES);
                        } else {
                            // Clean Syncora dark slate standby frame
                            for (int i = 0; i < FRAME_BYTES; i += 3) { dst[i] = 28; dst[i+1] = 18; dst[i+2] = 12; }
                        }
                        sample->SetActualDataLength(FRAME_BYTES);
                        REFERENCE_TIME rtEnd = rt + step;
                        sample->SetTime(&rt, &rtEnd);
                        sample->SetSyncPoint(TRUE);
                        memInput_->Receive(sample);
                        rt = rtEnd;
                    }
                    sample->Release();
                }
            }
            Sleep(40);
        }
        CloseShm();
    }

public:
    SyncoraPin(SyncoraFilter* f, const wchar_t* shmName) : filter_(f), shmName_(shmName) {
        g_cLocks++;
        AM_MEDIA_TYPE* init = CreateVideoMediaType();
        if (init) { mt_ = *init; CoTaskMemFree(init); }
    }
    ~SyncoraPin() { StopStream(); FreeMediaTypeData(mt_); g_cLocks--; }

    void StartStream() {
        if (running_.exchange(true)) return;
        if (allocator_) allocator_->Commit();
        worker_ = std::thread(&SyncoraPin::StreamLoop, this);
    }
    void StopStream() {
        if (!running_.exchange(false)) return;
        if (allocator_) allocator_->Decommit();
        if (worker_.joinable()) worker_.join();
    }

    // IUnknown
    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == IID_IPin) *ppv = static_cast<IPin*>(this);
        else if (riid == IID_IAMStreamConfig) *ppv = static_cast<IAMStreamConfig*>(this);
        else if (riid == IID_IKsPropertySet) *ppv = static_cast<IKsPropertySet*>(this);
        else { *ppv = nullptr; return E_NOINTERFACE; }
        AddRef(); return S_OK;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return ++ref_; }
    STDMETHODIMP_(ULONG) Release() override { long r = --ref_; if (!r) delete this; return r; }

    // IPin
    STDMETHODIMP Connect(IPin* pReceivePin, const AM_MEDIA_TYPE* pmt) override {
        if (!pReceivePin) return E_POINTER;
        if (connected_) return VFW_E_ALREADY_CONNECTED;
        HRESULT hr = pReceivePin->ReceiveConnection(this, &mt_);
        if (FAILED(hr)) return hr;
        connected_ = pReceivePin; connected_->AddRef();
        if (SUCCEEDED(pReceivePin->QueryInterface(IID_IMemInputPin, (void**)&memInput_)) && memInput_) {
            if (FAILED(memInput_->GetAllocator(&allocator_)) || !allocator_) {
                CoCreateInstance(CLSID_MemoryAllocator, nullptr, CLSCTX_INPROC_SERVER, IID_IMemAllocator, (void**)&allocator_);
            }
            if (allocator_) {
                ALLOCATOR_PROPERTIES req{}, act{};
                req.cBuffers = 2; req.cbBuffer = FRAME_BYTES; req.cbAlign = 1;
                allocator_->SetProperties(&req, &act);
                memInput_->NotifyAllocator(allocator_, FALSE);
            }
        }
        return S_OK;
    }
    STDMETHODIMP ReceiveConnection(IPin*, const AM_MEDIA_TYPE*) override { return E_UNEXPECTED; }
    STDMETHODIMP Disconnect() override {
        StopStream();
        if (allocator_) { allocator_->Release(); allocator_ = nullptr; }
        if (memInput_) { memInput_->Release(); memInput_ = nullptr; }
        if (connected_) { connected_->Release(); connected_ = nullptr; }
        return S_OK;
    }
    STDMETHODIMP ConnectedTo(IPin** pp) override { if (!pp) return E_POINTER; *pp = connected_; if (connected_) { connected_->AddRef(); return S_OK; } return VFW_E_NOT_CONNECTED; }
    STDMETHODIMP ConnectionMediaType(AM_MEDIA_TYPE* pmt) override {
        if (!pmt) return E_POINTER;
        if (!connected_) return VFW_E_NOT_CONNECTED;
        AM_MEDIA_TYPE* cp = CreateVideoMediaType();
        if (!cp) return E_OUTOFMEMORY;
        *pmt = *cp; CoTaskMemFree(cp); return S_OK;
    }
    STDMETHODIMP QueryPinInfo(PIN_INFO* pInfo) override;
    STDMETHODIMP QueryDirection(PIN_DIRECTION* pDir) override { if (!pDir) return E_POINTER; *pDir = PINDIR_OUTPUT; return S_OK; }
    STDMETHODIMP QueryId(LPWSTR* Id) override {
        if (!Id) return E_POINTER;
        *Id = (LPWSTR)CoTaskMemAlloc(16);
        wcscpy_s(*Id, 8, L"Capture");
        return S_OK;
    }
    STDMETHODIMP QueryAccept(const AM_MEDIA_TYPE* pmt) override {
        if (!pmt) return E_POINTER;
        return (pmt->majortype == MEDIATYPE_Video && pmt->subtype == MEDIASUBTYPE_RGB24) ? S_OK : S_FALSE;
    }
    STDMETHODIMP EnumMediaTypes(IEnumMediaTypes** pp) override { if (!pp) return E_POINTER; *pp = new SyncoraEnumMediaTypes(); return S_OK; }
    STDMETHODIMP QueryInternalConnections(IPin**, ULONG*) override { return E_NOTIMPL; }
    STDMETHODIMP EndOfStream() override { return S_OK; }
    STDMETHODIMP BeginFlush() override { return S_OK; }
    STDMETHODIMP EndFlush() override { return S_OK; }
    STDMETHODIMP NewSegment(REFERENCE_TIME, REFERENCE_TIME, double) override { return S_OK; }

    // IAMStreamConfig
    STDMETHODIMP SetFormat(AM_MEDIA_TYPE*) override { return S_OK; }
    STDMETHODIMP GetFormat(AM_MEDIA_TYPE** ppmt) override { if (!ppmt) return E_POINTER; *ppmt = CreateVideoMediaType(); return *ppmt ? S_OK : E_OUTOFMEMORY; }
    STDMETHODIMP GetNumberOfCapabilities(int* piCount, int* piSize) override { if (!piCount || !piSize) return E_POINTER; *piCount = 1; *piSize = sizeof(VIDEO_STREAM_CONFIG_CAPS); return S_OK; }
    STDMETHODIMP GetStreamCaps(int iIndex, AM_MEDIA_TYPE** ppmt, BYTE* pSCC) override {
        if (iIndex != 0 || !ppmt || !pSCC) return E_INVALIDARG;
        *ppmt = CreateVideoMediaType();
        VIDEO_STREAM_CONFIG_CAPS* scc = (VIDEO_STREAM_CONFIG_CAPS*)pSCC;
        ZeroMemory(scc, sizeof(*scc));
        scc->guid = FORMAT_VideoInfo;
        scc->MinOutputSize = scc->MaxOutputSize = scc->InputSize = { CAM_W, CAM_H };
        scc->MinFrameInterval = scc->MaxFrameInterval = 400000;
        return S_OK;
    }

    // IKsPropertySet (identifies pin as Capture Category for Chrome/Zoom/Teams)
    STDMETHODIMP Set(REFGUID, DWORD, LPVOID, DWORD, LPVOID, DWORD) override { return E_NOTIMPL; }
    STDMETHODIMP Get(REFGUID guidPropSet, DWORD dwPropID, LPVOID, DWORD, LPVOID pPropData, DWORD cbPropData, DWORD* pcbReturned) override {
        if (guidPropSet == AMPROPSETID_Pin && dwPropID == AMPROPERTY_PIN_CATEGORY) {
            if (pcbReturned) *pcbReturned = sizeof(GUID);
            if (pPropData && cbPropData >= sizeof(GUID)) { *(GUID*)pPropData = PIN_CATEGORY_CAPTURE; return S_OK; }
            return S_OK;
        }
        return E_PROP_SET_UNSUPPORTED;
    }
    STDMETHODIMP QuerySupported(REFGUID guidPropSet, DWORD dwPropID, DWORD* pTypeSupport) override {
        if (guidPropSet == AMPROPSETID_Pin && dwPropID == AMPROPERTY_PIN_CATEGORY) {
            if (pTypeSupport) *pTypeSupport = KSPROPERTY_SUPPORT_GET;
            return S_OK;
        }
        return E_PROP_SET_UNSUPPORTED;
    }
};

// ---------------- DirectShow Filter (IBaseFilter) ----------------
class SyncoraFilter : public IBaseFilter {
    std::atomic<long> ref_{1};
    CLSID clsid_;
    FILTER_STATE state_{State_Stopped};
    IFilterGraph* graph_{nullptr};
    IReferenceClock* clock_{nullptr};
    wchar_t name_[128]{};
    SyncoraPin* pin_;
public:
    SyncoraFilter(REFCLSID clsid, const wchar_t* shmName) : clsid_(clsid) {
        g_cLocks++;
        pin_ = new SyncoraPin(this, shmName);
    }
    ~SyncoraFilter() {
        if (pin_) { pin_->StopStream(); pin_->Release(); }
        if (clock_) clock_->Release();
        g_cLocks--;
    }
    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == IID_IPersist || riid == IID_IMediaFilter || riid == IID_IBaseFilter) {
            *ppv = static_cast<IBaseFilter*>(this); AddRef(); return S_OK;
        }
        *ppv = nullptr; return E_NOINTERFACE;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return ++ref_; }
    STDMETHODIMP_(ULONG) Release() override { long r = --ref_; if (!r) delete this; return r; }
    STDMETHODIMP GetClassID(CLSID* pClsID) override { if (!pClsID) return E_POINTER; *pClsID = clsid_; return S_OK; }
    STDMETHODIMP Stop() override { state_ = State_Stopped; pin_->StopStream(); return S_OK; }
    STDMETHODIMP Pause() override { state_ = State_Paused; return S_OK; }
    STDMETHODIMP Run(REFERENCE_TIME) override { state_ = State_Running; pin_->StartStream(); return S_OK; }
    STDMETHODIMP GetState(DWORD, FILTER_STATE* s) override { if (!s) return E_POINTER; *s = state_; return S_OK; }
    STDMETHODIMP SetSyncSource(IReferenceClock* c) override { if (clock_) clock_->Release(); clock_ = c; if (clock_) clock_->AddRef(); return S_OK; }
    STDMETHODIMP GetSyncSource(IReferenceClock** c) override { if (!c) return E_POINTER; *c = clock_; if (clock_) clock_->AddRef(); return S_OK; }
    STDMETHODIMP EnumPins(IEnumPins** pp) override { if (!pp) return E_POINTER; *pp = new SyncoraEnumPins(pin_); return S_OK; }
    STDMETHODIMP FindPin(LPCWSTR, IPin** pp) override { if (!pp) return E_POINTER; *pp = pin_; pin_->AddRef(); return S_OK; }
    STDMETHODIMP QueryFilterInfo(FILTER_INFO* pInfo) override {
        if (!pInfo) return E_POINTER;
        wcscpy_s(pInfo->achName, name_);
        pInfo->pGraph = graph_;
        if (graph_) graph_->AddRef();
        return S_OK;
    }
    STDMETHODIMP JoinFilterGraph(IFilterGraph* pGraph, LPCWSTR pName) override {
        graph_ = pGraph;
        if (pName) wcscpy_s(name_, pName); else name_[0] = 0;
        return S_OK;
    }
    STDMETHODIMP QueryVendorInfo(LPWSTR* p) override { return E_NOTIMPL; }
};

STDMETHODIMP SyncoraPin::QueryPinInfo(PIN_INFO* pInfo) {
    if (!pInfo) return E_POINTER;
    pInfo->pFilter = filter_;
    if (filter_) filter_->AddRef();
    pInfo->dir = PINDIR_OUTPUT;
    wcscpy_s(pInfo->achName, L"Capture");
    return S_OK;
}

// ---------------- COM Class Factory ----------------
class SyncoraFactory : public IClassFactory {
    std::atomic<long> ref_{1};
    CLSID clsid_;
    const wchar_t* shm_;
public:
    SyncoraFactory(REFCLSID c, const wchar_t* s) : clsid_(c), shm_(s) { g_cLocks++; }
    ~SyncoraFactory() { g_cLocks--; }
    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == IID_IClassFactory) { *ppv = static_cast<IClassFactory*>(this); AddRef(); return S_OK; }
        *ppv = nullptr; return E_NOINTERFACE;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return ++ref_; }
    STDMETHODIMP_(ULONG) Release() override { long r = --ref_; if (!r) delete this; return r; }
    STDMETHODIMP CreateInstance(IUnknown* pOuter, REFIID riid, void** ppv) override {
        if (pOuter) return CLASS_E_NOAGGREGATION;
        auto* f = new SyncoraFilter(clsid_, shm_);
        HRESULT hr = f->QueryInterface(riid, ppv);
        f->Release();
        return hr;
    }
    STDMETHODIMP LockServer(BOOL fLock) override { if (fLock) g_cLocks++; else g_cLocks--; return S_OK; }
};

static HRESULT RegisterOneCamera(REFCLSID clsid, const wchar_t* friendlyName, const wchar_t* dllPath) {
    LPOLESTR clsidStr = nullptr;
    StringFromCLSID(clsid, &clsidStr);
    wchar_t keyPath[256];
    swprintf_s(keyPath, 256, L"CLSID\\%s", clsidStr);
    HKEY hKey = nullptr;
    if (RegCreateKeyExW(HKEY_CLASSES_ROOT, keyPath, 0, nullptr, 0, KEY_WRITE, nullptr, &hKey, nullptr) == ERROR_SUCCESS) {
        RegSetValueExW(hKey, nullptr, 0, REG_SZ, (BYTE*)friendlyName, (DWORD)((wcslen(friendlyName) + 1) * sizeof(wchar_t)));
        HKEY hInproc = nullptr;
        if (RegCreateKeyExW(hKey, L"InprocServer32", 0, nullptr, 0, KEY_WRITE, nullptr, &hInproc, nullptr) == ERROR_SUCCESS) {
            RegSetValueExW(hInproc, nullptr, 0, REG_SZ, (BYTE*)dllPath, (DWORD)((wcslen(dllPath) + 1) * sizeof(wchar_t)));
            const wchar_t* tm = L"Both";
            RegSetValueExW(hInproc, L"ThreadingModel", 0, REG_SZ, (BYTE*)tm, (DWORD)((wcslen(tm) + 1) * sizeof(wchar_t)));
            RegCloseKey(hInproc);
        }
        RegCloseKey(hKey);
    }
    CoTaskMemFree(clsidStr);

    IFilterMapper2* fm2 = nullptr;
    HRESULT hr = CoCreateInstance(CLSID_FilterMapper2, nullptr, CLSCTX_INPROC_SERVER, IID_IFilterMapper2, (void**)&fm2);
    if (SUCCEEDED(hr) && fm2) {
        REGPINTYPES pinTypes = { &MEDIATYPE_Video, &MEDIASUBTYPE_RGB24 };
        REGFILTERPINS2 pins = { REG_PINFLAG_B_OUTPUT, 1, 1, &pinTypes, 0, nullptr, &PIN_CATEGORY_CAPTURE };
        REGFILTER2 rf2{};
        rf2.dwVersion = 2;
        rf2.dwMerit = MERIT_DO_NOT_USE;
        rf2.cPins2 = 1;
        rf2.rgPins2 = &pins;
        hr = fm2->RegisterFilter(clsid, friendlyName, nullptr, &CLSID_VideoInputDeviceCategory, friendlyName, &rf2);
        fm2->Release();
    }
    return hr;
}

extern "C" {
BOOL WINAPI DllMain(HINSTANCE hInst, DWORD reason, LPVOID) {
    if (reason == DLL_PROCESS_ATTACH) { g_hInst = hInst; DisableThreadLibraryCalls(hInst); }
    return TRUE;
}
STDAPI DllCanUnloadNow() { return (g_cLocks.load() == 0) ? S_OK : S_FALSE; }
STDAPI DllGetClassObject(REFCLSID rclsid, REFIID riid, LPVOID* ppv) {
    if (rclsid == CLSID_SyncoraFrontCam) {
        auto* fac = new SyncoraFactory(CLSID_SyncoraFrontCam, L"Local\\SyncoraCamFront");
        HRESULT hr = fac->QueryInterface(riid, ppv); fac->Release(); return hr;
    }
    if (rclsid == CLSID_SyncoraBackCam) {
        auto* fac = new SyncoraFactory(CLSID_SyncoraBackCam, L"Local\\SyncoraCamBack");
        HRESULT hr = fac->QueryInterface(riid, ppv); fac->Release(); return hr;
    }
    return CLASS_E_CLASSNOTAVAILABLE;
}
STDAPI DllRegisterServer() {
    CoInitialize(nullptr);
    wchar_t dllPath[MAX_PATH]{};
    GetModuleFileNameW(g_hInst, dllPath, MAX_PATH);
    HRESULT hr1 = RegisterOneCamera(CLSID_SyncoraFrontCam, L"Syncora Front Camera", dllPath);
    HRESULT hr2 = RegisterOneCamera(CLSID_SyncoraBackCam,  L"Syncora Back Camera",  dllPath);
    CoUninitialize();
    return (SUCCEEDED(hr1) && SUCCEEDED(hr2)) ? S_OK : E_FAIL;
}
STDAPI DllUnregisterServer() {
    CoInitialize(nullptr);
    IFilterMapper2* fm2 = nullptr;
    if (SUCCEEDED(CoCreateInstance(CLSID_FilterMapper2, nullptr, CLSCTX_INPROC_SERVER, IID_IFilterMapper2, (void**)&fm2)) && fm2) {
        fm2->UnregisterFilter(&CLSID_VideoInputDeviceCategory, L"Syncora Front Camera", CLSID_SyncoraFrontCam);
        fm2->UnregisterFilter(&CLSID_VideoInputDeviceCategory, L"Syncora Back Camera",  CLSID_SyncoraBackCam);
        fm2->Release();
    }
    CoUninitialize();
    return S_OK;
}
}
