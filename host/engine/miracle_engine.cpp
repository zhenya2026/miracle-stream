// 奇迹串流原生 GPU 零拷贝捕获 + 硬件编码引擎 (miracle-engine.dll)
// 管线：DXGI Desktop Duplication -> D3D11 VideoProcessor (GPU 零拷贝缩放/NV12/P010)
//       -> Media Foundation 硬件 MFT (H.264 / HEVC Main10 HDR10, 通吃 AMD/NVIDIA/Intel)
// 特性：全程显存零拷贝、0ms 动态 forceIDR、实时动态码率、自动恢复桌面切换。

#define NOMINMAX
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <d3d11.h>
#include <d3d11_1.h>
#include <dxgi1_2.h>
#include <dxgi1_5.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mftransform.h>
#include <mferror.h>
#include <codecapi.h>
#include <strmif.h>
#include <propvarutil.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <deque>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#ifndef MF_MT_VIDEO_PRIMARIES
// MinGW headers normally define these; guard just in case.
#endif

// 部分 MinGW 版本未定义 HEVC Profile 与 MF_LOW_LATENCY GUID
static const UINT32 kHevcProfileMain = 1;
static const UINT32 kHevcProfileMain10 = 2;
static const GUID kMF_LOW_LATENCY = {
    0x9c27891a, 0xed7a, 0x40e1, {0x88, 0xe8, 0xb2, 0x27, 0x27, 0xa0, 0x24, 0xee}
};

static const uint8_t kFlagKeyframe = 0x01;
static const uint8_t kFlagConfig   = 0x02;

struct EncodedFrame {
    std::vector<uint8_t> data;
    uint8_t flags = 0;
    uint32_t ts_ms = 0;
};

template <typename T>
static void SafeRelease(T*& p) {
    if (p) {
        p->Release();
        p = nullptr;
    }
}

struct Engine {
    int width = 1920;
    int height = 1080;
    int fps = 60;
    int bitrate_kbps = 14000;
    bool use_hevc = false;
    bool use_hdr = false;
    std::string encoder_name;

    // D3D11 & DXGI
    ID3D11Device* device = nullptr;
    ID3D11DeviceContext* ctx = nullptr;
    ID3D11VideoDevice* video_dev = nullptr;
    ID3D11VideoContext* video_ctx = nullptr;
    ID3D11VideoContext1* video_ctx1 = nullptr;
    ID3D11VideoProcessorEnumerator* vp_enum = nullptr;
    ID3D11VideoProcessor* vp = nullptr;
    ID3D11Texture2D* vp_out_tex = nullptr;
    ID3D11VideoProcessorOutputView* vp_out_view = nullptr;
    int vp_in_w = 0;
    int vp_in_h = 0;
    DXGI_FORMAT vp_in_fmt = DXGI_FORMAT_UNKNOWN;

    IDXGIOutput* dxgi_output = nullptr;
    IDXGIOutputDuplication* dupl = nullptr;
    ID3D11Texture2D* last_desktop = nullptr;
    ID3D11Texture2D* cursor_tex = nullptr;
    int desk_w = 0;
    int desk_h = 0;
    int desk_left = 0;
    int desk_top = 0;

    // Media Foundation
    bool mf_started = false;
    IMFDXGIDeviceManager* dxgi_mgr = nullptr;
    UINT reset_token = 0;
    IMFTransform* encoder = nullptr;
    IMFMediaEventGenerator* event_gen = nullptr;
    ICodecAPI* codec_api = nullptr;
    bool is_async = false;
    DWORD in_stream_id = 0;
    DWORD out_stream_id = 0;
    bool output_provides_samples = false;
    DWORD out_buf_size = 0;

    // 缓存最新参数集（VPS/SPS/PPS），确保每个 IDR 前都附带参数集
    std::vector<uint8_t> cached_config;

    // Control & output queue
    std::atomic<bool> stop_flag{false};
    std::atomic<bool> force_idr{true};
    std::atomic<int> pending_bitrate{0};
    std::thread worker;

    std::mutex q_mu;
    std::condition_variable q_cv;
    std::deque<EncodedFrame> queue;
    bool worker_exited = false;

    std::chrono::steady_clock::time_point start_time;
    LONGLONG sample_index = 0;
};

static bool ContainsConfigOrKey(const uint8_t* data, size_t len, bool is_hevc,
                                bool& is_key, bool& has_cfg) {
    is_key = false;
    has_cfg = false;
    size_t limit = len > 256 * 1024 ? 256 * 1024 : len;
    for (size_t i = 0; i + 4 < limit; ++i) {
        if (data[i] == 0 && data[i + 1] == 0) {
            size_t pos = 0;
            if (data[i + 2] == 1) pos = i + 3;
            else if (data[i + 2] == 0 && data[i + 3] == 1) pos = i + 4;
            if (pos > 0 && pos < len) {
                if (is_hevc) {
                    int nalu = (data[pos] >> 1) & 0x3F;
                    if (nalu == 19 || nalu == 20 || nalu == 21) is_key = true; // IDR_W_RADL / IDR_N_LP / CRA
                    if (nalu == 32 || nalu == 33 || nalu == 34) has_cfg = true; // VPS / SPS / PPS
                } else {
                    int nalu = data[pos] & 0x1F;
                    if (nalu == 5) is_key = true;
                    if (nalu == 7 || nalu == 8) has_cfg = true;
                }
                i = pos;
            }
        }
    }
    return is_key || has_cfg;
}

static bool InitD3DAndDupl(Engine* e, std::string& err) {
    D3D_FEATURE_LEVEL levels[] = {D3D_FEATURE_LEVEL_11_1, D3D_FEATURE_LEVEL_11_0};
    D3D_FEATURE_LEVEL got_level = D3D_FEATURE_LEVEL_11_0;
    UINT flags = D3D11_CREATE_DEVICE_VIDEO_SUPPORT | D3D11_CREATE_DEVICE_BGRA_SUPPORT;
    HRESULT hr = D3D11CreateDevice(
        nullptr, D3D_DRIVER_TYPE_HARDWARE, nullptr, flags,
        levels, 2, D3D11_SDK_VERSION,
        &e->device, &got_level, &e->ctx);
    if (FAILED(hr)) {
        char buf[128];
        std::snprintf(buf, sizeof(buf), "D3D11CreateDevice 失败: 0x%08X", (unsigned)hr);
        err = buf;
        return false;
    }

    ID3D10Multithread* mt = nullptr;
    if (SUCCEEDED(e->device->QueryInterface(__uuidof(ID3D10Multithread), (void**)&mt)) && mt) {
        mt->SetMultithreadProtected(TRUE);
        mt->Release();
    }

    hr = e->device->QueryInterface(__uuidof(ID3D11VideoDevice), (void**)&e->video_dev);
    if (FAILED(hr)) { err = "QueryInterface ID3D11VideoDevice 失败"; return false; }
    hr = e->ctx->QueryInterface(__uuidof(ID3D11VideoContext), (void**)&e->video_ctx);
    if (FAILED(hr)) { err = "QueryInterface ID3D11VideoContext 失败"; return false; }
    e->ctx->QueryInterface(__uuidof(ID3D11VideoContext1), (void**)&e->video_ctx1);

    IDXGIDevice* dxgi_dev = nullptr;
    IDXGIAdapter* adapter = nullptr;
    hr = e->device->QueryInterface(__uuidof(IDXGIDevice), (void**)&dxgi_dev);
    if (FAILED(hr)) { err = "QueryInterface IDXGIDevice 失败"; return false; }
    hr = dxgi_dev->GetAdapter(&adapter);
    dxgi_dev->Release();
    if (FAILED(hr) || !adapter) { err = "GetAdapter 失败"; return false; }

    hr = adapter->EnumOutputs(0, &e->dxgi_output);
    adapter->Release();
    if (FAILED(hr) || !e->dxgi_output) { err = "未找到主显示器输出"; return false; }

    DXGI_OUTPUT_DESC od = {};
    if (SUCCEEDED(e->dxgi_output->GetDesc(&od))) {
        e->desk_left = od.DesktopCoordinates.left;
        e->desk_top = od.DesktopCoordinates.top;
    }

    return true;
}

static bool ReopenDuplication(Engine* e) {
    SafeRelease(e->dupl);
    if (!e->dxgi_output) return false;

    // 优先 IDXGIOutput5::DuplicateOutput1（支持 HDR10/scRGB 桌面纹理）
    IDXGIOutput5* out5 = nullptr;
    if (SUCCEEDED(e->dxgi_output->QueryInterface(__uuidof(IDXGIOutput5), (void**)&out5)) && out5) {
        DXGI_FORMAT fmts_hdr[] = {
            DXGI_FORMAT_R16G16B16A16_FLOAT,
            DXGI_FORMAT_R10G10B10A2_UNORM,
            DXGI_FORMAT_B8G8R8A8_UNORM
        };
        DXGI_FORMAT fmts_sdr[] = {
            DXGI_FORMAT_B8G8R8A8_UNORM,
            DXGI_FORMAT_R10G10B10A2_UNORM
        };
        HRESULT hr = out5->DuplicateOutput1(
            e->device, 0,
            e->use_hdr ? 3 : 2,
            e->use_hdr ? fmts_hdr : fmts_sdr,
            &e->dupl);
        out5->Release();
        if (SUCCEEDED(hr) && e->dupl) return true;
    }

    IDXGIOutput1* out1 = nullptr;
    if (SUCCEEDED(e->dxgi_output->QueryInterface(__uuidof(IDXGIOutput1), (void**)&out1)) && out1) {
        HRESULT hr = out1->DuplicateOutput(e->device, &e->dupl);
        out1->Release();
        if (SUCCEEDED(hr) && e->dupl) return true;
    }
    return false;
}

static bool EnsureVideoProcessor(Engine* e, int in_w, int in_h, DXGI_FORMAT in_fmt) {
    if (e->vp && e->vp_in_w == in_w && e->vp_in_h == in_h && e->vp_in_fmt == in_fmt) {
        return true;
    }
    SafeRelease(e->vp_out_view);
    SafeRelease(e->vp_out_tex);
    SafeRelease(e->vp);
    SafeRelease(e->vp_enum);

    D3D11_VIDEO_PROCESSOR_CONTENT_DESC desc = {};
    desc.InputFrameFormat = D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE;
    desc.InputWidth = in_w;
    desc.InputHeight = in_h;
    desc.OutputWidth = e->width;
    desc.OutputHeight = e->height;
    desc.Usage = D3D11_VIDEO_USAGE_PLAYBACK_NORMAL;

    HRESULT hr = e->video_dev->CreateVideoProcessorEnumerator(&desc, &e->vp_enum);
    if (FAILED(hr)) return false;
    hr = e->video_dev->CreateVideoProcessor(e->vp_enum, 0, &e->vp);
    if (FAILED(hr)) return false;

    DXGI_FORMAT out_fmt = e->use_hdr ? DXGI_FORMAT_P010 : DXGI_FORMAT_NV12;
    D3D11_TEXTURE2D_DESC td = {};
    td.Width = e->width;
    td.Height = e->height;
    td.MipLevels = 1;
    td.ArraySize = 1;
    td.Format = out_fmt;
    td.SampleDesc.Count = 1;
    td.Usage = D3D11_USAGE_DEFAULT;
    td.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;

    hr = e->device->CreateTexture2D(&td, nullptr, &e->vp_out_tex);
    if (FAILED(hr)) return false;

    D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC ovd = {};
    ovd.ViewDimension = D3D11_VPOV_DIMENSION_TEXTURE2D;
    ovd.Texture2D.MipSlice = 0;
    hr = e->video_dev->CreateVideoProcessorOutputView(e->vp_out_tex, e->vp_enum, &ovd, &e->vp_out_view);
    if (FAILED(hr)) return false;

    // 等比缩放居中 + 黑边填充
    double scale = (double)e->width / in_w;
    double scale_h = (double)e->height / in_h;
    if (scale_h < scale) scale = scale_h;
    int cw = (int)(in_w * scale + 0.5);
    int ch = (int)(in_h * scale + 0.5);
    int px = (e->width - cw) / 2;
    int py = (e->height - ch) / 2;

    RECT src_rect = {0, 0, in_w, in_h};
    RECT dst_rect = {px, py, px + cw, py + ch};
    RECT tgt_rect = {0, 0, e->width, e->height};
    e->video_ctx->VideoProcessorSetStreamSourceRect(e->vp, 0, TRUE, &src_rect);
    e->video_ctx->VideoProcessorSetStreamDestRect(e->vp, 0, TRUE, &dst_rect);
    e->video_ctx->VideoProcessorSetOutputTargetRect(e->vp, TRUE, &tgt_rect);

    D3D11_VIDEO_COLOR bg = {};
    bg.RGBA.R = 0.0f; bg.RGBA.G = 0.0f; bg.RGBA.B = 0.0f; bg.RGBA.A = 1.0f;
    e->video_ctx->VideoProcessorSetOutputBackgroundColor(e->vp, FALSE, &bg);

    if (e->video_ctx1) {
        DXGI_COLOR_SPACE_TYPE in_cs = DXGI_COLOR_SPACE_RGB_FULL_G22_NONE_P709;
        if (in_fmt == DXGI_FORMAT_R16G16B16A16_FLOAT) {
            in_cs = DXGI_COLOR_SPACE_RGB_FULL_G10_NONE_P709;
        } else if (in_fmt == DXGI_FORMAT_R10G10B10A2_UNORM && e->use_hdr) {
            in_cs = DXGI_COLOR_SPACE_RGB_FULL_G2084_NONE_P2020;
        }
        DXGI_COLOR_SPACE_TYPE out_cs = e->use_hdr
            ? DXGI_COLOR_SPACE_YCBCR_STUDIO_G2084_LEFT_P2020
            : DXGI_COLOR_SPACE_YCBCR_STUDIO_G22_LEFT_P709;
        e->video_ctx1->VideoProcessorSetStreamColorSpace1(e->vp, 0, in_cs);
        e->video_ctx1->VideoProcessorSetOutputColorSpace1(e->vp, out_cs);
    }

    e->vp_in_w = in_w;
    e->vp_in_h = in_h;
    e->vp_in_fmt = in_fmt;
    return true;
}

static bool TryOpenMFEncoder(Engine* e, bool try_hevc, bool try_hdr, std::string& err) {
    MFT_REGISTER_TYPE_INFO out_info = {};
    out_info.guidMajorType = MFMediaType_Video;
    out_info.guidSubtype = try_hevc ? MFVideoFormat_HEVC : MFVideoFormat_H264;

    IMFActivate** activates = nullptr;
    UINT32 count = 0;
    HRESULT hr = MFTEnumEx(
        MFT_CATEGORY_VIDEO_ENCODER,
        MFT_ENUM_FLAG_HARDWARE | MFT_ENUM_FLAG_SORTANDFILTER,
        nullptr, &out_info, &activates, &count);
    if (FAILED(hr) || count == 0) {
        err = try_hevc ? "未找到硬件 HEVC 编码器" : "未找到硬件 H.264 编码器";
        return false;
    }

    bool opened = false;
    for (UINT32 i = 0; i < count && !opened; ++i) {
        WCHAR* friendly = nullptr;
        UINT32 flen = 0;
        std::string name = "MF_HW";
        if (SUCCEEDED(activates[i]->GetAllocatedString(MFT_FRIENDLY_NAME_Attribute, &friendly, &flen)) && friendly) {
            int n = WideCharToMultiByte(CP_UTF8, 0, friendly, -1, nullptr, 0, nullptr, nullptr);
            if (n > 1) {
                name.resize(n - 1);
                WideCharToMultiByte(CP_UTF8, 0, friendly, -1, &name[0], n, nullptr, nullptr);
            }
            CoTaskMemFree(friendly);
        }

        IMFTransform* mft = nullptr;
        hr = activates[i]->ActivateObject(__uuidof(IMFTransform), (void**)&mft);
        if (FAILED(hr) || !mft) continue;

        IMFAttributes* attrs = nullptr;
        bool async_mft = false;
        if (SUCCEEDED(mft->GetAttributes(&attrs)) && attrs) {
            UINT32 is_a = 0;
            if (SUCCEEDED(attrs->GetUINT32(MF_TRANSFORM_ASYNC, &is_a)) && is_a) {
                async_mft = true;
                attrs->SetUINT32(MF_TRANSFORM_ASYNC_UNLOCK, TRUE);
            }
            attrs->SetUINT32(kMF_LOW_LATENCY, TRUE);
            attrs->Release();
        }

        // 绑定 DXGI Device Manager 实现显存零拷贝输入
        mft->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER, (ULONG_PTR)e->dxgi_mgr);

        DWORD in_id = 0, out_id = 0;
        if (FAILED(mft->GetStreamIDs(1, &in_id, 1, &out_id))) {
            in_id = 0;
            out_id = 0;
        }

        // 配置输出 MediaType (H.264 / HEVC Main10)
        IMFMediaType* out_type = nullptr;
        MFCreateMediaType(&out_type);
        out_type->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
        out_type->SetGUID(MF_MT_SUBTYPE, try_hevc ? MFVideoFormat_HEVC : MFVideoFormat_H264);
        out_type->SetUINT32(MF_MT_AVG_BITRATE, e->bitrate_kbps * 1000);
        out_type->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
        MFSetAttributeSize(out_type, MF_MT_FRAME_SIZE, e->width, e->height);
        MFSetAttributeRatio(out_type, MF_MT_FRAME_RATE, e->fps, 1);
        MFSetAttributeRatio(out_type, MF_MT_PIXEL_ASPECT_RATIO, 1, 1);
        if (try_hevc) {
            out_type->SetUINT32(MF_MT_MPEG2_PROFILE, try_hdr ? kHevcProfileMain10 : kHevcProfileMain);
            if (try_hdr) {
                out_type->SetUINT32(MF_MT_VIDEO_PRIMARIES, MFVideoPrimaries_BT2020);
                out_type->SetUINT32(MF_MT_TRANSFER_FUNCTION, MFVideoTransFunc_2084);
                out_type->SetUINT32(MF_MT_YUV_MATRIX, MFVideoTransferMatrix_BT2020_10);
                out_type->SetUINT32(MF_MT_VIDEO_NOMINAL_RANGE, MFNominalRange_16_235);
            }
        } else {
            out_type->SetUINT32(MF_MT_MPEG2_PROFILE, eAVEncH264VProfile_High);
        }

        hr = mft->SetOutputType(out_id, out_type, 0);
        out_type->Release();
        if (FAILED(hr)) {
            mft->Release();
            continue;
        }

        // 配置输入 MediaType (NV12 或 P010)
        IMFMediaType* in_type = nullptr;
        MFCreateMediaType(&in_type);
        in_type->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
        in_type->SetGUID(MF_MT_SUBTYPE, try_hdr ? MFVideoFormat_P010 : MFVideoFormat_NV12);
        in_type->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
        MFSetAttributeSize(in_type, MF_MT_FRAME_SIZE, e->width, e->height);
        MFSetAttributeRatio(in_type, MF_MT_FRAME_RATE, e->fps, 1);
        MFSetAttributeRatio(in_type, MF_MT_PIXEL_ASPECT_RATIO, 1, 1);
        if (try_hdr) {
            in_type->SetUINT32(MF_MT_VIDEO_PRIMARIES, MFVideoPrimaries_BT2020);
            in_type->SetUINT32(MF_MT_TRANSFER_FUNCTION, MFVideoTransFunc_2084);
            in_type->SetUINT32(MF_MT_YUV_MATRIX, MFVideoTransferMatrix_BT2020_10);
            in_type->SetUINT32(MF_MT_VIDEO_NOMINAL_RANGE, MFNominalRange_16_235);
        }

        hr = mft->SetInputType(in_id, in_type, 0);
        in_type->Release();
        if (FAILED(hr)) {
            mft->Release();
            continue;
        }

        // 必须在 SetOutputType/SetInputType 之后再设置 ICodecAPI！
        // AMD AMF MFT 在 SetOutputType/SetInputType 时会把之前设置的 LowLatency/0-B帧/GOP 重置为默认值。
        ICodecAPI* capi = nullptr;
        if (SUCCEEDED(mft->QueryInterface(IID_ICodecAPI, (void**)&capi)) && capi) {
            VARIANT v;
            VariantInit(&v);
            v.vt = VT_BOOL; v.boolVal = VARIANT_TRUE;
            capi->SetValue(&CODECAPI_AVLowLatencyMode, &v);

            v.vt = VT_UI4; v.ulVal = eAVEncCommonRateControlMode_CBR;
            capi->SetValue(&CODECAPI_AVEncCommonRateControlMode, &v);

            v.vt = VT_UI4; v.ulVal = (ULONG)(e->bitrate_kbps * 1000);
            capi->SetValue(&CODECAPI_AVEncCommonMeanBitRate, &v);

            v.vt = VT_UI4; v.ulVal = (ULONG)(e->bitrate_kbps * 1250);
            capi->SetValue(&CODECAPI_AVEncCommonMaxBitRate, &v);

            v.vt = VT_UI4; v.ulVal = (ULONG)(e->fps >= 30 ? e->fps / 2 : 15);
            capi->SetValue(&CODECAPI_AVEncMPVGOPSize, &v);

            v.vt = VT_UI4; v.ulVal = 0;
            capi->SetValue(&CODECAPI_AVEncMPVDefaultBPictureCount, &v);
        }

        MFT_OUTPUT_STREAM_INFO osi = {};
        if (SUCCEEDED(mft->GetOutputStreamInfo(out_id, &osi))) {
            e->output_provides_samples =
                (osi.dwFlags & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES)) != 0;
            e->out_buf_size = osi.cbSize > 0 ? osi.cbSize : (DWORD)(e->width * e->height * 2);
        }

        if (async_mft) {
            hr = mft->QueryInterface(__uuidof(IMFMediaEventGenerator), (void**)&e->event_gen);
            if (FAILED(hr) || !e->event_gen) {
                SafeRelease(capi);
                mft->Release();
                continue;
            }
        }

        mft->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
        mft->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);

        e->encoder = mft;
        e->codec_api = capi;
        e->is_async = async_mft;
        e->in_stream_id = in_id;
        e->out_stream_id = out_id;
        e->use_hevc = try_hevc;
        e->use_hdr = try_hdr;
        e->encoder_name = name;
        opened = true;
    }

    for (UINT32 i = 0; i < count; ++i) activates[i]->Release();
    CoTaskMemFree(activates);

    if (!opened) {
        err = "硬件编码器初始化失败";
    }
    return opened;
}

static void DrawRealCursorOnSurface(ID3D11Texture2D* tex, int desk_left, int desk_top, int desk_w, int desk_h) {
    if (!tex) return;
    CURSORINFO ci = {};
    ci.cbSize = sizeof(ci);
    if (!GetCursorInfo(&ci) || (ci.flags & CURSOR_SHOWING) == 0 || !ci.hCursor) {
        return;
    }
    int cx = ci.ptScreenPos.x - desk_left;
    int cy = ci.ptScreenPos.y - desk_top;
    if (cx < -64 || cy < -64 || cx > desk_w + 64 || cy > desk_h + 64) {
        return;
    }
    ICONINFO ii = {};
    int hot_x = 0, hot_y = 0;
    if (GetIconInfo(ci.hCursor, &ii)) {
        hot_x = (int)ii.xHotspot;
        hot_y = (int)ii.yHotspot;
        if (ii.hbmMask) DeleteObject(ii.hbmMask);
        if (ii.hbmColor) DeleteObject(ii.hbmColor);
    }
    IDXGISurface1* surf1 = nullptr;
    if (SUCCEEDED(tex->QueryInterface(__uuidof(IDXGISurface1), (void**)&surf1)) && surf1) {
        HDC hdc = nullptr;
        if (SUCCEEDED(surf1->GetDC(FALSE, &hdc)) && hdc) {
            DrawIconEx(hdc, cx - hot_x, cy - hot_y, ci.hCursor, 0, 0, 0, nullptr, DI_NORMAL);
            surf1->ReleaseDC(nullptr);
        }
        surf1->Release();
    }
}

static bool CaptureAndConvertToVPOut(Engine* e) {
    if (!e->dupl && !ReopenDuplication(e)) {
        return false;
    }

    DXGI_OUTDUPL_FRAME_INFO fi = {};
    IDXGIResource* res = nullptr;
    HRESULT hr = e->dupl->AcquireNextFrame(8, &fi, &res);
    bool got_new_frame = false;
    ID3D11Texture2D* frame_tex = nullptr;
    if (hr == DXGI_ERROR_WAIT_TIMEOUT) {
        // 画面静止时复用 last_desktop，但仍需重画最新鼠标位置
        if (!e->last_desktop) return false;
    } else if (hr == DXGI_ERROR_ACCESS_LOST || hr == DXGI_ERROR_INVALID_CALL) {
        SafeRelease(e->dupl);
        if (!e->last_desktop) return false;
    } else if (SUCCEEDED(hr) && res) {
        if (SUCCEEDED(res->QueryInterface(__uuidof(ID3D11Texture2D), (void**)&frame_tex)) && frame_tex) {
            got_new_frame = true;
        }
        res->Release();
    } else {
        return false;
    }

    if (got_new_frame) {
        D3D11_TEXTURE2D_DESC td = {};
        frame_tex->GetDesc(&td);
        if (!e->last_desktop || e->desk_w != (int)td.Width || e->desk_h != (int)td.Height) {
            SafeRelease(e->last_desktop);
            D3D11_TEXTURE2D_DESC copy_desc = td;
            copy_desc.MiscFlags = 0;
            copy_desc.BindFlags = D3D11_BIND_SHADER_RESOURCE;
            copy_desc.Usage = D3D11_USAGE_DEFAULT;
            if (SUCCEEDED(e->device->CreateTexture2D(&copy_desc, nullptr, &e->last_desktop))) {
                e->desk_w = (int)td.Width;
                e->desk_h = (int)td.Height;
            }
        }
        if (e->last_desktop) {
            e->ctx->CopyResource(e->last_desktop, frame_tex);
        }
        frame_tex->Release();
        e->dupl->ReleaseFrame();
    }

    if (!e->last_desktop) return false;

    D3D11_TEXTURE2D_DESC desk_desc = {};
    e->last_desktop->GetDesc(&desk_desc);

    // 复用临时合成纹理：在 BGRA8 纹理上通过 GDI 原地绘制 Windows 真实鼠标光标
    ID3D11Texture2D* src_for_vp = e->last_desktop;
    if (desk_desc.Format == DXGI_FORMAT_B8G8R8A8_UNORM) {
        if (!e->cursor_tex) {
            D3D11_TEXTURE2D_DESC cd = desk_desc;
            cd.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;
            cd.MiscFlags = D3D11_RESOURCE_MISC_GDI_COMPATIBLE;
            e->device->CreateTexture2D(&cd, nullptr, &e->cursor_tex);
        } else {
            D3D11_TEXTURE2D_DESC cur_cd = {};
            e->cursor_tex->GetDesc(&cur_cd);
            if (cur_cd.Width != desk_desc.Width || cur_cd.Height != desk_desc.Height) {
                SafeRelease(e->cursor_tex);
                D3D11_TEXTURE2D_DESC cd = desk_desc;
                cd.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;
                cd.MiscFlags = D3D11_RESOURCE_MISC_GDI_COMPATIBLE;
                e->device->CreateTexture2D(&cd, nullptr, &e->cursor_tex);
            }
        }
        if (e->cursor_tex) {
            e->ctx->CopyResource(e->cursor_tex, e->last_desktop);
            DrawRealCursorOnSurface(e->cursor_tex, e->desk_left, e->desk_top, (int)desk_desc.Width, (int)desk_desc.Height);
            src_for_vp = e->cursor_tex;
        }
    }

    bool ok = false;
    if (EnsureVideoProcessor(e, (int)desk_desc.Width, (int)desk_desc.Height, desk_desc.Format)) {
        D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC ivd = {};
        ivd.ViewDimension = D3D11_VPIV_DIMENSION_TEXTURE2D;
        ivd.Texture2D.MipSlice = 0;
        ID3D11VideoProcessorInputView* iv = nullptr;
        if (SUCCEEDED(e->video_dev->CreateVideoProcessorInputView(src_for_vp, e->vp_enum, &ivd, &iv)) && iv) {
            D3D11_VIDEO_PROCESSOR_STREAM stream = {};
            stream.Enable = TRUE;
            stream.pInputSurface = iv;
            if (SUCCEEDED(e->video_ctx->VideoProcessorBlt(e->vp, e->vp_out_view, 0, 1, &stream))) {
                ok = true;
            }
            iv->Release();
        }
    }
    return ok;
}

static bool ApplyDynamicControls(Engine* e) {
    if (!e->codec_api) return false;
    bool want_key = e->force_idr.exchange(false);
    // 兜底周期关键帧：每 1 秒自动触发一次 IDR，防止个别驱动忽略 GOP 设置导致长时间无关键帧
    if (!want_key && e->fps > 0 && e->sample_index > 0 && (e->sample_index % e->fps) == 0) {
        want_key = true;
    }
    if (want_key) {
        VARIANT v;
        VariantInit(&v);
        v.vt = VT_UI4;
        v.ulVal = 1;
        e->codec_api->SetValue(&CODECAPI_AVEncVideoForceKeyFrame, &v);
    }
    int new_br = e->pending_bitrate.exchange(0);
    if (new_br > 0) {
        e->bitrate_kbps = new_br;
        VARIANT v;
        VariantInit(&v);
        v.vt = VT_UI4;
        v.ulVal = (ULONG)(new_br * 1000);
        e->codec_api->SetValue(&CODECAPI_AVEncCommonMeanBitRate, &v);
        v.ulVal = (ULONG)(new_br * 1250);
        e->codec_api->SetValue(&CODECAPI_AVEncCommonMaxBitRate, &v);
    }
    return want_key;
}

static bool FeedSample(Engine* e) {
    if (!e->vp_out_tex) return false;
    bool forced_key = ApplyDynamicControls(e);

    // 拷贝一份独立显存纹理给 MFT，防止编码器异步读取时被下一帧覆盖
    D3D11_TEXTURE2D_DESC td = {};
    e->vp_out_tex->GetDesc(&td);
    ID3D11Texture2D* enc_tex = nullptr;
    if (FAILED(e->device->CreateTexture2D(&td, nullptr, &enc_tex)) || !enc_tex) {
        return false;
    }
    e->ctx->CopyResource(enc_tex, e->vp_out_tex);

    IMFMediaBuffer* buf = nullptr;
    HRESULT hr = MFCreateDXGISurfaceBuffer(__uuidof(ID3D11Texture2D), enc_tex, 0, FALSE, &buf);
    enc_tex->Release();
    if (FAILED(hr) || !buf) return false;

    IMF2DBuffer* buf2d = nullptr;
    if (SUCCEEDED(buf->QueryInterface(__uuidof(IMF2DBuffer), (void**)&buf2d)) && buf2d) {
        DWORD len2d = 0;
        if (SUCCEEDED(buf2d->GetContiguousLength(&len2d))) {
            buf->SetCurrentLength(len2d);
        }
        buf2d->Release();
    }

    IMFSample* sample = nullptr;
    hr = MFCreateSample(&sample);
    if (FAILED(hr) || !sample) {
        buf->Release();
        return false;
    }
    sample->AddBuffer(buf);
    buf->Release();
    if (forced_key) {
        sample->SetUINT32(MFSampleExtension_CleanPoint, 1);
    }

    LONGLONG dur = 10000000LL / (e->fps > 0 ? e->fps : 60);
    sample->SetSampleTime(e->sample_index * dur);
    sample->SetSampleDuration(dur);
    e->sample_index++;

    hr = e->encoder->ProcessInput(e->in_stream_id, sample, 0);
    sample->Release();
    return SUCCEEDED(hr);
}

static void DrainOutput(Engine* e) {
    MFT_OUTPUT_DATA_BUFFER odb = {};
    odb.dwStreamID = e->out_stream_id;
    IMFSample* alloc_sample = nullptr;
    if (!e->output_provides_samples) {
        IMFMediaBuffer* mb = nullptr;
        if (SUCCEEDED(MFCreateSample(&alloc_sample)) &&
            SUCCEEDED(MFCreateMemoryBuffer(e->out_buf_size, &mb))) {
            alloc_sample->AddBuffer(mb);
            mb->Release();
            odb.pSample = alloc_sample;
        }
    }

    DWORD status = 0;
    HRESULT hr = e->encoder->ProcessOutput(0, 1, &odb, &status);
    if (SUCCEEDED(hr) && odb.pSample) {
        IMFMediaBuffer* contiguous = nullptr;
        if (SUCCEEDED(odb.pSample->ConvertToContiguousBuffer(&contiguous)) && contiguous) {
            BYTE* ptr = nullptr;
            DWORD cur_len = 0;
            if (SUCCEEDED(contiguous->Lock(&ptr, nullptr, &cur_len)) && ptr && cur_len > 0) {
                EncodedFrame ef;
                UINT32 clean = 0;
                bool is_key = false, has_cfg = false;
                ContainsConfigOrKey(ptr, cur_len, e->use_hevc, is_key, has_cfg);
                if (SUCCEEDED(odb.pSample->GetUINT32(MFSampleExtension_CleanPoint, &clean)) && clean) {
                    is_key = true;
                }
                // 提取并缓存 VPS/SPS/PPS 参数集，确保每个 IDR 帧前都附带参数集
                if (has_cfg) {
                    std::vector<uint8_t> cfg;
                    size_t i = 0;
                    while (i + 4 < cur_len) {
                        size_t sc = 0;
                        if (ptr[i] == 0 && ptr[i + 1] == 0 && ptr[i + 2] == 1) sc = 3;
                        else if (ptr[i] == 0 && ptr[i + 1] == 0 && ptr[i + 2] == 0 && ptr[i + 3] == 1) sc = 4;
                        if (sc == 0) { ++i; continue; }
                        size_t nal_start = i + sc;
                        size_t next = nal_start;
                        while (next + 3 < cur_len) {
                            if (ptr[next] == 0 && ptr[next + 1] == 0 &&
                                (ptr[next + 2] == 1 || (ptr[next + 2] == 0 && ptr[next + 3] == 1))) break;
                            ++next;
                        }
                        if (next + 3 >= cur_len) next = cur_len;
                        bool is_cfg_nal = false;
                        if (nal_start < next) {
                            if (e->use_hevc) {
                                int nt = (ptr[nal_start] >> 1) & 0x3F;
                                is_cfg_nal = (nt == 32 || nt == 33 || nt == 34);
                            } else {
                                int nt = ptr[nal_start] & 0x1F;
                                is_cfg_nal = (nt == 7 || nt == 8);
                            }
                        }
                        if (is_cfg_nal) {
                            static const uint8_t start4[4] = {0, 0, 0, 1};
                            cfg.insert(cfg.end(), start4, start4 + 4);
                            cfg.insert(cfg.end(), ptr + nal_start, ptr + next);
                        }
                        i = next;
                    }
                    if (!cfg.empty()) e->cached_config = std::move(cfg);
                }
                if (is_key && !has_cfg && !e->cached_config.empty()) {
                    ef.data.reserve(e->cached_config.size() + cur_len);
                    ef.data.insert(ef.data.end(), e->cached_config.begin(), e->cached_config.end());
                    ef.data.insert(ef.data.end(), ptr, ptr + cur_len);
                    has_cfg = true;
                } else {
                    ef.data.assign(ptr, ptr + cur_len);
                }
                if (is_key) ef.flags |= kFlagKeyframe;
                if (has_cfg) ef.flags |= kFlagConfig;
                auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
                    std::chrono::steady_clock::now() - e->start_time).count();
                ef.ts_ms = (uint32_t)elapsed;

                {
                    std::lock_guard<std::mutex> lk(e->q_mu);
                    // 绝不能在编码器之后随便丢参考 P 帧（丢了就会导致后续所有 P 帧花屏拖影！）。
                    // 仅在极端积压（>= 16 帧）时清空队列并立即强制下一帧出 IDR 清屏。
                    if (e->queue.size() >= 16) {
                        e->queue.clear();
                        e->force_idr.store(true);
                    }
                    e->queue.push_back(std::move(ef));
                }
                e->q_cv.notify_one();
                contiguous->Unlock();
            }
            contiguous->Release();
        }
    }
    if (odb.pEvents) odb.pEvents->Release();
    if (odb.pSample && odb.pSample != alloc_sample) odb.pSample->Release();
    SafeRelease(alloc_sample);
}

static void WorkerLoop(Engine* e) {
    CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    e->start_time = std::chrono::steady_clock::now();
    const auto frame_interval = std::chrono::microseconds(1000000 / (e->fps > 0 ? e->fps : 60));
    auto next_tick = std::chrono::steady_clock::now();

    if (e->is_async && e->event_gen) {
        while (!e->stop_flag.load()) {
            IMFMediaEvent* ev = nullptr;
            HRESULT hr = e->event_gen->GetEvent(0, &ev);
            if (FAILED(hr) || !ev) break;
            MediaEventType met = MEUnknown;
            ev->GetType(&met);
            ev->Release();

            if (met == METransformNeedInput) {
                auto now = std::chrono::steady_clock::now();
                if (now < next_tick) {
                    std::this_thread::sleep_until(next_tick);
                }
                next_tick = std::chrono::steady_clock::now() + frame_interval;
                while (!e->stop_flag.load() && !CaptureAndConvertToVPOut(e)) {
                    std::this_thread::sleep_for(std::chrono::milliseconds(5));
                }
                if (!e->stop_flag.load()) FeedSample(e);
            } else if (met == METransformHaveOutput) {
                DrainOutput(e);
            } else if (met == MEError) {
                break;
            }
        }
    } else {
        while (!e->stop_flag.load()) {
            auto now = std::chrono::steady_clock::now();
            if (now < next_tick) std::this_thread::sleep_until(next_tick);
            next_tick = std::chrono::steady_clock::now() + frame_interval;

            if (CaptureAndConvertToVPOut(e) && FeedSample(e)) {
                DrainOutput(e);
            }
        }
    }

    {
        std::lock_guard<std::mutex> lk(e->q_mu);
        e->worker_exited = true;
    }
    e->q_cv.notify_all();
    CoUninitialize();
}

static void DestroyEngine(Engine* e) {
    if (!e) return;
    e->stop_flag.store(true);
    if (e->encoder) {
        e->encoder->ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
        e->encoder->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
    }
    if (e->worker.joinable()) e->worker.join();

    SafeRelease(e->event_gen);
    SafeRelease(e->codec_api);
    SafeRelease(e->encoder);
    SafeRelease(e->dxgi_mgr);
    SafeRelease(e->dupl);
    SafeRelease(e->dxgi_output);
    SafeRelease(e->cursor_tex);
    SafeRelease(e->last_desktop);
    SafeRelease(e->vp_out_view);
    SafeRelease(e->vp_out_tex);
    SafeRelease(e->vp);
    SafeRelease(e->vp_enum);
    SafeRelease(e->video_ctx1);
    SafeRelease(e->video_ctx);
    SafeRelease(e->video_dev);
    SafeRelease(e->ctx);
    SafeRelease(e->device);
    if (e->mf_started) MFShutdown();
    delete e;
}

extern "C" {

__declspec(dllexport) void* engine_open(
    int width, int height, int fps, int bitrate_kbps,
    int want_hevc, int want_hdr,
    char* err_buf, int err_len,
    char* info_buf, int info_len) {

    auto set_str = [](char* dst, int max_n, const std::string& s) {
        if (!dst || max_n <= 0) return;
        std::snprintf(dst, (size_t)max_n, "%s", s.c_str());
    };

    CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    Engine* e = new Engine();
    e->width = width > 0 ? (width & ~1) : 1920;
    e->height = height > 0 ? (height & ~1) : 1080;
    e->fps = fps > 0 ? fps : 60;
    e->bitrate_kbps = bitrate_kbps > 0 ? bitrate_kbps : 14000;
    e->use_hdr = (want_hevc != 0 && want_hdr != 0);

    if (FAILED(MFStartup(MF_VERSION, MFSTARTUP_LITE))) {
        set_str(err_buf, err_len, "MFStartup 失败");
        DestroyEngine(e);
        return nullptr;
    }
    e->mf_started = true;

    std::string err;
    if (!InitD3DAndDupl(e, err)) {
        set_str(err_buf, err_len, err);
        DestroyEngine(e);
        return nullptr;
    }

    if (FAILED(MFCreateDXGIDeviceManager(&e->reset_token, &e->dxgi_mgr)) ||
        FAILED(e->dxgi_mgr->ResetDevice(e->device, e->reset_token))) {
        set_str(err_buf, err_len, "MFCreateDXGIDeviceManager 失败");
        DestroyEngine(e);
        return nullptr;
    }

    // 编码器优先级：请求 HEVC+HDR -> HEVC SDR -> H.264 SDR 自动优雅降级
    bool ok = false;
    if (want_hevc && want_hdr) {
        ok = TryOpenMFEncoder(e, true, true, err);
    }
    if (!ok && want_hevc) {
        ok = TryOpenMFEncoder(e, true, false, err);
    }
    if (!ok) {
        ok = TryOpenMFEncoder(e, false, false, err);
    }
    if (!ok) {
        set_str(err_buf, err_len, err);
        DestroyEngine(e);
        return nullptr;
    }

    if (!ReopenDuplication(e)) {
        set_str(err_buf, err_len, "DXGI Desktop Duplication 初始化失败");
        DestroyEngine(e);
        return nullptr;
    }

    char info[256];
    std::snprintf(info, sizeof(info), "codec=%s;hdr=%d;encoder=%s",
                  e->use_hevc ? "hevc" : "h264",
                  e->use_hdr ? 1 : 0,
                  e->encoder_name.c_str());
    set_str(info_buf, info_len, info);

    e->worker = std::thread(WorkerLoop, e);
    return e;
}

__declspec(dllexport) int engine_read_frame(
    void* handle, uint8_t* out_buf, int max_len,
    uint8_t* out_flags, uint32_t* out_ts_ms, int timeout_ms) {

    Engine* e = static_cast<Engine*>(handle);
    if (!e || !out_buf || max_len <= 0) return -1;

    std::unique_lock<std::mutex> lk(e->q_mu);
    if (e->queue.empty() && !e->worker_exited) {
        e->q_cv.wait_for(lk, std::chrono::milliseconds(timeout_ms > 0 ? timeout_ms : 50));
    }
    if (e->queue.empty()) {
        return e->worker_exited ? -1 : 0;
    }
    EncodedFrame ef = std::move(e->queue.front());
    e->queue.pop_front();
    lk.unlock();

    if ((int)ef.data.size() > max_len) return 0;
    std::memcpy(out_buf, ef.data.data(), ef.data.size());
    if (out_flags) *out_flags = ef.flags;
    if (out_ts_ms) *out_ts_ms = ef.ts_ms;
    return (int)ef.data.size();
}

__declspec(dllexport) void engine_force_idr(void* handle) {
    Engine* e = static_cast<Engine*>(handle);
    if (e) e->force_idr.store(true);
}

__declspec(dllexport) void engine_set_bitrate(void* handle, int bitrate_kbps) {
    Engine* e = static_cast<Engine*>(handle);
    if (e && bitrate_kbps > 0) e->pending_bitrate.store(bitrate_kbps);
}

__declspec(dllexport) void engine_close(void* handle) {
    DestroyEngine(static_cast<Engine*>(handle));
}

} // extern "C"
