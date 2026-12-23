// The macOS services behind SystemNative.kt.
#import <AppKit/AppKit.h>
#import <CoreAudio/AudioHardwareTapping.h>
#import <CoreAudio/CATapDescription.h>
#import <CoreAudio/CoreAudio.h>
#import <CoreServices/CoreServices.h>
#import <MediaPlayer/MediaPlayer.h>
#import <Network/Network.h>
#import <UserNotifications/UserNotifications.h>
#include "jni_support.h"
#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <stdexcept>
#include <vector>

/** macOS hides the notifications of the app in front unless it asks to show them. */
@interface NevumiNotificationPresenter : NSObject <UNUserNotificationCenterDelegate>
@end
@implementation NevumiNotificationPresenter
- (void)userNotificationCenter:(UNUserNotificationCenter*)center willPresentNotification:(UNNotification*)notification
         withCompletionHandler:(void (^)(UNNotificationPresentationOptions))completionHandler {
    completionHandler(UNNotificationPresentationOptionBanner | UNNotificationPresentationOptionList);
}
@end

namespace {
NSString* text(JNIEnv* env, jstring value) {
    if (!value) return nil;
    const auto* characters = env->GetStringChars(value, nullptr);
    NSString* result = [NSString stringWithCharacters:characters length:static_cast<NSUInteger>(env->GetStringLength(value))];
    env->ReleaseStringChars(value, characters);
    return result;
}

jstring javaText(JNIEnv* env, NSString* value) {
    std::vector<unichar> characters(value.length);
    [value getCharacters:characters.data() range:NSMakeRange(0, value.length)];
    return env->NewString(characters.data(), static_cast<jsize>(characters.size()));
}

/** The monitor reports every change, so a caller only reads the last one. */
std::atomic<jint> networkFlags{-1};

void startNetworkMonitor() {
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        static nw_path_monitor_t monitor;
        monitor = nw_path_monitor_create();
        nw_path_monitor_set_queue(monitor, dispatch_get_global_queue(QOS_CLASS_UTILITY, 0));
        const auto first = dispatch_semaphore_create(0);
        nw_path_monitor_set_update_handler(monitor, ^(nw_path_t path) {
            const auto status = nw_path_get_status(path);
            const bool connected = status == nw_path_status_satisfied || status == nw_path_status_satisfiable;
            networkFlags = (connected ? 1 : 0) | (nw_path_is_expensive(path) || nw_path_is_constrained(path) ? 2 : 0);
            dispatch_semaphore_signal(first);
        });
        nw_path_monitor_start(monitor);
        dispatch_semaphore_wait(first, dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC));
    });
}

void addMediaCommands() {
    auto* center = MPRemoteCommandCenter.sharedCommandCenter;
    const auto add = ^(MPRemoteCommand* command, MediaCommand sent) {
        [command addTargetWithHandler:^(MPRemoteCommandEvent*) {
            mediaListener.send(sent);
            return MPRemoteCommandHandlerStatusSuccess;
        }];
    };
    add(center.playCommand, MediaCommand::play);
    add(center.pauseCommand, MediaCommand::pause);
    add(center.togglePlayPauseCommand, MediaCommand::toggle);
    add(center.stopCommand, MediaCommand::stop);
    add(center.previousTrackCommand, MediaCommand::previous);
    add(center.nextTrackCommand, MediaCommand::next);
    [center.changePlaybackPositionCommand addTargetWithHandler:^(MPRemoteCommandEvent* event) {
        mediaListener.send(MediaCommand::seek, static_cast<jlong>(static_cast<MPChangePlaybackPositionCommandEvent*>(event).positionTime * 1'000));
        return MPRemoteCommandHandlerStatusSuccess;
    }];
}

void removeMediaCommands() {
    auto* center = MPRemoteCommandCenter.sharedCommandCenter;
    for (MPRemoteCommand* command in @[center.playCommand, center.pauseCommand, center.togglePlayPauseCommand, center.stopCommand,
             center.previousTrackCommand, center.nextTrackCommand, center.changePlaybackPositionCommand])
        [command removeTarget:nil];
}

/** Captures what this process plays, before the system mixes it with other apps. */
class API_AVAILABLE(macos(14.2)) OwnAudio {
    AudioObjectID tap = kAudioObjectUnknown, device = kAudioObjectUnknown;
    AudioDeviceIOProcID callback = nullptr;
    std::mutex mutex;
    std::condition_variable arrived;
    std::vector<float> samples;

    static AudioObjectID ownProcess() {
        const AudioObjectPropertyAddress address{kAudioHardwarePropertyTranslatePIDToProcessObject, kAudioObjectPropertyScopeGlobal,
            kAudioObjectPropertyElementMain};
        const pid_t pid = getpid();
        AudioObjectID process = kAudioObjectUnknown;
        UInt32 size = sizeof(process);
        AudioObjectGetPropertyData(kAudioObjectSystemObject, &address, sizeof(pid), &pid, &size, &process);
        return process;
    }

    void store(const AudioBufferList* input) {
        if (!input || !input->mNumberBuffers) return;
        const auto& first = input->mBuffers[0];
        const auto* left = static_cast<const float*>(first.mData);
        if (!left) return;
        const auto* right = input->mNumberBuffers > 1 ? static_cast<const float*>(input->mBuffers[1].mData) : nullptr;
        const size_t stride = std::max<UInt32>(first.mNumberChannels, 1), frames = first.mDataByteSize / sizeof(float) / stride;
        std::lock_guard lock(mutex);
        // A visualizer that stopped reading must not collect sound forever.
        if (samples.size() > 1 << 16) samples.clear();
        for (size_t frame = 0; frame < frames; frame++) {
            samples.push_back(left[frame * stride]);
            samples.push_back(right ? right[frame] : left[frame * stride + (stride > 1 ? 1 : 0)]);
        }
        arrived.notify_one();
    }
public:
    bool open() {
        // The process only becomes known to Core Audio once it starts playing.
        auto process = ownProcess();
        for (int attempt = 0; process == kAudioObjectUnknown && attempt < 30; attempt++) {
            [NSThread sleepForTimeInterval:0.1];
            process = ownProcess();
        }
        if (process == kAudioObjectUnknown) return false;
        auto* description = [[CATapDescription alloc] initStereoMixdownOfProcesses:@[@(process)]];
        description.name = @"Nevumi visualizer";
        description.privateTap = YES;
        if (AudioHardwareCreateProcessTap(description, &tap) != noErr) return false;
        auto* configuration = @{
            @kAudioAggregateDeviceNameKey: @"Nevumi visualizer",
            @kAudioAggregateDeviceUIDKey: NSUUID.UUID.UUIDString,
            @kAudioAggregateDeviceIsPrivateKey: @YES,
            @kAudioAggregateDeviceTapAutoStartKey: @YES,
            @kAudioAggregateDeviceTapListKey: @[@{@kAudioSubTapUIDKey: description.UUID.UUIDString}],
        };
        if (AudioHardwareCreateAggregateDevice((__bridge CFDictionaryRef) configuration, &device) != noErr) return false;
        const auto created = AudioDeviceCreateIOProcIDWithBlock(&callback, device, nil,
            ^(const AudioTimeStamp*, const AudioBufferList* input, const AudioTimeStamp*, AudioBufferList*, const AudioTimeStamp*) { store(input); });
        return created == noErr && AudioDeviceStart(device, callback) == noErr;
    }
    ~OwnAudio() {
        if (callback) { AudioDeviceStop(device, callback); AudioDeviceDestroyIOProcID(device, callback); }
        if (device != kAudioObjectUnknown) AudioHardwareDestroyAggregateDevice(device);
        if (tap != kAudioObjectUnknown) AudioHardwareDestroyProcessTap(tap);
    }
    jint read(JNIEnv* env, jfloatArray target) {
        std::unique_lock lock(mutex);
        arrived.wait_for(lock, std::chrono::milliseconds(100), [this] { return !samples.empty(); });
        const auto count = std::min<jsize>(env->GetArrayLength(target), static_cast<jsize>(samples.size()));
        env->SetFloatArrayRegion(target, 0, count, samples.data());
        samples.erase(samples.begin(), samples.begin() + count);
        return count;
    }
};

class FolderWatch {
    FSEventStreamRef stream = nullptr;
    dispatch_queue_t queue = dispatch_queue_create("me.d3sox.nevumi.folders", DISPATCH_QUEUE_SERIAL);
    std::mutex mutex;
    std::condition_variable arrived;
    NSMutableOrderedSet<NSString*>* changed = [NSMutableOrderedSet new];
    NSArray<NSString*>* folders;

    static void receive(ConstFSEventStreamRef, void* context, size_t count, void* paths, const FSEventStreamEventFlags* flags, const FSEventStreamEventId*) {
        auto* watch = static_cast<FolderWatch*>(context);
        auto* changedPaths = (__bridge NSArray<NSString*>*) paths;
        constexpr FSEventStreamEventFlags lost = kFSEventStreamEventFlagMustScanSubDirs | kFSEventStreamEventFlagUserDropped
            | kFSEventStreamEventFlagKernelDropped | kFSEventStreamEventFlagRootChanged;
        constexpr FSEventStreamEventFlags moved = kFSEventStreamEventFlagItemCreated | kFSEventStreamEventFlagItemRemoved | kFSEventStreamEventFlagItemRenamed;
        std::lock_guard lock(watch->mutex);
        for (size_t index = 0; index < count; index++) {
            // Lost events can hide anything, so every folder counts as changed.
            if (flags[index] & lost) [watch->changed addObjectsFromArray:watch->folders];
            // A folder also changes with its own metadata, which says nothing about the music inside.
            else if (!(flags[index] & kFSEventStreamEventFlagItemIsDir) || flags[index] & moved) [watch->changed addObject:changedPaths[index]];
        }
        watch->arrived.notify_one();
    }
public:
    explicit FolderWatch(NSArray<NSString*>* paths) : folders(paths) {
        FSEventStreamContext context{0, this, nullptr, nullptr, nullptr};
        stream = FSEventStreamCreate(nullptr, receive, &context, (__bridge CFArrayRef) paths, kFSEventStreamEventIdSinceNow, 0.1,
            kFSEventStreamCreateFlagFileEvents | kFSEventStreamCreateFlagUseCFTypes | kFSEventStreamCreateFlagWatchRoot | kFSEventStreamCreateFlagNoDefer);
        if (!stream) throw std::runtime_error("macOS cannot watch these folders");
        FSEventStreamSetDispatchQueue(stream, queue);
        if (FSEventStreamStart(stream)) return;
        FSEventStreamInvalidate(stream);
        FSEventStreamRelease(stream);
        throw std::runtime_error("macOS cannot watch these folders");
    }
    ~FolderWatch() {
        FSEventStreamStop(stream);
        FSEventStreamInvalidate(stream);
        FSEventStreamRelease(stream);
        // A callback may still be running, and it uses this object.
        dispatch_sync(queue, ^{});
    }
    NSArray<NSString*>* read(jlong timeoutMs) {
        std::unique_lock lock(mutex);
        arrived.wait_for(lock, std::chrono::milliseconds(timeoutMs), [this] { return changed.count > 0; });
        NSArray<NSString*>* result = changed.array.copy;
        [changed removeAllObjects];
        return result;
    }
};
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* machine, void*) {
    javaMachine = machine;
    return JNI_VERSION_1_8;
}

NEVUMI_SYSTEM(jint, accentColor)(JNIEnv*, jobject) {
    @autoreleasepool {
        auto* color = [NSColor.controlAccentColor colorUsingColorSpace:NSColorSpace.sRGBColorSpace];
        if (!color) return -1;
        const auto channel = [](CGFloat value) { return static_cast<jint>(std::clamp(value, 0.0, 1.0) * 255 + 0.5); };
        return channel(color.redComponent) << 16 | channel(color.greenComponent) << 8 | channel(color.blueComponent);
    }
}

NEVUMI_SYSTEM(jint, network)(JNIEnv*, jobject) {
    startNetworkMonitor();
    // Until the first report, the connection counts as metered, so nothing is downloaded that should have waited.
    const auto flags = networkFlags.load();
    return flags < 0 ? 3 : flags;
}

NEVUMI_SYSTEM(void, notify)(JNIEnv* env, jobject, jstring title, jstring message) {
    @autoreleasepool {
        // Only an app bundle may post notifications; a development run has none.
        if (!NSBundle.mainBundle.bundleIdentifier) return;
        auto* content = [UNMutableNotificationContent new];
        content.title = text(env, title);
        content.body = text(env, message);
        static NevumiNotificationPresenter* presenter = [NevumiNotificationPresenter new];
        auto* center = UNUserNotificationCenter.currentNotificationCenter;
        center.delegate = presenter;
        [center requestAuthorizationWithOptions:UNAuthorizationOptionAlert completionHandler:^(BOOL granted, NSError*) {
            if (granted) [center addNotificationRequest:[UNNotificationRequest requestWithIdentifier:NSUUID.UUID.UUIDString content:content trigger:nil]
                                  withCompletionHandler:nil];
        }];
    }
}

NEVUMI_SYSTEM(void, openMediaControls)(JNIEnv* env, jobject, jobject listener) {
    mediaListener.open(env, listener);
    dispatch_async(dispatch_get_main_queue(), ^{ addMediaCommands(); });
}

NEVUMI_SYSTEM(void, updateMediaControls)(JNIEnv* env, jobject, jobject media) {
    @autoreleasepool {
        if (!media) {
            dispatch_async(dispatch_get_main_queue(), ^{
                MPNowPlayingInfoCenter.defaultCenter.nowPlayingInfo = nil;
                MPNowPlayingInfoCenter.defaultCenter.playbackState = MPNowPlayingPlaybackStateStopped;
            });
            return;
        }
        const MediaFields fields{env, media};
        const auto state = fields.state();
        NSMutableDictionary* info = [@{
            MPMediaItemPropertyTitle: text(env, fields.text("title")),
            MPMediaItemPropertyArtist: text(env, fields.text("artist")),
            MPMediaItemPropertyAlbumTitle: text(env, fields.text("album")),
            MPMediaItemPropertyPlaybackDuration: @(fields.number("durationMs") / 1'000.0),
            MPNowPlayingInfoPropertyElapsedPlaybackTime: @(fields.number("positionMs") / 1'000.0),
            MPNowPlayingInfoPropertyDefaultPlaybackRate: @(fields.decimal("speed")),
            MPNowPlayingInfoPropertyPlaybackRate: @(state == MediaState::playing ? fields.decimal("speed") : 0),
        } mutableCopy];
        NSString* artwork = text(env, fields.text("artwork"));
        const bool canGoPrevious = fields.flag("canGoPrevious"), canGoNext = fields.flag("canGoNext");
        dispatch_async(dispatch_get_main_queue(), ^{
            static NSString* shownPath;
            static MPMediaItemArtwork* shownArtwork;
            if (artwork != shownPath && ![artwork isEqualToString:shownPath]) {
                NSImage* image = artwork ? [[NSImage alloc] initWithContentsOfFile:artwork] : nil;
                // The cover may still be on its way to the disk. Forgetting the path tries it again with the next update.
                shownPath = image ? artwork : nil;
                shownArtwork = image ? [[MPMediaItemArtwork alloc] initWithBoundsSize:image.size requestHandler:^(CGSize) { return image; }] : nil;
            }
            if (shownArtwork) info[MPMediaItemPropertyArtwork] = shownArtwork;
            MPRemoteCommandCenter.sharedCommandCenter.previousTrackCommand.enabled = canGoPrevious;
            MPRemoteCommandCenter.sharedCommandCenter.nextTrackCommand.enabled = canGoNext;
            MPNowPlayingInfoCenter.defaultCenter.nowPlayingInfo = info;
            MPNowPlayingInfoCenter.defaultCenter.playbackState = state == MediaState::playing ? MPNowPlayingPlaybackStatePlaying
                : state == MediaState::paused ? MPNowPlayingPlaybackStatePaused : MPNowPlayingPlaybackStateStopped;
        });
    }
}

NEVUMI_SYSTEM(void, closeMediaControls)(JNIEnv* env, jobject) {
    mediaListener.close(env);
    dispatch_async(dispatch_get_main_queue(), ^{
        removeMediaCommands();
        MPNowPlayingInfoCenter.defaultCenter.nowPlayingInfo = nil;
    });
}

NEVUMI_SYSTEM(jlong, openOwnAudio)(JNIEnv*, jobject) {
    @autoreleasepool {
        if (@available(macOS 14.2, *)) {
            auto* audio = new OwnAudio();
            if (audio->open()) return reinterpret_cast<jlong>(audio);
            delete audio;
        }
        return 0;
    }
}

NEVUMI_SYSTEM(jint, readOwnAudio)(JNIEnv* env, jobject, jlong handle, jfloatArray samples) {
    if (@available(macOS 14.2, *)) return reinterpret_cast<OwnAudio*>(handle)->read(env, samples);
    return 0;
}

NEVUMI_SYSTEM(void, closeOwnAudio)(JNIEnv*, jobject, jlong handle) {
    if (@available(macOS 14.2, *)) delete reinterpret_cast<OwnAudio*>(handle);
}

NEVUMI_SYSTEM(jboolean, screenReader)(JNIEnv*, jobject) {
    @autoreleasepool { return NSWorkspace.sharedWorkspace.voiceOverEnabled; }
}

NEVUMI_SYSTEM(jlong, openFolderWatch)(JNIEnv* env, jobject, jobjectArray folders) {
    @autoreleasepool {
        auto* paths = [NSMutableArray<NSString*> new];
        for (jsize index = 0; index < env->GetArrayLength(folders); index++)
            [paths addObject:text(env, static_cast<jstring>(env->GetObjectArrayElement(folders, index)))];
        try { return reinterpret_cast<jlong>(new FolderWatch(paths)); }
        catch (const std::exception& error) { throwJava(env, error.what()); return 0; }
    }
}

NEVUMI_SYSTEM(jobjectArray, readFolderWatch)(JNIEnv* env, jobject, jlong handle, jlong timeoutMs) {
    @autoreleasepool {
        auto* paths = reinterpret_cast<FolderWatch*>(handle)->read(timeoutMs);
        auto result = env->NewObjectArray(static_cast<jsize>(paths.count), env->FindClass("java/lang/String"), nullptr);
        for (NSUInteger index = 0; result && index < paths.count; index++) {
            auto path = javaText(env, paths[index]);
            env->SetObjectArrayElement(result, static_cast<jsize>(index), path);
            env->DeleteLocalRef(path);
        }
        return result;
    }
}

NEVUMI_SYSTEM(void, closeFolderWatch)(JNIEnv*, jobject, jlong handle) { delete reinterpret_cast<FolderWatch*>(handle); }
