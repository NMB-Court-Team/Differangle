#define NOMINMAX
#include <windows.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <audioclientactivationparams.h>
#include <wrl.h>
#include <cstdio>
#include <cstdlib>
#include <vector>
#include <string_view>

using namespace Microsoft::WRL;

struct Event {
    HANDLE handle = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    ~Event() { CloseHandle(handle); }
};

class Activation final : public RuntimeClass<RuntimeClassFlags<ClassicCom>,
    IActivateAudioInterfaceCompletionHandler, FtmBase> {
public:
    Event ready;
    STDMETHODIMP ActivateCompleted(IActivateAudioInterfaceAsyncOperation*) override {
        SetEvent(ready.handle);
        return S_OK;
    }
};

#define CHECK_HR(expr) do { HRESULT hr = (expr); if (FAILED(hr)) return hr; } while (false)

static bool sendBytes(const void* data, DWORD count) {
    DWORD written = 0;
    return WriteFile(GetStdHandle(STD_OUTPUT_HANDLE), data, count, &written, nullptr) && written == count;
}

static HRESULT capture(HANDLE parent, DWORD target, bool desktop) {
    AUDIOCLIENT_ACTIVATION_PARAMS params{};
    params.ActivationType = AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK;
    params.ProcessLoopbackParams.TargetProcessId = target;
    params.ProcessLoopbackParams.ProcessLoopbackMode = desktop
        ? PROCESS_LOOPBACK_MODE_EXCLUDE_TARGET_PROCESS_TREE
        : PROCESS_LOOPBACK_MODE_INCLUDE_TARGET_PROCESS_TREE;
    PROPVARIANT activation{};
    activation.vt = VT_BLOB;
    activation.blob = { sizeof(params), reinterpret_cast<BYTE*>(&params) };
    auto callback = Make<Activation>();
    ComPtr<IActivateAudioInterfaceAsyncOperation> operation;
    CHECK_HR(ActivateAudioInterfaceAsync(VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK, __uuidof(IAudioClient),
        &activation, callback.Get(), &operation));
    if (WaitForSingleObject(callback->ready.handle, 5000) != WAIT_OBJECT_0) return E_ABORT;

    HRESULT result;
    ComPtr<IUnknown> unknown;
    CHECK_HR(operation->GetActivateResult(&result, &unknown));
    CHECK_HR(result);
    ComPtr<IAudioClient> audio;
    CHECK_HR(unknown.As(&audio));
    WAVEFORMATEX format{ WAVE_FORMAT_PCM, 2, 48000, 192000, 4, 16, 0 };
    CHECK_HR(audio->Initialize(AUDCLNT_SHAREMODE_SHARED,
        AUDCLNT_STREAMFLAGS_LOOPBACK | AUDCLNT_STREAMFLAGS_EVENTCALLBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM,
        0, 0, &format, nullptr));
    Event samples;
    CHECK_HR(audio->SetEventHandle(samples.handle));
    ComPtr<IAudioCaptureClient> reader;
    CHECK_HR(audio->GetService(IID_PPV_ARGS(&reader)));
    CHECK_HR(audio->Start());
    if (!sendBytes("PCM1", 4)) return E_ABORT;

    HANDLE handles[] = { parent, samples.handle };
    std::vector<BYTE> silence;
    while (WaitForMultipleObjects(2, handles, FALSE, INFINITE) == WAIT_OBJECT_0 + 1) {
        for (;;) {
            UINT32 frames;
            CHECK_HR(reader->GetNextPacketSize(&frames));
            if (!frames) break;
            BYTE* data;
            DWORD flags;
            CHECK_HR(reader->GetBuffer(&data, &frames, &flags, nullptr, nullptr));
            const DWORD bytes = frames * format.nBlockAlign;
            if (flags & AUDCLNT_BUFFERFLAGS_SILENT) {
                silence.resize(bytes);
                data = silence.data();
            }
            const bool sent = sendBytes(data, bytes);
            CHECK_HR(reader->ReleaseBuffer(frames));
            if (!sent) return E_ABORT;
        }
    }
    return audio->Stop();
}

int captureGraphics(wchar_t** argv);

int wmain(int argc, wchar_t** argv) {
    if (argc == 8) return captureGraphics(argv);
    if (argc != 4) return 1;
    const DWORD parentId = wcstoul(argv[1], nullptr, 10);
    const DWORD targetId = wcstoul(argv[2], nullptr, 10);
    const std::wstring_view mode(argv[3]);
    if (!parentId || !targetId || (mode != L"app" && mode != L"desktop")) return 1;
    if (mode == L"desktop" && targetId != parentId) return 1;
    HANDLE parent = OpenProcess(SYNCHRONIZE, FALSE, parentId);
    if (!parent || FAILED(CoInitializeEx(nullptr, COINIT_MULTITHREADED))) return 2;
    const HRESULT result = capture(parent, targetId, mode == L"desktop");
    if (FAILED(result)) std::fprintf(stderr, "[studio] loopback failed (0x%08lX)\n", result);
    CoUninitialize();
    CloseHandle(parent);
    return FAILED(result) ? 3 : 0;
}
