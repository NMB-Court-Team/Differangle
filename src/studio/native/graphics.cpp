#define NOMINMAX
#include <windows.h>
#include <d3d11.h>
#include <gdiplus.h>
#include <windows.graphics.capture.interop.h>
#include <windows.graphics.directx.direct3d11.interop.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Foundation.Metadata.h>
#include <winrt/Windows.Security.Authorization.AppCapabilityAccess.h>
#include <winrt/Windows.Graphics.Capture.h>
#include <winrt/Windows.Graphics.DirectX.Direct3D11.h>
#include <algorithm>
#include <chrono>
#include <cstdio>
#include <string_view>
#include <vector>

using namespace winrt;
using namespace winrt::Windows::Graphics;
using namespace winrt::Windows::Graphics::Capture;

static void capture(HANDLE parent, GraphicsCaptureItem const& item, int width, int height, int fps, const char*& stage) {
    stage = "device setup";
    com_ptr<ID3D11Device> device;
    com_ptr<ID3D11DeviceContext> context;
    check_hresult(D3D11CreateDevice(nullptr, D3D_DRIVER_TYPE_HARDWARE, nullptr,
        D3D11_CREATE_DEVICE_BGRA_SUPPORT, nullptr, 0, D3D11_SDK_VERSION, device.put(), nullptr, context.put()));
    com_ptr<::IInspectable> inspectable;
    check_hresult(CreateDirect3D11DeviceFromDXGIDevice(device.as<IDXGIDevice>().get(), inspectable.put()));
    auto graphics = inspectable.as<winrt::Windows::Graphics::DirectX::Direct3D11::IDirect3DDevice>();
    auto size = item.Size();
    const auto format = winrt::Windows::Graphics::DirectX::DirectXPixelFormat::B8G8R8A8UIntNormalized;
    stage = "frame pool setup";
    auto pool = Direct3D11CaptureFramePool::CreateFreeThreaded(graphics, format, 2, size);
    auto session = pool.CreateCaptureSession(item);
    com_ptr<ID3D11Texture2D> staging;
    std::vector<BYTE> output(width * height * 4);
    Gdiplus::Bitmap image(width, height, width * 4, PixelFormat32bppRGB, output.data());
    Gdiplus::Graphics canvas(&image);
    canvas.SetInterpolationMode(Gdiplus::InterpolationModeBilinear);
    stage = "session start";
    session.StartCapture();
    stage = "frame capture";
    using namespace std::chrono;
    const auto period = nanoseconds(1000000000 / fps);
    auto deadline = steady_clock::now();
    for (;;) {
        const auto wait = std::max(milliseconds::zero(), ceil<milliseconds>(deadline - steady_clock::now()));
        if (WaitForSingleObject(parent, DWORD(wait.count())) != WAIT_TIMEOUT) break;
        deadline = std::max(deadline + period, steady_clock::now());
        auto frame = pool.TryGetNextFrame();
        if (!frame) continue;
        auto next = frame.ContentSize();
        if (next.Width <= 0 || next.Height <= 0) continue;
        if (next.Width != size.Width || next.Height != size.Height) {
            frame.Close();
            size = next;
            pool.Recreate(graphics, format, 2, size);
            staging = nullptr;
            continue;
        }
        auto access = frame.Surface().as<::Windows::Graphics::DirectX::Direct3D11::IDirect3DDxgiInterfaceAccess>();
        com_ptr<ID3D11Texture2D> texture;
        check_hresult(access->GetInterface(__uuidof(ID3D11Texture2D), texture.put_void()));
        if (!staging) {
            D3D11_TEXTURE2D_DESC desc;
            texture->GetDesc(&desc);
            desc.Usage = D3D11_USAGE_STAGING;
            desc.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
            desc.BindFlags = desc.MiscFlags = 0;
            check_hresult(device->CreateTexture2D(&desc, nullptr, staging.put()));
        }
        context->CopyResource(staging.get(), texture.get());
        frame.Close();
        D3D11_MAPPED_SUBRESOURCE data;
        check_hresult(context->Map(staging.get(), 0, D3D11_MAP_READ, 0, &data));
        const double scale = std::min(double(width) / size.Width, double(height) / size.Height);
        int w = std::max(1, int(size.Width * scale)), h = std::max(1, int(size.Height * scale));
        canvas.Clear(Gdiplus::Color(0xff000000u));
        {
            Gdiplus::Bitmap source(size.Width, size.Height, int(data.RowPitch), PixelFormat32bppRGB, static_cast<BYTE*>(data.pData));
            if (canvas.DrawImage(&source, (width - w) / 2, (height - h) / 2, w, h) != Gdiplus::Ok) throw hresult_error(E_FAIL);
            canvas.Flush(Gdiplus::FlushIntentionSync);
        }
        context->Unmap(staging.get(), 0);
        DWORD written;
        if (!WriteFile(GetStdHandle(STD_OUTPUT_HANDLE), output.data(), DWORD(output.size()), &written, nullptr)
            || written != output.size()) break;
    }
    session.Close();
    pool.Close();
}

int captureGraphics(wchar_t** argv) {
    const DWORD parentId = wcstoul(argv[1], nullptr, 10);
    const auto handle = wcstoull(argv[2], nullptr, 10);
    const std::wstring_view mode(argv[3]);
    const DWORD pid = wcstoul(argv[4], nullptr, 10);
    const int width = _wtoi(argv[5]), height = _wtoi(argv[6]), fps = _wtoi(argv[7]);
    if (!handle || width <= 0 || width > 1920 || height <= 0 || height > 1080 || fps <= 0 || fps > 30) return 1;
    winrt::handle parent(OpenProcess(SYNCHRONIZE, FALSE, parentId));
    if (!parent) return 2;
    ULONG_PTR token;
    Gdiplus::GdiplusStartupInput startup;
    if (Gdiplus::GdiplusStartup(&token, &startup, nullptr) != Gdiplus::Ok) return 2;
    int result = 0;
    const char* stage = "WinRT initialization";
    try {
        init_apartment();
        if (winrt::Windows::Foundation::Metadata::ApiInformation::IsTypePresent(L"Windows.Graphics.Capture.GraphicsCaptureAccess")) {
            stage = "permission request";
            using winrt::Windows::Security::Authorization::AppCapabilityAccess::AppCapabilityAccessStatus;
            const auto status = GraphicsCaptureAccess::RequestAccessAsync(GraphicsCaptureAccessKind::Programmatic).get();
            if (status == AppCapabilityAccessStatus::DeniedByUser || status == AppCapabilityAccessStatus::DeniedBySystem)
                throw hresult_error(E_ACCESSDENIED);
        }
        stage = "capture factory initialization";
        auto factory = get_activation_factory<GraphicsCaptureItem, IGraphicsCaptureItemInterop>();
        stage = "item selection";
        GraphicsCaptureItem item{ nullptr };
        auto iid = guid_of<IGraphicsCaptureItem>();
        if (mode == L"window") {
            HWND window = reinterpret_cast<HWND>(handle);
            DWORD owner = 0;
            GetWindowThreadProcessId(window, &owner);
            if (!pid || owner != pid) throw hresult_error(E_INVALIDARG);
            check_hresult(factory->CreateForWindow(window, iid, put_abi(item)));
        } else if (mode == L"monitor") {
            check_hresult(factory->CreateForMonitor(reinterpret_cast<HMONITOR>(handle), iid, put_abi(item)));
        } else throw hresult_error(E_INVALIDARG);
        capture(parent.get(), item, width, height, fps, stage);
    } catch (const hresult_error& e) {
        std::fprintf(stderr, "[studio] graphics capture failed during %s (0x%08lX): %s\n", stage, long(e.code()), to_string(e.message()).c_str());
        result = e.code() == E_ACCESSDENIED ? 4 : 3;
    } catch (...) {
        result = 3;
    }
    Gdiplus::GdiplusShutdown(token);
    return result;
}
