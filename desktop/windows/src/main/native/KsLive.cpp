#include "KsLive.h"
#include <codecapi.h>
#include <d3d11_4.h>
#include <dwmapi.h>
#include <dxgi1_4.h>
#include <mfapi.h>
#include <mferror.h>
#include <mfidl.h>
#include <mftransform.h>
#include <strmif.h>
#include <timeapi.h>
#include <windows.graphics.capture.interop.h>
#include <windows.graphics.directx.direct3d11.interop.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Foundation.Metadata.h>
#include <winrt/Windows.Graphics.Capture.h>
#include <winrt/Windows.Graphics.DirectX.Direct3D11.h>
#include <winrt/Windows.Graphics.DirectX.h>
#include <winrt/Windows.Security.Authorization.AppCapabilityAccess.h>
#include <algorithm>
#include <atomic>
#include <cmath>
#include <condition_variable>
#include <cstring>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace wgc = winrt::Windows::Graphics::Capture;
namespace wgd = winrt::Windows::Graphics::DirectX;
using winrt::check_hresult;
using winrt::com_ptr;

static const UINT32 kBitsPerSecond = 8000000; // as on the Mac
static const UINT32 kFramesPerSecond = 60;
static const int64_t kLeastGapUs = 15000;     // a 144 Hz display is shown at about 60
static const int64_t kSettleUs = 200000;      // a window being resized: one new encoder at the end, not one per step
static const int64_t kSharpenUs = 120000;     // after the last change, the still picture once more, sharper

// ---- Places ---------------------------------------------------------------------------------------------

static bool KsValidArea(KsArea a) {
    return std::isfinite(a.x) && std::isfinite(a.y) && std::isfinite(a.width) && std::isfinite(a.height) &&
        a.width > 0 && a.height > 0;
}

SIZE KsFit(double w, double h) {
    if (!std::isfinite(w) || !std::isfinite(h) || !(w > 0) || !(h > 0)) return { 2, 2 };
    double s = std::min({ 1.0, 1920.0 / std::max(w, 1.0), 1080.0 / std::max(h, 1.0) });
    auto even = [](double v) { return std::max(2L, (LONG)std::floor(v / 2 + 0.001) * 2); };
    return { even(w * s), even(h * s) };
}

KsArea KsClamp(KsArea a, double w, double h) {
    if (!KsValidArea(a) || !std::isfinite(w) || !std::isfinite(h) || !(w > 0) || !(h > 0)) {
        return { 0.0, 0.0, 0.0, 0.0 };
    }
    double aw = std::round(std::clamp(a.width, std::min(16.0, w), w)), ah = std::round(std::clamp(a.height, std::min(16.0, h), h));
    return { std::round(std::clamp(a.x, 0.0, w - aw)), std::round(std::clamp(a.y, 0.0, h - ah)), aw, ah };
}

RECT KsDisplay(int64_t display) {
    MONITORINFO info = { sizeof(info) };
    return GetMonitorInfoW((HMONITOR)(intptr_t)display, &info) ? info.rcMonitor : RECT{};
}

RECT KsWindowRect(HWND window) {
    RECT r = {};
    if (FAILED(DwmGetWindowAttribute(window, DWMWA_EXTENDED_FRAME_BOUNDS, &r, sizeof(r)))) GetWindowRect(window, &r);
    return r;
}

/// The clock of Java's System.nanoTime(), in microseconds.
static int64_t nowUs() {
    static const int64_t f = [] { LARGE_INTEGER v; QueryPerformanceFrequency(&v); return v.QuadPart; }();
    LARGE_INTEGER t;
    QueryPerformanceCounter(&t);
    return t.QuadPart / f * 1000000 + t.QuadPart % f * 1000000 / f;
}

// ---- H.264 ----------------------------------------------------------------------------------------------

struct Encoded { std::vector<uint8_t> bytes; int64_t ptsUs; bool key; };

/// Media Foundation's encoder: the graphics chip's when there is one, else Windows' own in software.
class Encoder {
public:
    static std::unique_ptr<Encoder> open(ID3D11Device *device, IMFDXGIDeviceManager *manager, SIZE size, UINT32 bitsPerSecond) {
        for (bool hardware : { true, false }) {
            IMFActivate **found = nullptr;
            UINT32 count = 0;
            MFT_REGISTER_TYPE_INFO in = { MFMediaType_Video, MFVideoFormat_NV12 }, out = { MFMediaType_Video, MFVideoFormat_H264 };
            UINT32 flags = MFT_ENUM_FLAG_SORTANDFILTER | (hardware ? MFT_ENUM_FLAG_HARDWARE : MFT_ENUM_FLAG_SYNCMFT);
            if (FAILED(MFTEnumEx(MFT_CATEGORY_VIDEO_ENCODER, flags, &in, &out, &found, &count))) continue;
            std::unique_ptr<Encoder> made;
            for (UINT32 i = 0; i < count; i++) {
                if (!made) try {
                    auto e = std::unique_ptr<Encoder>(new Encoder());
                    e->rate = e->asked = bitsPerSecond;
                    e->prepare(found[i], device, manager, size, hardware);
                    made = std::move(e);
                } catch (...) {} // the next one, at last the software encoder
                found[i]->Release();
            }
            CoTaskMemFree(found);
            if (made) return made;
        }
        return nullptr;
    }

    ~Encoder() {
        if (!mft) return;
        mft->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
        mft->ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
        mft->ProcessMessage(MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
        com_ptr<IMFShutdown> down;
        if (mft.try_as(down)) down->Shutdown();
        if (activate) activate->ShutdownObject();
    }

    /// Takes one NV12 picture; false when the encoder is still busy with the last ones.
    bool put(ID3D11Texture2D *picture, int64_t ptsUs, bool key, std::vector<Encoded> &out) {
        if (events) {
            int64_t until = nowUs() + 60000;
            while (pump(out), wants == 0) {
                if (nowUs() > until) return false;
                Sleep(1);
            }
        }
        if (key) set(CODECAPI_AVEncVideoForceKeyFrame, 1);
        com_ptr<IMFSample> sample;
        check_hresult(MFCreateSample(sample.put()));
        com_ptr<IMFMediaBuffer> buffer;
        if (events) {
            check_hresult(MFCreateDXGISurfaceBuffer(__uuidof(ID3D11Texture2D), picture, 0, FALSE, buffer.put()));
            DWORD length = 0;
            check_hresult(buffer.as<IMF2DBuffer>()->GetContiguousLength(&length));
            check_hresult(buffer->SetCurrentLength(length));
        } else {
            buffer = copied(picture);
        }
        check_hresult(sample->AddBuffer(buffer.get()));
        check_hresult(sample->SetSampleTime(ptsUs * 10));
        check_hresult(sample->SetSampleDuration(10000000 / kFramesPerSecond));
        check_hresult(mft->ProcessInput(0, sample.get(), 0));
        if (events) wants--; else while (take(out)) {}
        waiting++;
        return true;
    }

    /// What is ready now. Waits up to `ms` for a picture still inside.
    void drain(std::vector<Encoded> &out, int ms) {
        if (!events) return;
        int64_t until = nowUs() + ms * 1000;
        for (pump(out); out.empty() && waiting > 0 && nowUs() < until; pump(out)) Sleep(1);
    }

    /// Changes the running encoder: no new one, no keyframe. One that refuses keeps its rate.
    void bitRate(UINT32 bitsPerSecond) {
        if (bitsPerSecond == asked) return;
        asked = bitsPerSecond;
        // The peak is never under the mean: up, the peak first; down, the mean first.
        bool up = bitsPerSecond > rate;
        if (up) set(CODECAPI_AVEncCommonMaxBitRate, bitsPerSecond * 2);
        if (set(CODECAPI_AVEncCommonMeanBitRate, bitsPerSecond)) {
            if (!up) set(CODECAPI_AVEncCommonMaxBitRate, bitsPerSecond * 2);
            rate = bitsPerSecond;
        } else if (up) {
            set(CODECAPI_AVEncCommonMaxBitRate, rate * 2);
        }
    }

    const bool &onChip = hardware;

private:
    void prepare(IMFActivate *a, ID3D11Device *d, IMFDXGIDeviceManager *manager, SIZE s, bool hw) {
        activate.copy_from(a);
        device.copy_from(d);
        size = s;
        hardware = hw;
        check_hresult(a->ActivateObject(IID_PPV_ARGS(mft.put())));
        com_ptr<IMFAttributes> attributes;
        if (SUCCEEDED(mft->GetAttributes(attributes.put()))) {
            UINT32 async = 0;
            attributes->GetUINT32(MF_TRANSFORM_ASYNC, &async);
            if (async) {
                check_hresult(attributes->SetUINT32(MF_TRANSFORM_ASYNC_UNLOCK, TRUE));
                events = mft.as<IMFMediaEventGenerator>();
            }
            attributes->SetUINT32(MF_LOW_LATENCY, TRUE);
        }
        if (hw) {
            if (!events) winrt::throw_hresult(E_NOTIMPL);
            check_hresult(mft->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER, (ULONG_PTR)manager));
        }
        mft.try_as(codec);
        set(CODECAPI_AVEncCommonRateControlMode, eAVEncCommonRateControlMode_PeakConstrainedVBR);
        set(CODECAPI_AVEncCommonMeanBitRate, rate);
        set(CODECAPI_AVEncCommonMaxBitRate, rate * 2);
        set(CODECAPI_AVEncMPVDefaultBPictureCount, 0);
        set(CODECAPI_AVEncMPVGOPSize, 0x7fffffff / 1000); // a whole picture only when asked for
        lowLatency();

        com_ptr<IMFMediaType> out;
        check_hresult(MFCreateMediaType(out.put()));
        common(out.get());
        check_hresult(out->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_H264));
        check_hresult(out->SetUINT32(MF_MT_AVG_BITRATE, rate));
        check_hresult(out->SetUINT32(MF_MT_MPEG2_PROFILE, eAVEncH264VProfile_High));
        if (FAILED(mft->SetOutputType(0, out.get(), 0))) {
            check_hresult(out->SetUINT32(MF_MT_MPEG2_PROFILE, eAVEncH264VProfile_Main));
            check_hresult(mft->SetOutputType(0, out.get(), 0));
        }
        com_ptr<IMFMediaType> in;
        check_hresult(MFCreateMediaType(in.put()));
        common(in.get());
        check_hresult(in->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_NV12));
        check_hresult(mft->SetInputType(0, in.get(), 0));
        lowLatency();
        check_hresult(mft->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0));
        check_hresult(mft->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0));
    }

    void common(IMFMediaType *t) {
        check_hresult(t->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video));
        check_hresult(MFSetAttributeSize(t, MF_MT_FRAME_SIZE, size.cx, size.cy));
        check_hresult(MFSetAttributeRatio(t, MF_MT_FRAME_RATE, kFramesPerSecond, 1));
        check_hresult(MFSetAttributeRatio(t, MF_MT_PIXEL_ASPECT_RATIO, 1, 1));
        check_hresult(t->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive));
        check_hresult(t->SetUINT32(MF_MT_VIDEO_NOMINAL_RANGE, MFNominalRange_16_235));
        check_hresult(t->SetUINT32(MF_MT_YUV_MATRIX, MFVideoTransferMatrix_BT709));
        check_hresult(t->SetUINT32(MF_MT_VIDEO_PRIMARIES, MFVideoPrimaries_BT709));
        check_hresult(t->SetUINT32(MF_MT_TRANSFER_FUNCTION, MFVideoTransFunc_709));
    }

    bool set(const GUID &what, UINT32 value) {
        if (!codec) return false;
        VARIANT v = {};
        v.vt = VT_UI4;
        v.ulVal = value;
        return SUCCEEDED(codec->SetValue(&what, &v));
    }
    void lowLatency() {
        if (!codec) return;
        VARIANT v = {};
        v.vt = VT_BOOL;
        v.boolVal = VARIANT_TRUE;
        codec->SetValue(&CODECAPI_AVLowLatencyMode, &v);
    }

    void pump(std::vector<Encoded> &out) {
        com_ptr<IMFMediaEvent> event;
        while (SUCCEEDED(events->GetEvent(MF_EVENT_FLAG_NO_WAIT, event.put()))) {
            MediaEventType type = MEUnknown;
            HRESULT status = S_OK;
            event->GetType(&type);
            event->GetStatus(&status);
            event = nullptr;
            check_hresult(status);
            if (type == METransformNeedInput) wants++;
            if (type == METransformHaveOutput) take(out);
            if (type == MEError) winrt::throw_hresult(E_FAIL);
        }
    }

    bool take(std::vector<Encoded> &out) {
        MFT_OUTPUT_STREAM_INFO info = {};
        check_hresult(mft->GetOutputStreamInfo(0, &info));
        MFT_OUTPUT_DATA_BUFFER data = {};
        com_ptr<IMFSample> own;
        if (!(info.dwFlags & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES))) {
            com_ptr<IMFMediaBuffer> room;
            check_hresult(MFCreateSample(own.put()));
            check_hresult(MFCreateMemoryBuffer(std::max<DWORD>(info.cbSize, size.cx * size.cy * 2), room.put()));
            check_hresult(own->AddBuffer(room.get()));
            data.pSample = own.get();
        }
        DWORD status = 0;
        HRESULT hr = mft->ProcessOutput(0, 1, &data, &status);
        if (data.pEvents) data.pEvents->Release();
        com_ptr<IMFSample> sample;
        if (own) sample = own; else sample.attach(data.pSample);
        if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) return false;
        if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
            com_ptr<IMFMediaType> type;
            check_hresult(mft->GetOutputAvailableType(0, 0, type.put()));
            check_hresult(mft->SetOutputType(0, type.get(), 0));
            return true;
        }
        check_hresult(hr);
        com_ptr<IMFMediaBuffer> buffer;
        check_hresult(sample->ConvertToContiguousBuffer(buffer.put()));
        BYTE *bytes = nullptr;
        DWORD length = 0;
        check_hresult(buffer->Lock(&bytes, nullptr, &length));
        LONGLONG time = 0;
        sample->GetSampleTime(&time);
        UINT32 clean = 0;
        sample->GetUINT32(MFSampleExtension_CleanPoint, &clean);
        out.push_back({ { bytes, bytes + length }, time / 10, clean != 0 });
        buffer->Unlock();
        if (waiting > 0) waiting--;
        return true;
    }

    /// The software encoder reads plain memory.
    com_ptr<IMFMediaBuffer> copied(ID3D11Texture2D *picture) {
        com_ptr<ID3D11DeviceContext> context;
        device->GetImmediateContext(context.put());
        if (!staging) {
            D3D11_TEXTURE2D_DESC d = {};
            picture->GetDesc(&d);
            d.BindFlags = 0;
            d.MiscFlags = 0;
            d.Usage = D3D11_USAGE_STAGING;
            d.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
            check_hresult(device->CreateTexture2D(&d, nullptr, staging.put()));
        }
        context->CopyResource(staging.get(), picture);
        D3D11_MAPPED_SUBRESOURCE map = {};
        check_hresult(context->Map(staging.get(), 0, D3D11_MAP_READ, 0, &map));
        com_ptr<IMFMediaBuffer> buffer;
        DWORD length = size.cx * size.cy * 3 / 2;
        HRESULT hr = MFCreateMemoryBuffer(length, buffer.put());
        BYTE *to = nullptr;
        if (SUCCEEDED(hr)) hr = buffer->Lock(&to, nullptr, nullptr);
        if (SUCCEEDED(hr)) {
            auto from = (const BYTE *)map.pData;
            for (LONG y = 0; y < size.cy * 3 / 2; y++) memcpy(to + y * size.cx, from + y * map.RowPitch, size.cx);
            buffer->Unlock();
            buffer->SetCurrentLength(length);
        }
        context->Unmap(staging.get(), 0);
        check_hresult(hr);
        return buffer;
    }

    com_ptr<IMFActivate> activate;
    com_ptr<IMFTransform> mft;
    com_ptr<IMFMediaEventGenerator> events; // the graphics chip's encoders work by events
    com_ptr<ICodecAPI> codec;
    com_ptr<ID3D11Device> device;
    com_ptr<ID3D11Texture2D> staging;
    SIZE size = {};
    bool hardware = false;
    UINT32 rate = kBitsPerSecond, asked = kBitsPerSecond;
    int wants = 0, waiting = 0;
};

// ---- The pieces of an encoded picture --------------------------------------------------------------------

struct Nal { const uint8_t *at; size_t length; }; // without its start code

static std::vector<Nal> nals(const std::vector<uint8_t> &b) {
    std::vector<Nal> all;
    size_t begin = SIZE_MAX, n = b.size();
    for (size_t i = 0; i + 2 < n; i++) {
        if (b[i] || b[i + 1] || b[i + 2] != 1) continue;
        if (begin != SIZE_MAX) all.push_back({ &b[begin], i - begin });
        begin = i + 3;
        i += 2;
    }
    if (begin != SIZE_MAX && begin < n) all.push_back({ &b[begin], n - begin });
    for (auto &x : all) while (x.length > 1 && x.at[x.length - 1] == 0) x.length--; // the next start code's zero
    return all;
}

// ---- One picture on its way to the TV ---------------------------------------------------------------------

/// Tracks Kiran Beam windows hidden by a session so KsOutline windows stay excluded on close.
static void hideOwnWindows(std::vector<HWND> &hidden) {
    struct Ctx { std::vector<HWND> *hidden; } ctx = { &hidden };
    EnumWindows([](HWND w, LPARAM p) -> BOOL {
        DWORD pid = 0;
        GetWindowThreadProcessId(w, &pid);
        if (pid != GetCurrentProcessId() || !IsWindowVisible(w)) return TRUE;
        DWORD affinity = WDA_NONE;
        if (GetWindowDisplayAffinity(w, &affinity) && affinity == WDA_EXCLUDEFROMCAPTURE) return TRUE;
        if (SetWindowDisplayAffinity(w, WDA_EXCLUDEFROMCAPTURE)) {
            ((Ctx *)p)->hidden->push_back(w);
        }
        return TRUE;
    }, (LPARAM)&ctx);
}

static void restoreOwnWindows(std::vector<HWND> &hidden) {
    for (HWND w : hidden) {
        if (IsWindow(w)) SetWindowDisplayAffinity(w, WDA_NONE);
    }
    hidden.clear();
}

class Session : public std::enable_shared_from_this<Session> {
public:
    Session(int64_t n, KsWhat w, int64_t t, KsArea a, KsFormatCallback f, KsFrameCallback p, KsEndCallback e)
        : number(n), what(w), target(t), area(a), format(f), frame(p), end(e) {}

    void run() {
        winrt::init_apartment(winrt::apartment_type::multi_threaded);
        KsRealPixels real;
        timeBeginPeriod(1);
        bool media = SUCCEEDED(MFStartup(MF_VERSION, MFSTARTUP_LITE));
        try {
            if (media && open()) loop(); else finish(KsEndFailed);
        } catch (...) {
            finish(KsEndFailed);
        }
        close();
        if (media) MFShutdown();
        timeEndPeriod(1);
        end(number, reason);
    }

    void keyframe() { std::lock_guard l(lock); wantKey = true; wake.notify_all(); }
    void bitrate(UINT32 bitsPerSecond) { wantRate = bitsPerSecond; }
    void move(KsArea a) { std::lock_guard l(lock); area = a; moved = true; wake.notify_all(); }
    void finish(KsEnd why) {
        std::lock_guard l(lock);
        if (stopping) return;
        stopping = true;
        reason = why;
        wake.notify_all();
    }

private:
    bool open() {
        auto interop = winrt::get_activation_factory<wgc::GraphicsCaptureItem, IGraphicsCaptureItemInterop>();
        auto id = winrt::guid_of<wgc::GraphicsCaptureItem>();
        if (what == KsWhatWindow) {
            if (!IsWindow((HWND)(intptr_t)target)) { finish(KsEndWindowClosed); return true; }
            check_hresult(interop->CreateForWindow((HWND)(intptr_t)target, id, winrt::put_abi(item)));
        } else {
            if (what == KsWhatPart && !KsValidArea(area)) { finish(KsEndFailed); return false; }
            if (IsRectEmpty(&(display = KsDisplay(target)))) return false;
            check_hresult(interop->CreateForMonitor((HMONITOR)(intptr_t)target, id, winrt::put_abi(item)));
            hideOwnWindows(hiddenWindows);
        }

        D3D_FEATURE_LEVEL level = D3D_FEATURE_LEVEL_11_0;
        UINT flags = D3D11_CREATE_DEVICE_BGRA_SUPPORT | D3D11_CREATE_DEVICE_VIDEO_SUPPORT;
        if (FAILED(D3D11CreateDevice(nullptr, D3D_DRIVER_TYPE_HARDWARE, nullptr, flags, nullptr, 0, D3D11_SDK_VERSION, device.put(), &level, context.put())))
            check_hresult(D3D11CreateDevice(nullptr, D3D_DRIVER_TYPE_WARP, nullptr, D3D11_CREATE_DEVICE_BGRA_SUPPORT, nullptr, 0, D3D11_SDK_VERSION, device.put(), &level, context.put()));
        device.as<ID3D11Multithread>()->SetMultithreadProtected(TRUE);
        UINT token = 0;
        check_hresult(MFCreateDXGIDeviceManager(&token, manager.put()));
        check_hresult(manager->ResetDevice(device.get(), token));
        video = device.as<ID3D11VideoDevice>();
        videoContext = context.as<ID3D11VideoContext>();

        winrt::com_ptr<::IInspectable> wrapped;
        check_hresult(CreateDirect3D11DeviceFromDXGIDevice(device.as<IDXGIDevice>().get(), wrapped.put()));
        winrtDevice = wrapped.as<wgd::Direct3D11::IDirect3DDevice>();
        poolSize = item.Size();
        pool = wgc::Direct3D11CaptureFramePool::CreateFreeThreaded(winrtDevice, wgd::DirectXPixelFormat::B8G8R8A8UIntNormalized, 3, poolSize);
        std::weak_ptr<Session> weak = shared_from_this();
        arrived = pool.FrameArrived(winrt::auto_revoke, [weak](auto &&from, auto &&) {
            auto self = weak.lock();
            if (!self) return;
            auto next = from.TryGetNextFrame();
            if (!next) return;
            std::lock_guard l(self->lock);
            if (self->stopping) return;
            // Skip duplicate WGC frames when the capture clock has not advanced (static screen).
            int64_t relTime = next.SystemRelativeTime().count();
            if (self->hasFrameTime && relTime <= self->lastFrameTime) { next.Close(); return; }
            self->hasFrameTime = true;
            self->lastFrameTime = relTime;
            if (self->held) self->held.Close();
            self->held = next;
            self->fresh = true;
            self->wake.notify_all();
        });
        closed = item.Closed(winrt::auto_revoke, [weak](auto &&, auto &&) {
            if (auto self = weak.lock()) self->finish(self->what == KsWhatWindow ? KsEndWindowClosed : KsEndFailed);
        });
        session = pool.CreateCaptureSession(item);
        using Info = winrt::Windows::Foundation::Metadata::ApiInformation;
        if (Info::IsPropertyPresent(L"Windows.Graphics.Capture.GraphicsCaptureSession", L"IsBorderRequired")) try {
            wgc::GraphicsCaptureAccess::RequestAccessAsync(wgc::GraphicsCaptureAccessKind::Borderless).get();
            session.IsBorderRequired(false); // our own orange outline says it; Windows' yellow one stays where it is refused
        } catch (...) {}
        session.IsCursorCaptureEnabled(true);
        session.StartCapture();
        return true;
    }

    void loop() {
        int64_t last = 0, resized = 0, lastHide = nowUs();
        bool sharpen = false;
        SIZE coming = {};
        for (;;) {
            bool key;
            {
                std::unique_lock l(lock);
                auto something = [&] { return stopping || (held && (fresh || wantKey || moved)); };
                wake.wait_for(l, std::chrono::microseconds(resized ? 50000 : sharpen ? kSharpenUs : 1000000), something);
                // Windows does not always tell that a captured window was closed.
                if (!stopping && what == KsWhatWindow && !IsWindow((HWND)(intptr_t)target)) { stopping = true; reason = KsEndWindowClosed; }
                if (stopping) return;
                int64_t checkNow = nowUs();
                if (what != KsWhatWindow && checkNow - lastHide >= 500000) {
                    hideOwnWindows(hiddenWindows);
                    lastHide = checkNow;
                }
                if (!something() && !resized && !sharpen) continue;
                int64_t early = last + kLeastGapUs - nowUs();
                if (early > 0) { // the newest picture after the gap, not the first
                    wake.wait_for(l, std::chrono::microseconds(early), [&] { return stopping; });
                    if (stopping) return;
                }
                key = wantKey;
                bool changed = fresh || moved;
                wantKey = fresh = moved = false;
                if (!held) continue;
                auto now = held.ContentSize();
                if (now.Width != poolSize.Width || now.Height != poolSize.Height) {
                    poolSize = { std::max(1, now.Width), std::max(1, now.Height) };
                    pool.Recreate(winrtDevice, wgd::DirectXPixelFormat::B8G8R8A8UIntNormalized, 3, poolSize);
                }
                D3D11_TEXTURE2D_DESC room = {};
                auto texture = surface(held);
                texture->GetDesc(&room);
                RECT from = { 0, 0, (LONG)std::min<UINT>(room.Width, std::max(1, now.Width)), (LONG)std::min<UINT>(room.Height, std::max(1, now.Height)) };
                if (what == KsWhatPart) {
                    KsArea a = KsClamp(area, from.right, from.bottom);
                    if (!KsValidArea(a)) { stopping = true; reason = KsEndFailed; return; }
                    from = { (LONG)a.x, (LONG)a.y, (LONG)(a.x + a.width), (LONG)(a.y + a.height) };
                }
                SIZE want = KsFit(from.right - from.left, from.bottom - from.top);
                if (!encoder) {
                    use(want);
                    key = true;
                } else if (want.cx != size.cx || want.cy != size.cy) {
                    if (want.cx != coming.cx || want.cy != coming.cy) { coming = want; resized = nowUs(); }
                    if (nowUs() - resized >= kSettleUs) { use(want); key = true; resized = 0; }
                } else {
                    resized = 0;
                }
                sharpen = changed || resized;
                convert(texture.get(), from);
            }
            last = nowUs();
            std::vector<Encoded> out;
            encoder->bitRate(wantRate);
            if (!encoder->put(nv12[at].get(), last, key, out)) { encoder = nullptr; keyframe(); continue; } // it hangs: a new one
            encoder->drain(out, 40);
            for (auto &e : out) send(e);
        }
    }

    static com_ptr<ID3D11Texture2D> surface(const wgc::Direct3D11CaptureFrame &f) {
        auto access = f.Surface().as<::Windows::Graphics::DirectX::Direct3D11::IDirect3DDxgiInterfaceAccess>();
        com_ptr<ID3D11Texture2D> texture;
        check_hresult(access->GetInterface(IID_PPV_ARGS(texture.put())));
        return texture;
    }

    void use(SIZE s) {
        encoder = nullptr;
        size = s;
        sps.clear();
        pps.clear();
        told = false;
        encoder = Encoder::open(device.get(), manager.get(), s, wantRate);
        if (!encoder) winrt::throw_hresult(E_FAIL);
        for (auto &t : nv12) {
            D3D11_TEXTURE2D_DESC d = { (UINT)s.cx, (UINT)s.cy, 1, 1, DXGI_FORMAT_NV12, { 1, 0 }, D3D11_USAGE_DEFAULT, D3D11_BIND_RENDER_TARGET };
            t = nullptr;
            check_hresult(device->CreateTexture2D(&d, nullptr, t.put()));
        }
        processor = nullptr;
    }

    /// Cuts, scales and turns into NV12, all on the graphics chip.
    void convert(ID3D11Texture2D *from, RECT part) {
        D3D11_TEXTURE2D_DESC d = {};
        from->GetDesc(&d);
        if (!processor || d.Width != inWidth || d.Height != inHeight) {
            inWidth = d.Width;
            inHeight = d.Height;
            D3D11_VIDEO_PROCESSOR_CONTENT_DESC c = {};
            c.InputFrameFormat = D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE;
            c.InputFrameRate = c.OutputFrameRate = { kFramesPerSecond, 1 };
            c.InputWidth = d.Width;
            c.InputHeight = d.Height;
            c.OutputWidth = size.cx;
            c.OutputHeight = size.cy;
            c.Usage = D3D11_VIDEO_USAGE_PLAYBACK_NORMAL;
            processor = nullptr;
            shapes = nullptr;
            check_hresult(video->CreateVideoProcessorEnumerator(&c, shapes.put()));
            check_hresult(video->CreateVideoProcessor(shapes.get(), 0, processor.put()));
            videoContext->VideoProcessorSetStreamAutoProcessingMode(processor.get(), 0, FALSE);
            D3D11_VIDEO_PROCESSOR_COLOR_SPACE rgb = {}, yuv = {};
            rgb.RGB_Range = 0;
            yuv.YCbCr_Matrix = 1; // BT.709
            yuv.Nominal_Range = D3D11_VIDEO_PROCESSOR_NOMINAL_RANGE_16_235;
            videoContext->VideoProcessorSetStreamColorSpace(processor.get(), 0, &rgb);
            videoContext->VideoProcessorSetOutputColorSpace(processor.get(), &yuv);
        }
        at = (at + 1) % 6;
        D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC iv = {};
        iv.ViewDimension = D3D11_VPIV_DIMENSION_TEXTURE2D;
        D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC ov = {};
        ov.ViewDimension = D3D11_VPOV_DIMENSION_TEXTURE2D;
        com_ptr<ID3D11VideoProcessorInputView> in;
        com_ptr<ID3D11VideoProcessorOutputView> out;
        check_hresult(video->CreateVideoProcessorInputView(from, shapes.get(), &iv, in.put()));
        check_hresult(video->CreateVideoProcessorOutputView(nv12[at].get(), shapes.get(), &ov, out.put()));
        RECT to = { 0, 0, size.cx, size.cy };
        videoContext->VideoProcessorSetStreamSourceRect(processor.get(), 0, TRUE, &part);
        videoContext->VideoProcessorSetStreamDestRect(processor.get(), 0, TRUE, &to);
        videoContext->VideoProcessorSetOutputTargetRect(processor.get(), TRUE, &to);
        D3D11_VIDEO_PROCESSOR_STREAM stream = {};
        stream.Enable = TRUE;
        stream.pInputSurface = in.get();
        check_hresult(videoContext->VideoProcessorBlt(processor.get(), out.get(), 0, 1, &stream));
    }

    /// Every whole picture carries its parameter sets in front; the TV is told a new size before it.
    void send(const Encoded &e) {
        {
            std::lock_guard l(lock);
            if (stopping) return;
        }
        auto parts = nals(e.bytes);
        bool key = e.key;
        for (auto &n : parts) {
            int type = n.at[0] & 31;
            if (type == 7) sps.assign(n.at, n.at + n.length);
            if (type == 8) pps.assign(n.at, n.at + n.length);
            if (type == 5) key = true;
        }
        if (sps.empty() || pps.empty()) { keyframe(); return; }
        if (!told) {
            if (!key) { keyframe(); return; }
            format(number, size.cx, size.cy, sps.data(), (int32_t)sps.size(), pps.data(), (int32_t)pps.size());
            told = true;
        }
        std::vector<uint8_t> all;
        all.reserve(e.bytes.size() + 128);
        auto add = [&](const uint8_t *at, size_t n) {
            static const uint8_t code[] = { 0, 0, 0, 1 };
            all.insert(all.end(), code, code + 4);
            all.insert(all.end(), at, at + n);
        };
        if (key) { add(sps.data(), sps.size()); add(pps.data(), pps.size()); }
        for (auto &n : parts) { int type = n.at[0] & 31; if (type >= 1 && type <= 5) add(n.at, n.length); }
        if (!all.empty()) frame(number, all.data(), (int32_t)all.size(), e.ptsUs, key);
    }

    void close() {
        arrived.revoke();
        closed.revoke();
        try { if (session) session.Close(); } catch (...) {}
        try { if (pool) pool.Close(); } catch (...) {}
        std::lock_guard l(lock);
        held = nullptr;
        encoder = nullptr;
        if (what != KsWhatWindow) restoreOwnWindows(hiddenWindows);
    }

    const int64_t number;
    const KsWhat what;
    const int64_t target;
    KsArea area;
    const KsFormatCallback format;
    const KsFrameCallback frame;
    const KsEndCallback end;

    std::mutex lock;
    std::condition_variable wake;
    bool stopping = false, fresh = false, wantKey = false, moved = false, hasFrameTime = false;
    int64_t lastFrameTime = 0;
    KsEnd reason = KsEndStopped;
    wgc::Direct3D11CaptureFrame held{ nullptr };

    RECT display = {};
    std::vector<HWND> hiddenWindows;
    wgc::GraphicsCaptureItem item{ nullptr };
    wgc::Direct3D11CaptureFramePool pool{ nullptr };
    wgc::GraphicsCaptureSession session{ nullptr };
    wgc::Direct3D11CaptureFramePool::FrameArrived_revoker arrived;
    wgc::GraphicsCaptureItem::Closed_revoker closed;
    wgd::Direct3D11::IDirect3DDevice winrtDevice{ nullptr };
    winrt::Windows::Graphics::SizeInt32 poolSize = {};
    com_ptr<ID3D11Device> device;
    com_ptr<ID3D11DeviceContext> context;
    com_ptr<IMFDXGIDeviceManager> manager;
    com_ptr<ID3D11VideoDevice> video;
    com_ptr<ID3D11VideoContext> videoContext;
    com_ptr<ID3D11VideoProcessorEnumerator> shapes;
    com_ptr<ID3D11VideoProcessor> processor;
    UINT inWidth = 0, inHeight = 0;
    com_ptr<ID3D11Texture2D> nv12[6];
    int at = 0;
    std::unique_ptr<Encoder> encoder;
    SIZE size = {};
    std::vector<uint8_t> sps, pps;
    bool told = false;
    std::atomic<UINT32> wantRate = kBitsPerSecond;
};

static std::mutex sessionsLock;
static std::map<int64_t, std::shared_ptr<Session>> sessions;
static std::shared_ptr<Session> numbered(int64_t n) {
    std::lock_guard l(sessionsLock);
    auto it = sessions.find(n);
    return it == sessions.end() ? nullptr : it->second;
}

// ---- C functions ------------------------------------------------------------------------------------------

static std::string utf8(const std::wstring &w) {
    int n = WideCharToMultiByte(CP_UTF8, 0, w.data(), (int)w.size(), nullptr, 0, nullptr, nullptr);
    std::string s(n, 0);
    WideCharToMultiByte(CP_UTF8, 0, w.data(), (int)w.size(), s.data(), n, nullptr, nullptr);
    for (auto &c : s) if (c == '\t' || c == '\n' || c == '\r') c = ' ';
    return s;
}

/// The program's name as Windows shows it, else its file's name.
static std::wstring programOf(HWND window) {
    DWORD pid = 0;
    GetWindowThreadProcessId(window, &pid);
    winrt::handle process(OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid));
    wchar_t path[MAX_PATH * 2];
    DWORD length = ARRAYSIZE(path);
    if (!process || !QueryFullProcessImageNameW(process.get(), 0, path, &length)) return L"";
    std::wstring file = path;
    file = file.substr(file.find_last_of(L'\\') + 1);
    if (file == L"ApplicationFrameHost.exe") return L""; // a Store app: its title is its name
    std::vector<BYTE> info(GetFileVersionInfoSizeW(path, nullptr));
    struct { WORD language, page; } *t = nullptr;
    UINT n = 0;
    if (!info.empty() && GetFileVersionInfoW(path, 0, (DWORD)info.size(), info.data()) &&
        VerQueryValueW(info.data(), L"\\VarFileInfo\\Translation", (void **)&t, &n) && n >= sizeof(*t)) {
        wchar_t key[64];
        swprintf_s(key, L"\\StringFileInfo\\%04x%04x\\FileDescription", t->language, t->page);
        wchar_t *name = nullptr;
        if (VerQueryValueW(info.data(), key, (void **)&name, &n) && n > 1 && *name) return name;
    }
    return file.substr(0, file.find_last_of(L'.'));
}

KS_API int32_t ks_live_permitted() { return wgc::GraphicsCaptureSession::IsSupported(); } // Windows asks nothing
KS_API void ks_live_ask_permission() {}
KS_API int32_t ks_live_can_add_screen() { return 0; } // needs a display driver; Windows' own wireless display is used

KS_API int32_t ks_live_displays(int64_t *out, int32_t room) {
    struct List { int64_t *out; int32_t room, count; } list = { out, room, 0 };
    EnumDisplayMonitors(nullptr, nullptr, [](HMONITOR m, HDC, LPRECT, LPARAM p) -> BOOL {
        auto &l = *(List *)p;
        if (l.count < l.room) l.out[l.count++] = (int64_t)(intptr_t)m;
        return TRUE;
    }, (LPARAM)&list);
    auto main = (int64_t)(intptr_t)MonitorFromPoint({ 0, 0 }, MONITOR_DEFAULTTOPRIMARY);
    for (int i = 1; i < list.count; i++) if (out[i] == main) std::swap(out[0], out[i]);
    return list.count;
}

KS_API int32_t ks_live_display_size(int64_t display, double *out) {
    KsRealPixels real;
    RECT r = KsDisplay(display);
    out[0] = r.right - r.left;
    out[1] = r.bottom - r.top;
    return !IsRectEmpty(&r);
}

KS_API char *ks_live_windows() {
    std::string text;
    EnumWindows([](HWND w, LPARAM p) -> BOOL { // those in front first
        DWORD pid = 0, cloaked = 0;
        GetWindowThreadProcessId(w, &pid);
        DwmGetWindowAttribute(w, DWMWA_CLOAKED, &cloaked, sizeof(cloaked));
        LONG_PTR style = GetWindowLongPtrW(w, GWL_EXSTYLE);
        if (pid == GetCurrentProcessId() || cloaked || !IsWindowVisible(w) || IsIconic(w) || (style & WS_EX_TOOLWINDOW) ||
            (GetWindow(w, GW_OWNER) && !(style & WS_EX_APPWINDOW)) || w == GetShellWindow()) return TRUE;
        RECT r = KsWindowRect(w);
        if (r.right - r.left < 50 || r.bottom - r.top < 50) return TRUE;
        wchar_t title[512];
        std::wstring name(title, GetWindowTextW(w, title, ARRAYSIZE(title)));
        if (name.empty()) return TRUE;
        std::wstring program = programOf(w);
        *(std::string *)p += std::to_string((int64_t)(intptr_t)w) + "\t" + utf8(program.empty() ? name : program) + "\t" + (program.empty() ? "" : utf8(name)) + "\n";
        return TRUE;
    }, (LPARAM)&text);
    return _strdup(text.c_str());
}
KS_API void ks_live_free(char *text) { free(text); }

KS_API void ks_live_start(int64_t number, int32_t what, int64_t target, double x, double y, double width, double height,
                          KsFormatCallback format, KsFrameCallback frame, KsEndCallback end) {
    auto s = std::make_shared<Session>(number, (KsWhat)what, target, KsArea{ x, y, width, height }, format, frame, end);
    { std::lock_guard l(sessionsLock); sessions[number] = s; }
    if (what == KsWhatSecondScreen) s->finish(KsEndFailed);
    std::thread([s, number] {
        s->run();
        std::lock_guard l(sessionsLock);
        sessions.erase(number);
    }).detach();
}
KS_API void ks_live_keyframe(int64_t n) { if (auto s = numbered(n)) s->keyframe(); }
KS_API void ks_live_bitrate(int64_t n, int32_t bitsPerSecond) { if (auto s = numbered(n); s && bitsPerSecond > 0) s->bitrate((UINT32)bitsPerSecond); }
KS_API void ks_live_move(int64_t n, double x, double y, double width, double height) { if (auto s = numbered(n)) s->move({ x, y, width, height }); }
KS_API void ks_live_stop(int64_t n) { if (auto s = numbered(n)) s->finish(KsEndStopped); }
