#define VK_USE_PLATFORM_ANDROID_KHR
#include "xemu/libretro.h"
#include "xemu/libretro_vulkan.h"

#include <aaudio/AAudio.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <jni.h>
#include <vulkan/vulkan.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cstdarg>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

namespace {

constexpr const char *kTag = "ArcShell-Xbox";
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, kTag, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, kTag, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, kTag, __VA_ARGS__)

struct CoreApi {
    void (*set_environment)(retro_environment_t) = nullptr;
    void (*set_video_refresh)(retro_video_refresh_t) = nullptr;
    void (*set_audio_sample)(retro_audio_sample_t) = nullptr;
    void (*set_audio_sample_batch)(retro_audio_sample_batch_t) = nullptr;
    void (*set_input_poll)(retro_input_poll_t) = nullptr;
    void (*set_input_state)(retro_input_state_t) = nullptr;
    void (*set_controller_port_device)(unsigned, unsigned) = nullptr;
    void (*init)() = nullptr;
    void (*deinit)() = nullptr;
    bool (*load_game)(const retro_game_info *) = nullptr;
    void (*unload_game)() = nullptr;
    void (*run)() = nullptr;
};

class Engine;
std::atomic<Engine *> g_engine{nullptr};
std::mutex g_xemuModuleMutex;
void *g_xemuModule = nullptr;

class Engine {
public:
    Engine(ANativeWindow *window, std::string corePath, std::string systemPath, std::string gamePath)
        : window_(window), corePath_(std::move(corePath)), systemPath_(std::move(systemPath)), gamePath_(std::move(gamePath)) {}

    ~Engine() {
        stop();
        if (window_) ANativeWindow_release(window_);
    }

    void start() { worker_ = std::thread(&Engine::runWorker, this); }
    void stop() {
        stop_.store(true);
        paused_.store(false);
        if (worker_.joinable()) worker_.join();
    }
    void pause(bool value) { paused_.store(value); }
    void resize(int width, int height) {
        requestedWidth_.store(std::max(1, width));
        requestedHeight_.store(std::max(1, height));
        recreatePending_.store(true);
    }
    void button(int id, bool down) {
        if (id < 0 || id >= 16) return;
        const uint32_t bit = 1u << static_cast<unsigned>(id);
        if (down) buttons_.fetch_or(bit); else buttons_.fetch_and(~bit);
    }
    void axis(int index, float x, float y) {
        if (index < 0 || index > 1) return;
        axes_[static_cast<size_t>(index) * 2].store(std::clamp(x, -1.0f, 1.0f));
        axes_[static_cast<size_t>(index) * 2 + 1].store(std::clamp(y, -1.0f, 1.0f));
    }
    std::string status() {
        std::lock_guard<std::mutex> lock(statusMutex_);
        return status_;
    }

    static bool environment(unsigned command, void *data);
    static void video(const void *data, unsigned width, unsigned height, size_t pitch);
    static void audioSample(int16_t left, int16_t right);
    static size_t audioBatch(const int16_t *samples, size_t frames);
    static aaudio_data_callback_result_t audioCallback(AAudioStream *, void *userData, void *audioData, int32_t frames);
    static void inputPoll() {}
    static int16_t inputState(unsigned port, unsigned device, unsigned index, unsigned id);
    static void log(enum retro_log_level level, const char *format, ...);
    static bool rumble(unsigned, enum retro_rumble_effect, uint16_t) { return true; }

    static void setImage(void *handle, const retro_vulkan_image *image, uint32_t count,
                         const VkSemaphore *semaphores, uint32_t) {
        auto *self = static_cast<Engine *>(handle);
        if (!self) return;
        std::lock_guard<std::mutex> lock(self->frameMutex_);
        if (image) {
            self->coreImage_ = image->create_info.image;
            self->coreImageLayout_ = image->image_layout;
            self->coreImageFormat_ = image->create_info.format;
        }
        self->coreWaitSemaphores_.clear();
        for (uint32_t i = 0; i < count && semaphores; ++i) self->coreWaitSemaphores_.push_back(semaphores[i]);
        self->newImage_ = image != nullptr;
    }
    static uint32_t getSyncIndex(void *handle) {
        auto *self = static_cast<Engine *>(handle);
        return self ? self->activeSwapIndex_.load() : 0;
    }
    static uint32_t getSyncMask(void *handle) {
        auto *self = static_cast<Engine *>(handle);
        if (!self || self->swapImages_.empty()) return 1;
        const uint32_t count = std::min<uint32_t>(static_cast<uint32_t>(self->swapImages_.size()), 31);
        return (1u << count) - 1u;
    }
    static void setCommandBuffers(void *handle, uint32_t count, const VkCommandBuffer *buffers) {
        auto *self = static_cast<Engine *>(handle);
        if (!self) return;
        std::lock_guard<std::mutex> lock(self->frameMutex_);
        self->coreCommandBuffers_.clear();
        for (uint32_t i = 0; i < count && buffers; ++i) self->coreCommandBuffers_.push_back(buffers[i]);
    }
    static void waitSyncIndex(void *handle) {
        auto *self = static_cast<Engine *>(handle);
        if (self && self->device_ && self->frameFence_) vkWaitForFences(self->device_, 1, &self->frameFence_, VK_TRUE, UINT64_MAX);
    }
    static void lockQueue(void *handle) {
        auto *self = static_cast<Engine *>(handle);
        if (self) self->queueMutex_.lock();
    }
    static void unlockQueue(void *handle) {
        auto *self = static_cast<Engine *>(handle);
        if (self) self->queueMutex_.unlock();
    }
    static void setSignalSemaphore(void *handle, VkSemaphore semaphore) {
        auto *self = static_cast<Engine *>(handle);
        if (!self) return;
        std::lock_guard<std::mutex> lock(self->frameMutex_);
        self->coreSignalSemaphore_ = semaphore;
    }

private:
    template <typename T> bool loadSymbol(T &target, const char *name) {
        target = reinterpret_cast<T>(dlsym(core_, name));
        if (!target) setStatus(std::string("xemu core is missing ") + name);
        return target != nullptr;
    }
    void setStatus(const std::string &value) {
        std::lock_guard<std::mutex> lock(statusMutex_);
        status_ = value;
        LOGI("%s", value.c_str());
    }
    bool loadCore();
    void startAudio();
    void stopAudio();
    void pushAudio(const int16_t *samples, size_t frames);
    void pullAudio(int16_t *samples, size_t frames);
    bool initializeVulkan();
    bool createSwapchain();
    bool present(bool hasFrame, unsigned width, unsigned height);
    bool recreateIfNeeded();
    void releaseVulkan();
    void runWorker();
    static bool hasInstanceExtension(const char *name);
    static VkCompositeAlphaFlagBitsKHR chooseCompositeAlpha(VkCompositeAlphaFlagsKHR flags);

    ANativeWindow *window_ = nullptr;
    std::string corePath_;
    std::string systemPath_;
    std::string gamePath_;
    std::thread worker_;
    std::atomic<bool> stop_{false};
    std::atomic<bool> paused_{false};
    std::atomic<int> requestedWidth_{1};
    std::atomic<int> requestedHeight_{1};
    std::atomic<bool> recreatePending_{false};
    std::atomic<uint32_t> buttons_{0};
    std::array<std::atomic<float>, 4> axes_{{0, 0, 0, 0}};
    static constexpr uint64_t kAudioRingFrames = 32768;
    std::array<int16_t, kAudioRingFrames * 2> audioRing_{};
    std::atomic<uint64_t> audioWrite_{0};
    std::atomic<uint64_t> audioRead_{0};
    std::atomic<double> frameRate_{60.0};
    std::atomic<unsigned> rotation_{0};
    AAudioStream *audioStream_ = nullptr;

    std::mutex statusMutex_;
    std::string status_ = "Preparing xemu…";
    std::mutex queueMutex_;
    std::mutex frameMutex_;
    void *core_ = nullptr;
    CoreApi api_;
    std::unordered_map<std::string, std::string> options_;
    retro_hw_render_callback hwRender_{};
    const retro_hw_render_context_negotiation_interface_vulkan *negotiation_ = nullptr;

    VkInstance instance_ = VK_NULL_HANDLE;
    VkSurfaceKHR surface_ = VK_NULL_HANDLE;
    VkPhysicalDevice gpu_ = VK_NULL_HANDLE;
    VkDevice device_ = VK_NULL_HANDLE;
    VkQueue queue_ = VK_NULL_HANDLE;
    VkQueue presentQueue_ = VK_NULL_HANDLE;
    uint32_t queueFamily_ = 0;
    uint32_t presentFamily_ = 0;
    retro_vulkan_context context_{};
    retro_hw_render_interface_vulkan vulkanInterface_{};
    VkSwapchainKHR swapchain_ = VK_NULL_HANDLE;
    VkFormat swapFormat_ = VK_FORMAT_UNDEFINED;
    VkExtent2D swapExtent_{};
    std::vector<VkImage> swapImages_;
    std::vector<VkImageLayout> swapLayouts_;
    VkCommandPool commandPool_ = VK_NULL_HANDLE;
    VkCommandBuffer commandBuffer_ = VK_NULL_HANDLE;
    VkSemaphore acquireSemaphore_ = VK_NULL_HANDLE;
    VkSemaphore presentSemaphore_ = VK_NULL_HANDLE;
    VkFence frameFence_ = VK_NULL_HANDLE;
    VkImage coreImage_ = VK_NULL_HANDLE;
    VkImageLayout coreImageLayout_ = VK_IMAGE_LAYOUT_GENERAL;
    VkFormat coreImageFormat_ = VK_FORMAT_R8G8B8A8_UNORM;
    std::vector<VkSemaphore> coreWaitSemaphores_;
    std::vector<VkCommandBuffer> coreCommandBuffers_;
    VkSemaphore coreSignalSemaphore_ = VK_NULL_HANDLE;
    bool newImage_ = false;
    std::atomic<uint32_t> activeSwapIndex_{0};
    std::atomic<bool> frameReady_{false};
    bool coreInitialized_ = false;
    bool gameLoaded_ = false;
    bool contextReady_ = false;
};

bool Engine::hasInstanceExtension(const char *name) {
    uint32_t count = 0;
    if (vkEnumerateInstanceExtensionProperties(nullptr, &count, nullptr) != VK_SUCCESS) return false;
    std::vector<VkExtensionProperties> properties(count);
    if (vkEnumerateInstanceExtensionProperties(nullptr, &count, properties.data()) != VK_SUCCESS) return false;
    return std::any_of(properties.begin(), properties.end(), [name](const auto &property) {
        return std::strcmp(property.extensionName, name) == 0;
    });
}

VkCompositeAlphaFlagBitsKHR Engine::chooseCompositeAlpha(VkCompositeAlphaFlagsKHR flags) {
    constexpr std::array<VkCompositeAlphaFlagBitsKHR, 4> choices{
        VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR, VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR,
        VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR, VK_COMPOSITE_ALPHA_POST_MULTIPLIED_BIT_KHR
    };
    for (const auto choice : choices) if (flags & choice) return choice;
    return VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;
}

bool Engine::loadCore() {
    {
        std::lock_guard<std::mutex> lock(g_xemuModuleMutex);
        if (!g_xemuModule) g_xemuModule = dlopen(corePath_.c_str(), RTLD_NOW | RTLD_LOCAL);
        core_ = g_xemuModule;
    }
    if (!core_) {
        const char *error = dlerror();
        setStatus(std::string("Could not load xemu core: ") + (error ? error : "unknown error"));
        return false;
    }
#define LOAD(member, symbol) if (!loadSymbol(api_.member, symbol)) return false
    LOAD(set_environment, "retro_set_environment");
    LOAD(set_video_refresh, "retro_set_video_refresh");
    LOAD(set_audio_sample, "retro_set_audio_sample");
    LOAD(set_audio_sample_batch, "retro_set_audio_sample_batch");
    LOAD(set_input_poll, "retro_set_input_poll");
    LOAD(set_input_state, "retro_set_input_state");
    LOAD(init, "retro_init");
    LOAD(deinit, "retro_deinit");
    LOAD(load_game, "retro_load_game");
    LOAD(unload_game, "retro_unload_game");
    LOAD(run, "retro_run");
#undef LOAD
    return true;
}

void Engine::startAudio() {
    AAudioStreamBuilder *builder = nullptr;
    if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK || !builder) {
        LOGW("Could not create Android audio stream builder; Xbox will run silently");
        return;
    }
    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setChannelCount(builder, 2);
    AAudioStreamBuilder_setSampleRate(builder, 48000);
    AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setDataCallback(builder, &Engine::audioCallback, this);
    const aaudio_result_t result = AAudioStreamBuilder_openStream(builder, &audioStream_);
    AAudioStreamBuilder_delete(builder);
    if (result != AAUDIO_OK || !audioStream_) {
        audioStream_ = nullptr;
        LOGW("Android audio stream open failed (%d); Xbox will run silently", result);
        return;
    }
    const aaudio_result_t started = AAudioStream_requestStart(audioStream_);
    if (started != AAUDIO_OK) LOGW("Android audio stream start failed (%d)", started);
}

void Engine::stopAudio() {
    if (!audioStream_) return;
    AAudioStream_requestStop(audioStream_);
    AAudioStream_close(audioStream_);
    audioStream_ = nullptr;
}

void Engine::pushAudio(const int16_t *samples, size_t frames) {
    if (!samples || !frames || paused_.load()) return;
    uint64_t write = audioWrite_.load(std::memory_order_relaxed);
    uint64_t read = audioRead_.load(std::memory_order_acquire);
    if (write + frames - read > kAudioRingFrames) {
        read = write + frames - kAudioRingFrames;
        audioRead_.store(read, std::memory_order_release);
    }
    const size_t first = static_cast<size_t>(std::min<uint64_t>(frames, kAudioRingFrames - (write % kAudioRingFrames)));
    std::memcpy(audioRing_.data() + (write % kAudioRingFrames) * 2, samples, first * 2 * sizeof(int16_t));
    if (first < frames) {
        std::memcpy(audioRing_.data(), samples + first * 2, (frames - first) * 2 * sizeof(int16_t));
    }
    audioWrite_.store(write + frames, std::memory_order_release);
}

void Engine::pullAudio(int16_t *samples, size_t frames) {
    if (!samples || !frames) return;
    if (paused_.load()) {
        std::memset(samples, 0, frames * 2 * sizeof(int16_t));
        return;
    }
    const uint64_t read = audioRead_.load(std::memory_order_relaxed);
    const uint64_t write = audioWrite_.load(std::memory_order_acquire);
    const size_t available = static_cast<size_t>(std::min<uint64_t>(frames, write - read));
    const size_t first = std::min<size_t>(available, kAudioRingFrames - (read % kAudioRingFrames));
    std::memcpy(samples, audioRing_.data() + (read % kAudioRingFrames) * 2, first * 2 * sizeof(int16_t));
    if (first < available) {
        std::memcpy(samples + first * 2, audioRing_.data(), (available - first) * 2 * sizeof(int16_t));
    }
    if (available < frames) std::memset(samples + available * 2, 0, (frames - available) * 2 * sizeof(int16_t));
    audioRead_.store(read + available, std::memory_order_release);
}

void Engine::audioSample(int16_t left, int16_t right) {
    Engine *self = g_engine.load();
    if (!self) return;
    const std::array<int16_t, 2> sample{left, right};
    self->pushAudio(sample.data(), 1);
}

size_t Engine::audioBatch(const int16_t *samples, size_t frames) {
    if (Engine *self = g_engine.load()) self->pushAudio(samples, frames);
    return frames;
}

aaudio_data_callback_result_t Engine::audioCallback(AAudioStream *, void *userData, void *audioData, int32_t frames) {
    auto *self = static_cast<Engine *>(userData);
    if (self && frames > 0) self->pullAudio(static_cast<int16_t *>(audioData), static_cast<size_t>(frames));
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

bool Engine::initializeVulkan() {
    if (!negotiation_ || !negotiation_->get_application_info || !negotiation_->create_device) {
        setStatus("xemu did not provide Vulkan context negotiation");
        return false;
    }
    const VkApplicationInfo *requestedApp = negotiation_->get_application_info();
    if (!requestedApp) {
        setStatus("xemu returned an empty Vulkan application profile");
        return false;
    }
    VkApplicationInfo app = *requestedApp;
    uint32_t instanceVersion = VK_API_VERSION_1_0;
    auto enumerateVersion = reinterpret_cast<PFN_vkEnumerateInstanceVersion>(vkGetInstanceProcAddr(VK_NULL_HANDLE, "vkEnumerateInstanceVersion"));
    if (enumerateVersion) enumerateVersion(&instanceVersion);
    app.apiVersion = std::min(app.apiVersion, instanceVersion);

    std::vector<const char *> extensions{"VK_KHR_surface", "VK_KHR_android_surface"};
    if (hasInstanceExtension(VK_KHR_EXTERNAL_MEMORY_CAPABILITIES_EXTENSION_NAME)) extensions.push_back(VK_KHR_EXTERNAL_MEMORY_CAPABILITIES_EXTENSION_NAME);
    if (hasInstanceExtension(VK_KHR_EXTERNAL_SEMAPHORE_CAPABILITIES_EXTENSION_NAME)) extensions.push_back(VK_KHR_EXTERNAL_SEMAPHORE_CAPABILITIES_EXTENSION_NAME);
    VkInstanceCreateInfo createInfo{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    createInfo.pApplicationInfo = &app;
    createInfo.enabledExtensionCount = static_cast<uint32_t>(extensions.size());
    createInfo.ppEnabledExtensionNames = extensions.data();
    VkResult result = vkCreateInstance(&createInfo, nullptr, &instance_);
    if (result != VK_SUCCESS) {
        setStatus("Vulkan instance creation failed (" + std::to_string(result) + ")");
        return false;
    }
    auto createAndroidSurface = reinterpret_cast<PFN_vkCreateAndroidSurfaceKHR>(vkGetInstanceProcAddr(instance_, "vkCreateAndroidSurfaceKHR"));
    if (!createAndroidSurface) {
        setStatus("This Android Vulkan driver has no Android surface support");
        return false;
    }
    VkAndroidSurfaceCreateInfoKHR surfaceInfo{VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR};
    surfaceInfo.window = window_;
    result = createAndroidSurface(instance_, &surfaceInfo, nullptr, &surface_);
    if (result != VK_SUCCESS) {
        setStatus("Vulkan window surface creation failed (" + std::to_string(result) + ")");
        return false;
    }

    uint32_t gpuCount = 0;
    result = vkEnumeratePhysicalDevices(instance_, &gpuCount, nullptr);
    if (result != VK_SUCCESS || gpuCount == 0) {
        setStatus("No Vulkan GPU is available in this Android guest");
        return false;
    }
    std::vector<VkPhysicalDevice> devices(gpuCount);
    vkEnumeratePhysicalDevices(instance_, &gpuCount, devices.data());
    const char *requiredExtensions[] = {VK_KHR_SWAPCHAIN_EXTENSION_NAME};
    bool created = false;
    for (const auto candidate : devices) {
        retro_vulkan_context trial{};
        if (negotiation_->create_device(&trial, instance_, candidate, surface_, vkGetInstanceProcAddr,
                                        requiredExtensions, 1, nullptr, 0, nullptr)) {
            context_ = trial;
            gpu_ = trial.gpu;
            device_ = trial.device;
            queue_ = trial.queue;
            presentQueue_ = trial.presentation_queue ? trial.presentation_queue : trial.queue;
            queueFamily_ = trial.queue_family_index;
            presentFamily_ = trial.presentation_queue_family_index;
            created = true;
            break;
        }
    }
    if (!created) {
        setStatus("xemu could not create a Vulkan device with swapchain support");
        return false;
    }

    uint32_t familyCount = 0;
    vkGetPhysicalDeviceQueueFamilyProperties(gpu_, &familyCount, nullptr);
    std::vector<VkQueueFamilyProperties> families(familyCount);
    vkGetPhysicalDeviceQueueFamilyProperties(gpu_, &familyCount, families.data());
    VkBool32 presentSupported = VK_FALSE;
    vkGetPhysicalDeviceSurfaceSupportKHR(gpu_, presentFamily_, surface_, &presentSupported);
    if (!presentSupported || queueFamily_ != presentFamily_) {
        setStatus("xemu's Vulkan queue cannot present to the Android game surface");
        return false;
    }

    vulkanInterface_ = {};
    vulkanInterface_.interface_type = RETRO_HW_RENDER_INTERFACE_VULKAN;
    vulkanInterface_.interface_version = RETRO_HW_RENDER_INTERFACE_VULKAN_VERSION;
    vulkanInterface_.handle = this;
    vulkanInterface_.instance = instance_;
    vulkanInterface_.gpu = gpu_;
    vulkanInterface_.device = device_;
    vulkanInterface_.get_device_proc_addr = vkGetDeviceProcAddr;
    vulkanInterface_.get_instance_proc_addr = vkGetInstanceProcAddr;
    vulkanInterface_.queue = queue_;
    vulkanInterface_.queue_index = queueFamily_;
    vulkanInterface_.set_image = &Engine::setImage;
    vulkanInterface_.get_sync_index = &Engine::getSyncIndex;
    vulkanInterface_.get_sync_index_mask = &Engine::getSyncMask;
    vulkanInterface_.set_command_buffers = &Engine::setCommandBuffers;
    vulkanInterface_.wait_sync_index = &Engine::waitSyncIndex;
    vulkanInterface_.lock_queue = &Engine::lockQueue;
    vulkanInterface_.unlock_queue = &Engine::unlockQueue;
    vulkanInterface_.set_signal_semaphore = &Engine::setSignalSemaphore;

    VkCommandPoolCreateInfo poolInfo{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    poolInfo.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    poolInfo.queueFamilyIndex = queueFamily_;
    result = vkCreateCommandPool(device_, &poolInfo, nullptr, &commandPool_);
    if (result != VK_SUCCESS) {
        setStatus("Could not create the Xbox Vulkan command pool");
        return false;
    }
    VkCommandBufferAllocateInfo commandInfo{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    commandInfo.commandPool = commandPool_;
    commandInfo.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    commandInfo.commandBufferCount = 1;
    result = vkAllocateCommandBuffers(device_, &commandInfo, &commandBuffer_);
    if (result != VK_SUCCESS) {
        setStatus("Could not allocate an Xbox Vulkan command buffer");
        return false;
    }
    VkSemaphoreCreateInfo semaphoreInfo{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    if (vkCreateSemaphore(device_, &semaphoreInfo, nullptr, &acquireSemaphore_) != VK_SUCCESS ||
        vkCreateSemaphore(device_, &semaphoreInfo, nullptr, &presentSemaphore_) != VK_SUCCESS) {
        setStatus("Could not create Xbox Vulkan frame semaphores");
        return false;
    }
    VkFenceCreateInfo fenceInfo{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    fenceInfo.flags = VK_FENCE_CREATE_SIGNALED_BIT;
    if (vkCreateFence(device_, &fenceInfo, nullptr, &frameFence_) != VK_SUCCESS) {
        setStatus("Could not create the Xbox Vulkan frame fence");
        return false;
    }

    VkPhysicalDeviceProperties gpuProperties{};
    vkGetPhysicalDeviceProperties(gpu_, &gpuProperties);
    LOGI("Xbox Vulkan GPU: %s (vendor %04x, device %04x, API %u.%u.%u)",
         gpuProperties.deviceName, gpuProperties.vendorID, gpuProperties.deviceID,
         VK_VERSION_MAJOR(gpuProperties.apiVersion), VK_VERSION_MINOR(gpuProperties.apiVersion),
         VK_VERSION_PATCH(gpuProperties.apiVersion));

    if (!createSwapchain()) return false;
    if (hwRender_.context_reset) hwRender_.context_reset();
    contextReady_ = true;
    return true;
}

bool Engine::createSwapchain() {
    VkSurfaceCapabilitiesKHR capabilities{};
    VkResult result = vkGetPhysicalDeviceSurfaceCapabilitiesKHR(gpu_, surface_, &capabilities);
    if (result != VK_SUCCESS || !(capabilities.supportedUsageFlags & VK_IMAGE_USAGE_TRANSFER_DST_BIT)) {
        setStatus("MuMu's Vulkan surface cannot receive Xbox frames");
        return false;
    }
    uint32_t formatCount = 0;
    vkGetPhysicalDeviceSurfaceFormatsKHR(gpu_, surface_, &formatCount, nullptr);
    if (formatCount == 0) {
        setStatus("The Vulkan surface did not report a display format");
        return false;
    }
    std::vector<VkSurfaceFormatKHR> formats(formatCount);
    vkGetPhysicalDeviceSurfaceFormatsKHR(gpu_, surface_, &formatCount, formats.data());
    VkSurfaceFormatKHR chosen = formats.front();
    for (const auto preferred : {VK_FORMAT_R8G8B8A8_UNORM, VK_FORMAT_B8G8R8A8_UNORM,
                                  VK_FORMAT_R8G8B8A8_SRGB, VK_FORMAT_B8G8R8A8_SRGB}) {
        auto match = std::find_if(formats.begin(), formats.end(), [preferred](const auto &entry) { return entry.format == preferred; });
        if (match != formats.end()) { chosen = *match; break; }
    }
    swapFormat_ = chosen.format;
    if (capabilities.currentExtent.width != UINT32_MAX) {
        swapExtent_ = capabilities.currentExtent;
    } else {
        swapExtent_.width = std::clamp(static_cast<uint32_t>(requestedWidth_.load()), capabilities.minImageExtent.width, capabilities.maxImageExtent.width);
        swapExtent_.height = std::clamp(static_cast<uint32_t>(requestedHeight_.load()), capabilities.minImageExtent.height, capabilities.maxImageExtent.height);
    }
    uint32_t imageCount = capabilities.minImageCount + 1;
    if (capabilities.maxImageCount > 0) imageCount = std::min(imageCount, capabilities.maxImageCount);
    VkSwapchainCreateInfoKHR createInfo{VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR};
    createInfo.surface = surface_;
    createInfo.minImageCount = imageCount;
    createInfo.imageFormat = chosen.format;
    createInfo.imageColorSpace = chosen.colorSpace;
    createInfo.imageExtent = swapExtent_;
    createInfo.imageArrayLayers = 1;
    createInfo.imageUsage = VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    createInfo.imageSharingMode = VK_SHARING_MODE_EXCLUSIVE;
    createInfo.preTransform = (capabilities.supportedTransforms & VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR)
        ? VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR : capabilities.currentTransform;
    createInfo.compositeAlpha = chooseCompositeAlpha(capabilities.supportedCompositeAlpha);
    createInfo.presentMode = VK_PRESENT_MODE_FIFO_KHR;
    createInfo.clipped = VK_TRUE;
    createInfo.oldSwapchain = swapchain_;
    VkSwapchainKHR next = VK_NULL_HANDLE;
    result = vkCreateSwapchainKHR(device_, &createInfo, nullptr, &next);
    if (result != VK_SUCCESS) {
        setStatus("Xbox Vulkan swapchain creation failed (" + std::to_string(result) + ")");
        return false;
    }
    if (swapchain_) vkDestroySwapchainKHR(device_, swapchain_, nullptr);
    swapchain_ = next;
    uint32_t actualCount = 0;
    vkGetSwapchainImagesKHR(device_, swapchain_, &actualCount, nullptr);
    swapImages_.resize(actualCount);
    vkGetSwapchainImagesKHR(device_, swapchain_, &actualCount, swapImages_.data());
    swapLayouts_.assign(actualCount, VK_IMAGE_LAYOUT_UNDEFINED);
    requestedWidth_.store(static_cast<int>(swapExtent_.width));
    requestedHeight_.store(static_cast<int>(swapExtent_.height));
    recreatePending_.store(false);
    return true;
}

bool Engine::recreateIfNeeded() {
    if (!swapchain_) return createSwapchain();
    const auto width = requestedWidth_.load();
    const auto height = requestedHeight_.load();
    if (!recreatePending_.load() && static_cast<uint32_t>(std::max(1, width)) == swapExtent_.width &&
        static_cast<uint32_t>(std::max(1, height)) == swapExtent_.height) return true;
    vkDeviceWaitIdle(device_);
    return createSwapchain();
}

bool Engine::present(bool hasFrame, unsigned width, unsigned height) {
    if (!swapchain_ || swapImages_.empty()) return false;
    uint32_t imageIndex = activeSwapIndex_.load();
    if (imageIndex >= swapImages_.size()) return false;
    VkResult result = vkResetCommandBuffer(commandBuffer_, 0);
    if (result != VK_SUCCESS) return false;
    VkCommandBufferBeginInfo beginInfo{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    beginInfo.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    if (vkBeginCommandBuffer(commandBuffer_, &beginInfo) != VK_SUCCESS) return false;

    VkImage target = swapImages_[imageIndex];
    VkImageMemoryBarrier targetToTransfer{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    targetToTransfer.srcAccessMask = 0;
    targetToTransfer.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    targetToTransfer.oldLayout = swapLayouts_[imageIndex];
    targetToTransfer.newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    targetToTransfer.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    targetToTransfer.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    targetToTransfer.image = target;
    targetToTransfer.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    targetToTransfer.subresourceRange.levelCount = 1;
    targetToTransfer.subresourceRange.layerCount = 1;
    vkCmdPipelineBarrier(commandBuffer_, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                         0, nullptr, 0, nullptr, 1, &targetToTransfer);
    const VkClearColorValue black{{0.0f, 0.0f, 0.0f, 1.0f}};
    VkImageSubresourceRange range{};
    range.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    range.levelCount = 1;
    range.layerCount = 1;
    vkCmdClearColorImage(commandBuffer_, target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &black, 1, &range);

    VkImage source = VK_NULL_HANDLE;
    VkImageLayout sourceLayout = VK_IMAGE_LAYOUT_GENERAL;
    std::vector<VkSemaphore> waitSemaphores;
    std::vector<VkCommandBuffer> commands;
    VkSemaphore coreSignal = VK_NULL_HANDLE;
    {
        std::lock_guard<std::mutex> lock(frameMutex_);
        if (hasFrame && newImage_) {
            source = coreImage_;
            sourceLayout = coreImageLayout_;
        } else if (!hasFrame) {
            source = coreImage_;
            sourceLayout = coreImageLayout_;
        }
        waitSemaphores = coreWaitSemaphores_;
        commands = coreCommandBuffers_;
        coreSignal = coreSignalSemaphore_;
        coreWaitSemaphores_.clear();
        coreCommandBuffers_.clear();
        coreSignalSemaphore_ = VK_NULL_HANDLE;
        newImage_ = false;
    }
    if (source != VK_NULL_HANDLE && width > 0 && height > 0) {
        VkImageMemoryBarrier sourceToTransfer{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
        sourceToTransfer.srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT;
        sourceToTransfer.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
        sourceToTransfer.oldLayout = sourceLayout;
        sourceToTransfer.newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
        sourceToTransfer.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        sourceToTransfer.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        sourceToTransfer.image = source;
        sourceToTransfer.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        sourceToTransfer.subresourceRange.levelCount = 1;
        sourceToTransfer.subresourceRange.layerCount = 1;
        vkCmdPipelineBarrier(commandBuffer_, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                             0, nullptr, 0, nullptr, 1, &sourceToTransfer);

        const float sourceAspect = static_cast<float>(width) / static_cast<float>(height);
        const float targetAspect = static_cast<float>(swapExtent_.width) / static_cast<float>(swapExtent_.height);
        int32_t dstWidth = static_cast<int32_t>(swapExtent_.width);
        int32_t dstHeight = static_cast<int32_t>(swapExtent_.height);
        if (sourceAspect > targetAspect) dstHeight = static_cast<int32_t>(swapExtent_.width / sourceAspect);
        else dstWidth = static_cast<int32_t>(swapExtent_.height * sourceAspect);
        const int32_t offsetX = (static_cast<int32_t>(swapExtent_.width) - dstWidth) / 2;
        const int32_t offsetY = (static_cast<int32_t>(swapExtent_.height) - dstHeight) / 2;
        VkImageBlit blit{};
        blit.srcSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        blit.srcSubresource.layerCount = 1;
        blit.srcOffsets[1] = {static_cast<int32_t>(width), static_cast<int32_t>(height), 1};
        blit.dstSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        blit.dstSubresource.layerCount = 1;
        blit.dstOffsets[0] = {offsetX, offsetY, 0};
        blit.dstOffsets[1] = {offsetX + dstWidth, offsetY + dstHeight, 1};
        vkCmdBlitImage(commandBuffer_, source, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                       target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &blit, VK_FILTER_LINEAR);

        VkImageMemoryBarrier sourceBack{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
        sourceBack.srcAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
        sourceBack.dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
        sourceBack.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
        sourceBack.newLayout = sourceLayout;
        sourceBack.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        sourceBack.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        sourceBack.image = source;
        sourceBack.subresourceRange = sourceToTransfer.subresourceRange;
        vkCmdPipelineBarrier(commandBuffer_, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0,
                             0, nullptr, 0, nullptr, 1, &sourceBack);
    }
    VkImageMemoryBarrier targetToPresent{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    targetToPresent.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    targetToPresent.dstAccessMask = 0;
    targetToPresent.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    targetToPresent.newLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
    targetToPresent.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    targetToPresent.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    targetToPresent.image = target;
    targetToPresent.subresourceRange = range;
    vkCmdPipelineBarrier(commandBuffer_, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0,
                         0, nullptr, 0, nullptr, 1, &targetToPresent);
    if (vkEndCommandBuffer(commandBuffer_) != VK_SUCCESS) return false;

    std::vector<VkCommandBuffer> submitCommands;
    submitCommands.reserve(commands.size() + 1);
    submitCommands.insert(submitCommands.end(), commands.begin(), commands.end());
    submitCommands.push_back(commandBuffer_);
    std::vector<VkSemaphore> waits{acquireSemaphore_};
    for (const VkSemaphore semaphore : waitSemaphores) {
        if (semaphore != VK_NULL_HANDLE && std::find(waits.begin(), waits.end(), semaphore) == waits.end()) waits.push_back(semaphore);
    }
    std::vector<VkPipelineStageFlags> waitStages(waits.size(), VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
    std::vector<VkSemaphore> signals{presentSemaphore_};
    if (coreSignal && coreSignal != presentSemaphore_) signals.push_back(coreSignal);
    VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    submit.waitSemaphoreCount = static_cast<uint32_t>(waits.size());
    submit.pWaitSemaphores = waits.data();
    submit.pWaitDstStageMask = waitStages.data();
    submit.commandBufferCount = static_cast<uint32_t>(submitCommands.size());
    submit.pCommandBuffers = submitCommands.data();
    submit.signalSemaphoreCount = static_cast<uint32_t>(signals.size());
    submit.pSignalSemaphores = signals.data();
    VkPresentInfoKHR presentInfo{VK_STRUCTURE_TYPE_PRESENT_INFO_KHR};
    presentInfo.waitSemaphoreCount = 1;
    presentInfo.pWaitSemaphores = &presentSemaphore_;
    presentInfo.swapchainCount = 1;
    presentInfo.pSwapchains = &swapchain_;
    presentInfo.pImageIndices = &imageIndex;
    {
        std::lock_guard<std::mutex> lock(queueMutex_);
        vkResetFences(device_, 1, &frameFence_);
        result = vkQueueSubmit(queue_, 1, &submit, frameFence_);
        if (result == VK_SUCCESS) result = vkQueuePresentKHR(presentQueue_, &presentInfo);
    }
    if (result != VK_SUCCESS && result != VK_SUBOPTIMAL_KHR && result != VK_ERROR_OUT_OF_DATE_KHR) {
        setStatus("Xbox Vulkan frame submission failed (" + std::to_string(result) + ")");
        stop_.store(true);
        return false;
    }
    if (result == VK_ERROR_OUT_OF_DATE_KHR) recreatePending_.store(true);
    swapLayouts_[imageIndex] = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
    frameReady_.store(true);
    return true;
}

void Engine::releaseVulkan() {
    if (contextReady_ && hwRender_.context_destroy) hwRender_.context_destroy();
    contextReady_ = false;
    if (device_) {
        vkDeviceWaitIdle(device_);
        if (frameFence_) vkDestroyFence(device_, frameFence_, nullptr);
        if (presentSemaphore_) vkDestroySemaphore(device_, presentSemaphore_, nullptr);
        if (acquireSemaphore_) vkDestroySemaphore(device_, acquireSemaphore_, nullptr);
        if (commandPool_) vkDestroyCommandPool(device_, commandPool_, nullptr);
        if (swapchain_) vkDestroySwapchainKHR(device_, swapchain_, nullptr);
        vkDestroyDevice(device_, nullptr);
    }
    frameFence_ = VK_NULL_HANDLE;
    presentSemaphore_ = VK_NULL_HANDLE;
    acquireSemaphore_ = VK_NULL_HANDLE;
    commandPool_ = VK_NULL_HANDLE;
    commandBuffer_ = VK_NULL_HANDLE;
    swapchain_ = VK_NULL_HANDLE;
    device_ = VK_NULL_HANDLE;
    if (surface_ && instance_) vkDestroySurfaceKHR(instance_, surface_, nullptr);
    if (instance_) vkDestroyInstance(instance_, nullptr);
    surface_ = VK_NULL_HANDLE;
    instance_ = VK_NULL_HANDLE;
}

void Engine::runWorker() {
    requestedWidth_.store(ANativeWindow_getWidth(window_));
    requestedHeight_.store(ANativeWindow_getHeight(window_));
    auto nextFrame = std::chrono::steady_clock::now();
    g_engine.store(this);
    setStatus("Loading xemu core…");
    if (!loadCore()) goto finish;
    api_.set_environment(&Engine::environment);
    api_.set_video_refresh(&Engine::video);
    api_.set_audio_sample(&Engine::audioSample);
    api_.set_audio_sample_batch(&Engine::audioBatch);
    api_.set_input_poll(&Engine::inputPoll);
    api_.set_input_state(&Engine::inputState);
    api_.init();
    coreInitialized_ = true;
    api_.set_controller_port_device = reinterpret_cast<decltype(api_.set_controller_port_device)>(dlsym(core_, "retro_set_controller_port_device"));
    if (api_.set_controller_port_device) {
        api_.set_controller_port_device(0, RETRO_DEVICE_JOYPAD);
        LOGI("Connected an Xbox joypad to libretro port 0");
    }
    startAudio();
    {
        retro_game_info game{};
        if (!gamePath_.empty()) game.path = gamePath_.c_str();
        if (!api_.load_game(gamePath_.empty() ? nullptr : &game)) {
            setStatus("xemu could not load this Xbox XISO image");
            goto finish;
        }
        gameLoaded_ = true;
    }
    setStatus("Starting Xbox Vulkan renderer…");
    if (!initializeVulkan()) goto finish;
    setStatus("Xbox system is running");
    while (!stop_.load()) {
        if (paused_.load()) {
            nextFrame = std::chrono::steady_clock::now();
            std::this_thread::sleep_for(std::chrono::milliseconds(8));
            continue;
        }
        const double fps = std::clamp(frameRate_.load(), 40.0, 120.0);
        const auto framePeriod = std::chrono::duration_cast<std::chrono::steady_clock::duration>(std::chrono::duration<double>(1.0 / fps));
        nextFrame += framePeriod;
        if (!recreateIfNeeded()) {
            std::this_thread::sleep_for(std::chrono::milliseconds(100));
            nextFrame = std::chrono::steady_clock::now();
            continue;
        }
        if (vkWaitForFences(device_, 1, &frameFence_, VK_TRUE, UINT64_MAX) != VK_SUCCESS) break;
        uint32_t imageIndex = 0;
        VkResult acquire = vkAcquireNextImageKHR(device_, swapchain_, UINT64_MAX, acquireSemaphore_, VK_NULL_HANDLE, &imageIndex);
        if (acquire == VK_ERROR_OUT_OF_DATE_KHR) {
            recreatePending_.store(true);
            continue;
        }
        if (acquire != VK_SUCCESS && acquire != VK_SUBOPTIMAL_KHR) {
            setStatus("Could not acquire an Xbox display frame (" + std::to_string(acquire) + ")");
            break;
        }
        activeSwapIndex_.store(imageIndex);
        frameReady_.store(false);
        api_.run();
        if (!frameReady_.load()) present(false, swapExtent_.width, swapExtent_.height);
        const auto now = std::chrono::steady_clock::now();
        if (now < nextFrame) std::this_thread::sleep_until(nextFrame);
        else nextFrame = now;
    }
finish:
    if (gameLoaded_ && api_.unload_game) {
        if (contextReady_ && hwRender_.context_destroy) hwRender_.context_destroy();
        contextReady_ = false;
        api_.unload_game();
        gameLoaded_ = false;
    }
    if (coreInitialized_ && api_.deinit) {
        api_.deinit();
        coreInitialized_ = false;
    }
    stopAudio();
    releaseVulkan();
    // Keep xemu mapped for this process. The core registers pthread TLS
    // destructors; dlclose before the worker thread exits leaves those
    // callbacks pointing into an unmapped library on Android.
    core_ = nullptr;
    g_engine.store(nullptr);
    if (!stop_.load()) LOGE("xemu frontend worker exited before the user stopped it");
}

bool Engine::environment(unsigned command, void *data) {
    Engine *self = g_engine.load();
    if (!self) return false;
    const auto storeOption = [self](const char *key, const char *value) {
        if (!key || !value) return;
        self->options_[key] = value;
        // MuMu's translated x87 fast path drops Halo's campaign geometry.
        // Use xemu's accurate FPU path so the level is drawn on Android.
        if (std::strcmp(key, "xemu_hard_fpu") == 0) {
            self->options_[key] = "disabled";
        }
    };
    switch (command) {
        case RETRO_ENVIRONMENT_GET_LOG_INTERFACE: {
            auto *log = static_cast<retro_log_callback *>(data);
            log->log = &Engine::log;
            return true;
        }
        case RETRO_ENVIRONMENT_GET_SYSTEM_DIRECTORY:
            *static_cast<const char **>(data) = self->systemPath_.c_str();
            return true;
        case RETRO_ENVIRONMENT_GET_SAVE_DIRECTORY:
            *static_cast<const char **>(data) = self->systemPath_.c_str();
            return true;
        case RETRO_ENVIRONMENT_GET_LANGUAGE:
            *static_cast<unsigned *>(data) = RETRO_LANGUAGE_ENGLISH;
            return true;
        case RETRO_ENVIRONMENT_GET_CORE_OPTIONS_VERSION:
            *static_cast<unsigned *>(data) = 2;
            return true;
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_V2_INTL: {
            auto *intl = static_cast<retro_core_options_v2_intl *>(data);
            const auto *options = intl ? intl->us : nullptr;
            if (options && options->definitions) {
                for (const auto *definition = options->definitions; definition->key; ++definition) {
                    const char *value = definition->default_value;
                    if (!value) value = definition->values[0].value;
                    storeOption(definition->key, value);
                }
            }
            return true;
        }
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_V2: {
            auto *options = static_cast<retro_core_options_v2 *>(data);
            if (options && options->definitions) {
                for (const auto *definition = options->definitions; definition->key; ++definition) {
                    const char *value = definition->default_value;
                    if (!value) value = definition->values[0].value;
                    storeOption(definition->key, value);
                }
            }
            return true;
        }
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_INTL: {
            auto *intl = static_cast<retro_core_options_intl *>(data);
            const auto *definitions = intl ? intl->us : nullptr;
            if (definitions) for (const auto *definition = definitions; definition->key; ++definition) {
                storeOption(definition->key, definition->values[0].value);
            }
            return true;
        }
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS: {
            auto *definitions = static_cast<retro_core_option_definition *>(data);
            if (definitions) for (const auto *definition = definitions; definition->key; ++definition) {
                if (definition->default_value) storeOption(definition->key, definition->default_value);
                else storeOption(definition->key, definition->values[0].value);
            }
            return true;
        }
        case RETRO_ENVIRONMENT_GET_VARIABLE: {
            auto *variable = static_cast<retro_variable *>(data);
            const auto found = self->options_.find(variable->key ? variable->key : "");
            variable->value = found == self->options_.end() ? nullptr : found->second.c_str();
            return variable->value != nullptr;
        }
        case RETRO_ENVIRONMENT_GET_VARIABLE_UPDATE:
            *static_cast<bool *>(data) = false;
            return true;
        case RETRO_ENVIRONMENT_GET_PREFERRED_HW_RENDER:
            *static_cast<unsigned *>(data) = RETRO_HW_CONTEXT_VULKAN;
            return true;
        case RETRO_ENVIRONMENT_SET_HW_RENDER: {
            auto *render = static_cast<retro_hw_render_callback *>(data);
            if (render->context_type != RETRO_HW_CONTEXT_VULKAN) return false;
            self->hwRender_ = *render;
            return true;
        }
        case RETRO_ENVIRONMENT_SET_HW_RENDER_CONTEXT_NEGOTIATION_INTERFACE:
            self->negotiation_ = static_cast<retro_hw_render_context_negotiation_interface_vulkan *>(data);
            return self->negotiation_ != nullptr;
        case RETRO_ENVIRONMENT_SET_ROTATION: {
            const unsigned rotation = data ? (*static_cast<const unsigned *>(data) & 3u) : 0u;
            self->rotation_.store(rotation);
            LOGI("Core requested video rotation %u (counter-clockwise quarter turns)", rotation);
            return true;
        }
        case RETRO_ENVIRONMENT_GET_HW_RENDER_INTERFACE:
            if (!self->device_) return false;
            *static_cast<retro_hw_render_interface **>(data) = reinterpret_cast<retro_hw_render_interface *>(&self->vulkanInterface_);
            return true;
        case RETRO_ENVIRONMENT_SET_SUPPORT_NO_GAME:
        case RETRO_ENVIRONMENT_SET_INPUT_DESCRIPTORS:
        case RETRO_ENVIRONMENT_SET_CONTROLLER_INFO:
        case RETRO_ENVIRONMENT_SET_PIXEL_FORMAT:
        case RETRO_ENVIRONMENT_SET_GEOMETRY:
            return true;
        case RETRO_ENVIRONMENT_SET_SYSTEM_AV_INFO:
            if (data) {
                const auto *av = static_cast<retro_system_av_info *>(data);
                if (av->timing.fps > 0.0) self->frameRate_.store(av->timing.fps);
            }
            return true;
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_DISPLAY:
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_UPDATE_DISPLAY_CALLBACK:
            return true;
        case RETRO_ENVIRONMENT_GET_INPUT_BITMASKS:
            if (data) *static_cast<bool *>(data) = true;
            return true;
        case RETRO_ENVIRONMENT_GET_RUMBLE_INTERFACE: {
            auto *rumble = static_cast<retro_rumble_interface *>(data);
            rumble->set_rumble_state = &Engine::rumble;
            return true;
        }
        case RETRO_ENVIRONMENT_SET_HW_SHARED_CONTEXT:
        case RETRO_ENVIRONMENT_GET_VFS_INTERFACE:
        case RETRO_ENVIRONMENT_SET_AUDIO_CALLBACK:
            return false;
        default:
            return false;
    }
}

void Engine::video(const void *data, unsigned width, unsigned height, size_t) {
    Engine *self = g_engine.load();
    if (!self || !self->device_) return;
    const bool valid = data == RETRO_HW_FRAME_BUFFER_VALID;
    if (self->present(valid, width, height)) self->frameReady_.store(true);
}

int16_t Engine::inputState(unsigned port, unsigned device, unsigned index, unsigned id) {
    Engine *self = g_engine.load();
    if (!self || port != 0) return 0;
    if (device == RETRO_DEVICE_JOYPAD && index == 0) {
        const uint32_t buttons = self->buttons_.load();
        if (id == RETRO_DEVICE_ID_JOYPAD_MASK) return static_cast<int16_t>(buttons);
        if (id < 16) {
            const bool pressed = (buttons & (1u << id)) != 0;
            return pressed ? 1 : 0;
        }
    }
    if (device == RETRO_DEVICE_ANALOG && index < 2 && id < 2) {
        const float value = self->axes_[static_cast<size_t>(index) * 2 + id].load();
        return static_cast<int16_t>(std::lround(value * 32767.0f));
    }
    return 0;
}

void Engine::log(enum retro_log_level level, const char *format, ...) {
    va_list args;
    va_start(args, format);
    const int priority = level == RETRO_LOG_ERROR ? ANDROID_LOG_ERROR : level == RETRO_LOG_WARN ? ANDROID_LOG_WARN : ANDROID_LOG_INFO;
    __android_log_vprint(priority, kTag, format, args);
    va_end(args);
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_dev_arcshell_standalone_XboxVulkanBridge_nativeCreate(JNIEnv *env, jclass, jobject surface,
                                                           jstring corePath, jstring systemPath, jstring gamePath) {
    ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
    if (!window) return 0;
    const char *coreChars = env->GetStringUTFChars(corePath, nullptr);
    const char *systemChars = env->GetStringUTFChars(systemPath, nullptr);
    const char *gameChars = env->GetStringUTFChars(gamePath, nullptr);
    auto *engine = new Engine(window, coreChars ? coreChars : "", systemChars ? systemChars : "", gameChars ? gameChars : "");
    if (coreChars) env->ReleaseStringUTFChars(corePath, coreChars);
    if (systemChars) env->ReleaseStringUTFChars(systemPath, systemChars);
    if (gameChars) env->ReleaseStringUTFChars(gamePath, gameChars);
    engine->start();
    return reinterpret_cast<jlong>(engine);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_arcshell_standalone_XboxVulkanBridge_nativePause(JNIEnv *, jclass, jlong handle, jboolean paused) {
    if (auto *engine = reinterpret_cast<Engine *>(handle)) engine->pause(paused == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_arcshell_standalone_XboxVulkanBridge_nativeResize(JNIEnv *, jclass, jlong handle, jint width, jint height) {
    if (auto *engine = reinterpret_cast<Engine *>(handle)) engine->resize(width, height);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_arcshell_standalone_XboxVulkanBridge_nativeButton(JNIEnv *, jclass, jlong handle, jint id, jboolean down) {
    if (auto *engine = reinterpret_cast<Engine *>(handle)) engine->button(id, down == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_arcshell_standalone_XboxVulkanBridge_nativeAxis(JNIEnv *, jclass, jlong handle, jint index, jfloat x, jfloat y) {
    if (auto *engine = reinterpret_cast<Engine *>(handle)) engine->axis(index, x, y);
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_arcshell_standalone_XboxVulkanBridge_nativeStatus(JNIEnv *env, jclass, jlong handle) {
    auto *engine = reinterpret_cast<Engine *>(handle);
    const std::string value = engine ? engine->status() : "Xbox renderer is closed";
    return env->NewStringUTF(value.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_dev_arcshell_standalone_XboxVulkanBridge_nativeDestroy(JNIEnv *, jclass, jlong handle) {
    delete reinterpret_cast<Engine *>(handle);
}
