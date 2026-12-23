// The Windows services behind SystemNative.kt.
#ifndef UNICODE
#define UNICODE
#endif
#define NOMINMAX
#include <windows.h>
#include <unknwn.h>
#include "jni_support.h"
#include <audioclient.h>
#include <mmdeviceapi.h>
#include <shlobj.h>
#include <shobjidl.h>
#include <systemmediatransportcontrolsinterop.h>
#include <wincrypt.h>
#include <winrt/Windows.Data.Xml.Dom.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.Media.h>
#include <winrt/Windows.Networking.Connectivity.h>
#include <winrt/Windows.Storage.h>
#include <winrt/Windows.Storage.Streams.h>
#include <winrt/Windows.UI.Notifications.h>
#include <winrt/Windows.UI.ViewManagement.h>
#include <algorithm>
#include <chrono>
#include <memory>
#include <string>
#include <thread>
#include <vector>

using namespace winrt::Windows::Foundation;
using namespace winrt::Windows::Media;
using namespace winrt::Windows::Networking::Connectivity;
using namespace winrt::Windows::Storage;

// MinGW lacks audioclientactivationparams.h, so these repeat the part of it that captures one process.
enum AUDIOCLIENT_ACTIVATION_TYPE { AUDIOCLIENT_ACTIVATION_TYPE_DEFAULT, AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK };
enum PROCESS_LOOPBACK_MODE { PROCESS_LOOPBACK_MODE_INCLUDE_TARGET_PROCESS_TREE, PROCESS_LOOPBACK_MODE_EXCLUDE_TARGET_PROCESS_TREE };
struct AUDIOCLIENT_PROCESS_LOOPBACK_PARAMS { DWORD TargetProcessId; PROCESS_LOOPBACK_MODE ProcessLoopbackMode; };
struct AUDIOCLIENT_ACTIVATION_PARAMS {
    AUDIOCLIENT_ACTIVATION_TYPE ActivationType;
    AUDIOCLIENT_PROCESS_LOOPBACK_PARAMS ProcessLoopbackParams;
};
constexpr wchar_t VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK[] = L"VAD\\Process_Loopback";

namespace {
constexpr wchar_t appId[] = L"me.d3sox.nevumi";

std::wstring text(JNIEnv* env, jstring value) {
    if (!value) return {};
    const auto* characters = env->GetStringChars(value, nullptr);
    std::wstring result(reinterpret_cast<const wchar_t*>(characters), env->GetStringLength(value));
    env->ReleaseStringChars(value, characters);
    return result;
}

jstring javaText(JNIEnv* env, std::wstring_view value) {
    return env->NewString(reinterpret_cast<const jchar*>(value.data()), static_cast<jsize>(value.size()));
}

/** Runs [body] and turns its failure into a Java exception. */
template <typename Body>
auto guarded(JNIEnv* env, Body body) -> decltype(body()) {
    try { return body(); }
    catch (const winrt::hresult_error& error) { throwJava(env, winrt::to_string(error.message()).c_str()); }
    catch (const std::exception& error) { throwJava(env, error.what()); }
    return decltype(body())();
}

TimeSpan milliseconds(jlong value) { return std::chrono::milliseconds(value); }

/** The system ties media controls to a window, whose messages need a thread. Nevumi's own window can close to the tray. */
class MediaControls {
    std::thread thread;
    HWND window = nullptr;
    SystemMediaTransportControls controls{nullptr};
    std::wstring artwork;

    void run(HANDLE ready) {
        WNDCLASSW type{};
        type.lpfnWndProc = DefWindowProcW;
        type.hInstance = GetModuleHandleW(nullptr);
        type.lpszClassName = L"NevumiMediaControls";
        RegisterClassW(&type);
        window = CreateWindowExW(0, type.lpszClassName, L"Nevumi", WS_OVERLAPPED, 0, 0, 0, 0, nullptr, nullptr, type.hInstance, nullptr);
        SetEvent(ready);
        MSG message;
        while (GetMessageW(&message, nullptr, 0, 0) > 0) {
            if (message.message == WM_APP) DestroyWindow(window), PostQuitMessage(0);
            else DispatchMessageW(&message);
        }
    }

    void stopThread() {
        if (!thread.joinable()) return;
        PostMessageW(window, WM_APP, 0, 0);
        thread.join();
    }
public:
    MediaControls() {
        winrt::handle ready{CreateEventW(nullptr, true, false, nullptr)};
        thread = std::thread([this, &ready] { run(ready.get()); });
        WaitForSingleObject(ready.get(), INFINITE);
        try {
            auto interop = winrt::get_activation_factory<SystemMediaTransportControls, ISystemMediaTransportControlsInterop>();
            winrt::check_hresult(interop->GetForWindow(window, winrt::guid_of<SystemMediaTransportControls>(), winrt::put_abi(controls)));
            controls.IsPlayEnabled(true);
            controls.IsPauseEnabled(true);
            controls.IsStopEnabled(true);
            controls.ButtonPressed([](auto&&, const SystemMediaTransportControlsButtonPressedEventArgs& event) {
                switch (event.Button()) {
                    case SystemMediaTransportControlsButton::Play: mediaListener.send(MediaCommand::play); break;
                    case SystemMediaTransportControlsButton::Pause: mediaListener.send(MediaCommand::pause); break;
                    case SystemMediaTransportControlsButton::Stop: mediaListener.send(MediaCommand::stop); break;
                    case SystemMediaTransportControlsButton::Previous: mediaListener.send(MediaCommand::previous); break;
                    case SystemMediaTransportControlsButton::Next: mediaListener.send(MediaCommand::next); break;
                    default: break;
                }
            });
            controls.PlaybackPositionChangeRequested([](auto&&, const PlaybackPositionChangeRequestedEventArgs& event) {
                mediaListener.send(MediaCommand::seek, std::chrono::duration_cast<std::chrono::milliseconds>(event.RequestedPlaybackPosition()).count());
            });
        } catch (...) { stopThread(); throw; }
    }

    ~MediaControls() {
        try { clear(); } catch (const winrt::hresult_error&) {}
        controls = nullptr;
        stopThread();
    }

    void clear() {
        artwork.clear();
        controls.DisplayUpdater().ClearAll();
        controls.DisplayUpdater().Update();
        controls.IsEnabled(false);
    }

    void update(const MediaFields& media) {
        auto updater = controls.DisplayUpdater();
        updater.Type(MediaPlaybackType::Music);
        updater.MusicProperties().Title(text(media.env, media.text("title")));
        updater.MusicProperties().Artist(text(media.env, media.text("artist")));
        updater.MusicProperties().AlbumTitle(text(media.env, media.text("album")));
        if (auto path = text(media.env, media.text("artwork")); path != artwork) {
            artwork = path;
            try {
                updater.Thumbnail(path.empty() ? nullptr
                    : Streams::RandomAccessStreamReference::CreateFromFile(StorageFile::GetFileFromPathAsync(path).get()));
            } catch (const winrt::hresult_error&) {
                // The cover may still be on its way to the disk. Forgetting the path tries it again with the next update.
                artwork.clear();
                updater.Thumbnail(nullptr);
            }
        }
        updater.Update();
        const auto state = media.state();
        controls.IsEnabled(true);
        controls.IsPreviousEnabled(media.flag("canGoPrevious"));
        controls.IsNextEnabled(media.flag("canGoNext"));
        controls.PlaybackRate(media.decimal("speed"));
        controls.PlaybackStatus(state == MediaState::playing ? MediaPlaybackStatus::Playing
            : state == MediaState::paused ? MediaPlaybackStatus::Paused : MediaPlaybackStatus::Stopped);
        SystemMediaTransportControlsTimelineProperties timeline;
        timeline.EndTime(milliseconds(media.number("durationMs")));
        timeline.MaxSeekTime(timeline.EndTime());
        timeline.Position(milliseconds(std::min(media.number("positionMs"), media.number("durationMs"))));
        controls.UpdateTimelineProperties(timeline);
    }
};

std::mutex controlsMutex;
std::unique_ptr<MediaControls> mediaControls;

struct AudioActivation : winrt::implements<AudioActivation, IActivateAudioInterfaceCompletionHandler, IAgileObject> {
    winrt::handle done{CreateEventW(nullptr, true, false, nullptr)};
    HRESULT __stdcall ActivateCompleted(IActivateAudioInterfaceAsyncOperation*) noexcept override {
        SetEvent(done.get());
        return S_OK;
    }
};

/** Captures what this process and its children play, before the system mixes it with other apps. */
class OwnAudio {
    winrt::com_ptr<IAudioClient> client;
    winrt::com_ptr<IAudioCaptureClient> capture;
    winrt::handle ready{CreateEventW(nullptr, false, false, nullptr)};
public:
    OwnAudio() {
        AUDIOCLIENT_ACTIVATION_PARAMS parameters{};
        parameters.ActivationType = AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK;
        parameters.ProcessLoopbackParams.TargetProcessId = GetCurrentProcessId();
        parameters.ProcessLoopbackParams.ProcessLoopbackMode = PROCESS_LOOPBACK_MODE_INCLUDE_TARGET_PROCESS_TREE;
        PROPVARIANT value{};
        value.vt = VT_BLOB;
        value.blob.cbSize = sizeof(parameters);
        value.blob.pBlobData = reinterpret_cast<BYTE*>(&parameters);
        auto activation = winrt::make_self<AudioActivation>();
        winrt::com_ptr<IActivateAudioInterfaceAsyncOperation> operation;
        winrt::check_hresult(ActivateAudioInterfaceAsync(VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK, __uuidof(IAudioClient), &value,
            activation.get(), operation.put()));
        if (WaitForSingleObject(activation->done.get(), 5'000) != WAIT_OBJECT_0) winrt::throw_hresult(HRESULT_FROM_WIN32(ERROR_TIMEOUT));
        HRESULT result = E_FAIL;
        winrt::com_ptr<::IUnknown> activated;
        winrt::check_hresult(operation->GetActivateResult(&result, activated.put()));
        winrt::check_hresult(result);
        client = activated.as<IAudioClient>();
        WAVEFORMATEX format{};
        format.wFormatTag = WAVE_FORMAT_IEEE_FLOAT;
        format.nChannels = 2;
        format.nSamplesPerSec = 44'100;
        format.wBitsPerSample = 32;
        format.nBlockAlign = format.nChannels * format.wBitsPerSample / 8;
        format.nAvgBytesPerSec = format.nSamplesPerSec * format.nBlockAlign;
        winrt::check_hresult(client->Initialize(AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK | AUDCLNT_STREAMFLAGS_EVENTCALLBACK
            | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM, 200'000, 0, &format, nullptr));
        winrt::check_hresult(client->SetEventHandle(ready.get()));
        winrt::check_hresult(client->GetService(__uuidof(IAudioCaptureClient), capture.put_void()));
        winrt::check_hresult(client->Start());
    }
    ~OwnAudio() { client->Stop(); }

    jint read(JNIEnv* env, jfloatArray target) {
        WaitForSingleObject(ready.get(), 100);
        const jsize capacity = env->GetArrayLength(target);
        jsize stored = 0;
        UINT32 packet = 0;
        while (SUCCEEDED(capture->GetNextPacketSize(&packet)) && packet) {
            BYTE* data = nullptr;
            UINT32 frames = 0;
            DWORD flags = 0;
            if (FAILED(capture->GetBuffer(&data, &frames, &flags, nullptr, nullptr))) break;
            const jsize count = std::min<jsize>(static_cast<jsize>(frames * 2), capacity - stored);
            if (!(flags & AUDCLNT_BUFFERFLAGS_SILENT) && count > 0) {
                env->SetFloatArrayRegion(target, stored, count, reinterpret_cast<const jfloat*>(data));
                stored += count;
            }
            capture->ReleaseBuffer(frames);
        }
        return stored;
    }
};

jbyteArray crypt(JNIEnv* env, jbyteArray data, bool encrypt) {
    std::vector<BYTE> bytes(env->GetArrayLength(data));
    env->GetByteArrayRegion(data, 0, static_cast<jsize>(bytes.size()), reinterpret_cast<jbyte*>(bytes.data()));
    DATA_BLOB input{static_cast<DWORD>(bytes.size()), bytes.data()}, output{};
    const auto done = encrypt ? CryptProtectData(&input, nullptr, nullptr, nullptr, nullptr, CRYPTPROTECT_UI_FORBIDDEN, &output)
        : CryptUnprotectData(&input, nullptr, nullptr, nullptr, nullptr, CRYPTPROTECT_UI_FORBIDDEN, &output);
    if (!done) winrt::throw_last_error();
    auto result = env->NewByteArray(static_cast<jsize>(output.cbData));
    if (result) env->SetByteArrayRegion(result, 0, static_cast<jsize>(output.cbData), reinterpret_cast<const jbyte*>(output.pbData));
    SecureZeroMemory(output.pbData, output.cbData);
    LocalFree(output.pbData);
    return result;
}

struct FileRequest { std::wstring title, typeName, patterns, saveName; bool folder; HWND owner; };

/** Returns an empty path when the dialog is cancelled. */
std::wstring showFileDialog(const FileRequest& request) {
    winrt::com_ptr<IFileDialog> dialog;
    const bool save = !request.saveName.empty();
    winrt::check_hresult(CoCreateInstance(save ? CLSID_FileSaveDialog : CLSID_FileOpenDialog, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(dialog.put())));
    FILEOPENDIALOGOPTIONS options{};
    winrt::check_hresult(dialog->GetOptions(&options));
    winrt::check_hresult(dialog->SetOptions(options | FOS_FORCEFILESYSTEM | (request.folder ? FOS_PICKFOLDERS : 0)));
    winrt::check_hresult(dialog->SetTitle(request.title.c_str()));
    if (!request.patterns.empty()) {
        const COMDLG_FILTERSPEC types{request.typeName.c_str(), request.patterns.c_str()};
        winrt::check_hresult(dialog->SetFileTypes(1, &types));
    }
    if (save) {
        winrt::check_hresult(dialog->SetFileName(request.saveName.c_str()));
        if (const auto dot = request.saveName.rfind(L'.'); dot != std::wstring::npos)
            winrt::check_hresult(dialog->SetDefaultExtension(request.saveName.c_str() + dot + 1));
    }
    const auto shown = dialog->Show(request.owner);
    if (shown == HRESULT_FROM_WIN32(ERROR_CANCELLED)) return {};
    winrt::check_hresult(shown);
    winrt::com_ptr<IShellItem> item;
    winrt::check_hresult(dialog->GetResult(item.put()));
    wchar_t* path = nullptr;
    winrt::check_hresult(item->GetDisplayName(SIGDN_FILESYSPATH, &path));
    std::wstring result(path);
    CoTaskMemFree(path);
    return result;
}
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* machine, void*) {
    javaMachine = machine;
    // Java's threads join this apartment, so they need no COM setup of their own.
    CO_MTA_USAGE_COOKIE cookie;
    CoIncrementMTAUsage(&cookie);
    return JNI_VERSION_1_8;
}

NEVUMI_SYSTEM(jint, accentColor)(JNIEnv* env, jobject) {
    return guarded(env, [] {
        using namespace winrt::Windows::UI::ViewManagement;
        const auto color = UISettings().GetColorValue(UIColorType::Accent);
        return static_cast<jint>(color.R << 16 | color.G << 8 | color.B);
    });
}

NEVUMI_SYSTEM(jint, network)(JNIEnv* env, jobject) {
    return guarded(env, []() -> jint {
        // A network without internet access can still reach a music server at home.
        auto current = NetworkInformation::GetInternetConnectionProfile();
        if (!current) for (const auto& profile : NetworkInformation::GetConnectionProfiles())
            if (profile.GetNetworkConnectivityLevel() != NetworkConnectivityLevel::None) { current = profile; break; }
        if (!current) return 0;
        const auto cost = current.GetConnectionCost().NetworkCostType();
        return 1 | (cost == NetworkCostType::Fixed || cost == NetworkCostType::Variable ? 2 : 0);
    });
}

NEVUMI_SYSTEM(void, notify)(JNIEnv* env, jobject, jstring title, jstring message) {
    guarded(env, [&] {
        // Windows only shows notifications of registered apps, and takes the name from here.
        const std::wstring key = std::wstring(L"Software\\Classes\\AppUserModelId\\") + appId;
        constexpr wchar_t name[] = L"Nevumi";
        RegSetKeyValueW(HKEY_CURRENT_USER, key.c_str(), L"DisplayName", REG_SZ, name, sizeof(name));
        winrt::Windows::Data::Xml::Dom::XmlDocument toast;
        toast.LoadXml(L"<toast><visual><binding template='ToastGeneric'><text/><text/></binding></visual></toast>");
        const auto lines = toast.GetElementsByTagName(L"text");
        lines.Item(0).InnerText(text(env, title));
        lines.Item(1).InnerText(text(env, message));
        using namespace winrt::Windows::UI::Notifications;
        ToastNotificationManager::CreateToastNotifier(appId).Show(ToastNotification(toast));
    });
}

NEVUMI_SYSTEM(void, openMediaControls)(JNIEnv* env, jobject, jobject listener) {
    guarded(env, [&] {
        std::lock_guard lock(controlsMutex);
        mediaControls = std::make_unique<MediaControls>();
        mediaListener.open(env, listener);
    });
}

NEVUMI_SYSTEM(void, updateMediaControls)(JNIEnv* env, jobject, jobject media) {
    guarded(env, [&] {
        std::lock_guard lock(controlsMutex);
        if (!mediaControls) return;
        if (media) mediaControls->update(MediaFields{env, media}); else mediaControls->clear();
    });
}

NEVUMI_SYSTEM(void, closeMediaControls)(JNIEnv* env, jobject) {
    mediaListener.close(env);
    std::lock_guard lock(controlsMutex);
    mediaControls.reset();
}

NEVUMI_SYSTEM(jlong, openOwnAudio)(JNIEnv*, jobject) {
    // Windows before version 2004 cannot capture a single process.
    try { return reinterpret_cast<jlong>(new OwnAudio()); }
    catch (const winrt::hresult_error&) { return 0; }
}

NEVUMI_SYSTEM(jint, readOwnAudio)(JNIEnv* env, jobject, jlong handle, jfloatArray samples) {
    return reinterpret_cast<OwnAudio*>(handle)->read(env, samples);
}

NEVUMI_SYSTEM(void, closeOwnAudio)(JNIEnv*, jobject, jlong handle) { delete reinterpret_cast<OwnAudio*>(handle); }

NEVUMI_SYSTEM(jstring, musicDirectory)(JNIEnv* env, jobject) {
    return guarded(env, [&] {
        PWSTR path = nullptr;
        winrt::check_hresult(SHGetKnownFolderPath(FOLDERID_Music, KF_FLAG_DONT_VERIFY, nullptr, &path));
        const auto result = javaText(env, path);
        CoTaskMemFree(path);
        return result;
    });
}

NEVUMI_SYSTEM(jbyteArray, protect)(JNIEnv* env, jobject, jbyteArray data) { return guarded(env, [&] { return crypt(env, data, true); }); }
NEVUMI_SYSTEM(jbyteArray, unprotect)(JNIEnv* env, jobject, jbyteArray data) { return guarded(env, [&] { return crypt(env, data, false); }); }

NEVUMI_SYSTEM(void, allowForeground)(JNIEnv*, jobject) { AllowSetForegroundWindow(ASFW_ANY); }

NEVUMI_SYSTEM(jstring, chooseFile)(JNIEnv* env, jobject, jstring title, jboolean folder, jstring typeName, jstring patterns, jstring saveName) {
    return guarded(env, [&]() -> jstring {
        FileRequest request{text(env, title), text(env, typeName), text(env, patterns), text(env, saveName), folder == JNI_TRUE, GetForegroundWindow()};
        DWORD process = 0;
        GetWindowThreadProcessId(request.owner, &process);
        if (process != GetCurrentProcessId()) request.owner = nullptr;
        std::wstring chosen;
        std::exception_ptr failure;
        // File dialogs need a single-threaded apartment, which Java's threads are not in.
        std::thread([&] {
            try {
                winrt::init_apartment(winrt::apartment_type::single_threaded);
                chosen = showFileDialog(request);
                winrt::uninit_apartment();
            } catch (...) { failure = std::current_exception(); }
        }).join();
        if (failure) std::rethrow_exception(failure);
        return chosen.empty() ? nullptr : javaText(env, chosen);
    });
}
