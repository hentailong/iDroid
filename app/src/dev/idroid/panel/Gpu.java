// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.provider.OpenableColumns;
import android.util.Log;
import android.view.Display;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * Hardware rendering (gpu/README.md): the GPU's host, a process of this app beside iOS's.
 * The package carries it as three native libraries, the one place an app may execute a
 * file from: libgpuhost.so (gpu-host), libreims_vgpu.so (the library it holds the device
 * of) and libreims_vgpu_compile.so (the library's shader compile helper). iOS's side, the
 * Metal bundle, is among the package's assets and goes into the root at every boot, so
 * the two ends are always of one build.
 */
final class Gpu {
    private static final String TAG = "iDroid";
    // Abstract socket names are shared with other boots, including hosts started by run-as.
    // Never reuse a name across launches, even when retrying the same device and driver.
    static String newSocket(boolean probe) {
        return (probe ? "@dev.idroid.panel.gpu-probe." : "@dev.idroid.panel.gpu.") + UUID.randomUUID();
    }

    /** The Metal bundle: the phone's, the watch's, and macOS's (Contents/MacOS layout). */
    private static final String BUNDLE = "assets/gpu/reims-graphics.bundle/";
    private static final String WATCH_BUNDLE = "assets/gpu-watch/reims-graphics.bundle/";
    private static final String MAC_BUNDLE = "assets/gpu-mac/reims-graphics.bundle/";
    /** The GPU's host, as the package carries it. */
    static final String HOST = "libgpuhost.so";
    static final String[] PROGRAMS = {HOST, "libreims_vgpu_compile.so", "libidroidrelay.so"};

    private Gpu() { }

    // The host and its Vulkan library need pthread_cond_clockwait and memfd_create.
    static boolean supportsHost() {
        return Build.VERSION.SDK_INT >= 30;
    }

    /**
     * Mesa's Turnip (Adreno) and PanVK (ARM Mali Bifrost/Valhall over mali_kbase) and what loads
     * them (libidroid_vulkan.so + libadrenotools via gpu-host --driver), where the device's own
     * driver is below metal2vulkan's floor.
     */
    static final String TURNIP = "libvulkan_freedreno.so";
    static final String PANVK = "libvulkan_panfrost.so";
    private static final String SHIM = "libidroid_vulkan.so";
    /** 自定义驱动统一使用固定文件名，避免文件选择器返回的名字改变动态加载命令。 */
    private static final String CUSTOM_DRIVER_FILE = "libvulkan_custom.so";
    /** 兼容早期测试包已经导入的文件，正式导入始终写入 CUSTOM_DRIVER_FILE。 */
    private static final String LEGACY_CUSTOM_DRIVER_FILE = "libvulkan_local.so";
    /** 自定义驱动的显示名称只用于设置页和诊断，真正加载使用上面的固定文件名。 */
    private static final String CUSTOM_DRIVER_NAME = "gpu_custom_driver_name";
    /** 兼容早期测试包保存的显示名称。 */
    private static final String LEGACY_CUSTOM_DRIVER_NAME = "gpu_local_driver_name";
    /** 新导入驱动使用唯一文件名，允许多个版本同时保存在应用私有目录。 */
    private static final String CUSTOM_DRIVER_PREFIX = "custom-";
    /** 当前自定义驱动的文件名，列表中的其它驱动可以通过设置页切换。 */
    private static final String CUSTOM_DRIVER_ACTIVE = "gpu_custom_driver_active";
    /** 每个自定义驱动的显示名称按文件名单独保存。 */
    private static final String CUSTOM_DRIVER_NAME_PREFIX = "gpu_custom_driver_name:";
    /** 与 files/gpu-driver 启动记录分开，避免文件和目录同名造成导入失败。 */
    private static final String CUSTOM_DRIVER_DIRECTORY = "custom-gpu-driver";
    /** 驱动通常只有几十 MB，给导入设置上限可避免误选大文件耗尽应用空间。 */
    private static final long MAX_CUSTOM_DRIVER_BYTES = 512L * 1024L * 1024L;
    /** Beside the root: the driver the last host that took a device had ("system", "turnip", "panvk", "custom"). */
    static final String DRIVER = "gpu-driver";

    enum Driver {
        SYSTEM("system", "the device's driver"),
        TURNIP("turnip", "Turnip"),
        PANVK("panvk", "PanVK"),
        // CUSTOM 不是 APK 预置库，而是用户导入后由同一个 Vulkan shim 加载的文件。
        CUSTOM("custom", "the custom driver");
        final String id, label;
        Driver(String id, String label) { this.id = id; this.label = label; }
    }

    enum DriverMode {
        AUTO(R.string.settings_gpu_driver_auto),
        TURNIP(R.string.settings_gpu_driver_turnip),
        PANVK(R.string.settings_gpu_driver_panvk),
        // 该选项始终出现在原有选择器中，便于用户先进入管理页完成首次导入。
        CUSTOM(R.string.settings_gpu_driver_custom),
        SYSTEM(R.string.settings_gpu_driver_system);

        private static final String PREF = "gpu_driver_mode";
        final int label;

        DriverMode(int label) {
            this.label = label;
        }

        static DriverMode current(Context c) {
            String saved = WatchSettings.string(c, PREF, AUTO.name());
            // 兼容早期测试版本使用的 LOCAL 名称，升级后统一显示为 CUSTOM。
            if ("LOCAL".equals(saved)) saved = CUSTOM.name();
            try { return valueOf(saved); }
            catch (IllegalArgumentException e) { return AUTO; }
        }

        void save(Context c) {
            c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putString(PREF, name()).apply();
        }
    }

    private static boolean prefersTurnipSoc() {
        if (android.os.Build.VERSION.SDK_INT < 31) return false;
        String soc = android.os.Build.SOC_MODEL;
        return "SM6475".equalsIgnoreCase(soc);
    }

    /**
     * Whether RenderBox GPU rendering (RB_DISABLE_GPU=0) is enabled by default for a boot attempt:
     * requires the full Vulkan runtime floor (not small-floor or the 1.3 adapter) on the device's
     * system driver with full compositor acceleration ({@link Probe#YES}). Bundled Mesa fallbacks
     * (Turnip, PanVK) and reduced-floor or apps-only modes keep RB_DISABLE_GPU=1 (Turnip SAFE on
     * Adreno 830 produces rendering corruption and excessive render-pass restarts). Overridable via
     * files/ikernel.args.
     */
    static boolean supportsRenderBoxGpu(Attempt a) {
        return a != null && !a.small && !a.adapt
                && a.driver == Driver.SYSTEM
                && a.probe == Probe.YES;
    }

    enum TurnipMode {
        SAFE(R.string.settings_turnip_safe, "TU_DEBUG=noubwc"),
        UBWC_HINT(R.string.settings_turnip_ubwc_hint, "TU_DEBUG=", "FD_DEV_FEATURES=enable_tp_ubwc_flag_hint=1"),
        UBWC(R.string.settings_turnip_ubwc, "TU_DEBUG="),
        SYSMEM(R.string.settings_turnip_sysmem, "TU_DEBUG=sysmem,noubwc");

        private static final String PREF = "turnip_mode";
        final int label;
        private final String[] env;

        TurnipMode(int label, String... env) {
            this.label = label;
            this.env = env;
        }

        static TurnipMode current(Context c) {
            String saved = WatchSettings.string(c, PREF, SAFE.name());
            try { return valueOf(saved); }
            catch (IllegalArgumentException e) { return SAFE; }
        }

        void save(Context c) {
            c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putString(PREF, name()).apply();
        }
    }

    /** One boot or probe uses the same policy for its identity, order and commands. */
    static final class DriverPolicy {
        final Device device;
        final DriverMode driver;
        final TurnipMode turnip;
        final boolean appsOnly;
        final File customDriver;

        DriverPolicy(Device device, DriverMode driver, TurnipMode turnip, boolean appsOnly) {
            this(device, driver, turnip, appsOnly, null);
        }

        DriverPolicy(Device device, DriverMode driver, TurnipMode turnip, boolean appsOnly,
                File customDriver) {
            this.device = device;
            this.driver = driver;
            this.turnip = turnip;
            this.appsOnly = appsOnly;
            this.customDriver = customDriver;
        }

        static DriverPolicy current(Context c, File home) {
            File custom = customDriver(c);
            DriverMode mode = DriverMode.current(c);
            // 即使尚未导入文件也保留 CUSTOM 偏好，让用户可以进入管理页完成首次导入。
            // 启动候选会跳过缺失文件，继续使用系统或预置驱动。
            return new DriverPolicy(Device.current(c), mode, TurnipMode.current(c), home, custom);
        }

        DriverPolicy(Device device, DriverMode driver, TurnipMode turnip, File home) {
            this(device, driver, turnip, device != Device.MAC && new File(home, "gpu-apps-only").exists(), null);
        }

        /** 测试和实际启动共用 apps-only 判断，同时携带应用私有目录中的自定义驱动。 */
        DriverPolicy(Device device, DriverMode driver, TurnipMode turnip, File home,
                File customDriver) {
            this(device, driver, turnip,
                    device != Device.MAC && new File(home, "gpu-apps-only").exists(), customDriver);
        }
    }

    /** The user's choice to have iOS drawn on the CPU where the GPU cannot draw for it. */
    private static final String CPU_PREF = "cpu_rendering";

    static boolean cpuChosen(Context c) {
        return WatchSettings.flag(c, CPU_PREF, false);
    }

    static void chooseCpu(Context c, boolean on) {
        c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putBoolean(CPU_PREF, on).apply();
    }

    /**
     * Drawn on the CPU iOS is slow, and where that was what a device got without asking, it
     * read as a bug of iDroid's. So a device whose GPU cannot draw for iOS is not supported:
     * the guide stops at its GPU step and a boot does not start (Kernel.boot), unless the
     * user chose CPU rendering there, told what to expect (SetupActivity.chooseCpu; Settings
     * turns it off again). For development an empty file no-gpu beside the root leaves the
     * GPU out on purpose.
     */
    static boolean cpuAllowed(Context c, File home) {
        return cpuChosen(c) || new File(home, "no-gpu").exists();
    }

    /**
     * Starts the host and returns ikernel's options for a boot that draws with it; none
     * where there is no host to start. See attempts() for driver and compositor selection.
     * `lighter`: the iPhone's picture where the CPU draws it (Probe.cpuRendering), the one a
     * host for the wallpapers alone is told of.
     */
    static List<String> start(Context c, File home, PhoneDisplay display, PhoneDisplay lighter, boolean enableCamera) {
        return start(c, home, display, lighter, enableCamera, null);
    }

    /**
     * Same as {@link #start(Context, File, PhoneDisplay, PhoneDisplay, boolean)}, running {@code beforeOptions}
     * (if non-null) before selecting the panel mode when it comes from the guest identity file
     * (iPad), and otherwise after gpu-host is listening and before inspecting root state
     * (wallpaper cache and camera provider) so guest preparation can overlap Vulkan startup.
     */
    static List<String> start(Context c, File home, PhoneDisplay display, PhoneDisplay lighter,
            boolean enableCamera, Runnable beforeOptions) {
        if (!supportsHost()) return Collections.emptyList();
        String libs = c.getApplicationInfo().nativeLibraryDir;
        File host = new File(libs, HOST);
        if (!host.exists() || new File(home, "no-gpu").exists()) return Collections.emptyList();
        File dir = new File(home, "gpu"), log = new File(home, "gpu-host.log");
        new File(dir, "tmp").mkdirs();
        try {
            DriverPolicy policy = DriverPolicy.current(c, home);
            Device device = policy.device;
            File bundleDst = new File(home, "root/System/Library/Extensions/reims-graphics.bundle");
            String bundleAsset = device == Device.WATCH ? WATCH_BUNDLE : device == Device.MAC ? MAC_BUNDLE : BUNDLE;
            if (device.tvos()) {
                if (!installTvBundle(c, new File(dir, "watch.bundle"), bundleDst)) return Collections.emptyList();
            } else if (!installBundle(c, bundleAsset, bundleDst)) {
                boolean hasMacBundle = device == Device.MAC
                        && new File(bundleDst, "Contents/MacOS/reims-graphics").exists();
                if (!hasMacBundle) return Collections.emptyList();
            }
            invalidateStaleCache(c, dir, host, bundleDst);
            // Inspect the previous boot's log before clearing it (preferTurnip).
            List<Attempt> order = attempts(c, home, policy);
            log.delete();
            boolean prepDone = false;
            if (beforeOptions != null && needsIdentityPanel(device, display)) {
                beforeOptions.run();
                prepDone = true;
            }
            boolean timedOut = false;
            for (Attempt a : order) {
                // The frames go to this app's window through the relay the package carries for a
                // host of another user (the development boot's), unless the host connects directly.
                // For debugging, a file gpu-host.args beside the root, one argument a line: the
                // host's options (-v, --trace: a line for each command buffer), after
                // the driver's, so that they can change them. Production boots omit -v.
                List<String> cmd = a.command(libs, host, policy.turnip, policy.customDriver);
                cmd.addAll(hostFlags(home));
                PhoneDisplay drawn = a.probe.cpuRendering() ? lighter : display;
                // The pictures are the guest's panel (--mode): the app lays the panel out by
                // them, and the identity says what the guest was told to draw. A watch's stay the
                // iPhone's, as its case is sized from the watch's own (PanelView, WatchCase).
                if (device == Device.MAC) {
                    int[] geom = Device.macPanelGeometry(c);
                    Collections.addAll(cmd, "--mode", geom[0] + "x" + geom[1]);
                } else if (drawn != null) {
                    Collections.addAll(cmd, "--mode", drawn.mode());
                } else if (device != Device.WATCH) {
                    int[] panel = panel(home);
                    if (panel != null)
                        Collections.addAll(cmd, "--mode", panel[0] + "x" + panel[1]);
                }
                if (a.probe != Probe.SERVICES) Collections.addAll(cmd, "--display", libs + "/libidroidrelay.so");
                String socket = newSocket(false);
                cmd.add(socket);
                long from = log.length();
                Process p = launch(cmd, dir, log, a.small);
                // It listens once it has its device: a moment where there is one.
                if (listens(p, log, from, socket)) {
                    Probe probe = a.effectiveProbe(policy.device, policy.appsOnly, log, from);
                    Log.i(TAG, "the GPU's host is up (" + a.name() + ", " + probe + ")");
                    remember(c, home, a, policy.driver, policy.customDriver, !timedOut);
                    if (beforeOptions != null && !prepDone) {
                        beforeOptions.run();
                        prepDone = true;
                    }
                    if (device == Device.PHONE || device == Device.PAD) {
                        try {
                            File root = new File(home, "root");
                            if (device == Device.PHONE && (probe == Probe.SERVICES || probe == Probe.APPS))
                                PosterCache.refresh(root);
                            else PosterCache.refreshEmpty(root);
                        } catch (IOException e) {
                            Log.w(TAG, "cannot refresh wallpaper thumbnails", e);
                        }
                    }
                    if (a.probe == Probe.SERVICES)
                        return serviceOptions(home, socket, true, device == Device.PHONE && enableCamera);
                    List<String> o = options(c, home, socket, device, a, enableCamera);
                    if (probe == Probe.APPS) Collections.addAll(o, "--gpu-not", "backboardd");
                    return o;
                }
                if (p.isAlive()) timedOut = true;
                boolean ended = end(p);
                Log.w(TAG, "the GPU's host did not start with " + a.name());
                // Avoid starting another host while a driver is still stuck.
                if (!ended) break;
            }
            Log.w(TAG, "GPU host did not start (see " + log + ")");
        } catch (IOException | InterruptedException e) {
            Log.w(TAG, "GPU host startup failed", e);
        }
        return Collections.emptyList();
    }

    static boolean needsIdentityPanel(Device device, PhoneDisplay display) {
        return device != Device.MAC && device != Device.WATCH && display == null;
    }

    private static boolean hasCameraProvider(File home) {
        return new File(home, "root/System/Library/MediaCapture/ISP.mediacapture").isFile();
    }

    static List<String> serviceOptions(File home, String socket, boolean restricted, boolean enableCamera) {
        List<String> options = new ArrayList<>();
        Collections.addAll(options, "--gpu", socket);
        // An earlier boot may have installed the ISP. Leave its files intact.
        // IOKit omits the camera if cameracaptured cannot use the GPU.
        boolean capture = enableCamera && hasCameraProvider(home);
        if (restricted) {
            Collections.addAll(options, "--gpu-only", "MercuryPosterExtension", "--gpu-only", "CollectionsPoster");
            if (capture) Collections.addAll(options, "--gpu-only", "cameracaptured");
        } else if (!capture) {
            Collections.addAll(options, "--gpu-not", "cameracaptured");
        }
        return options;
    }

    /**
     * EXPERIMENTAL: works through an experimental driver (e.g. PanVK on Mali).
     * APPS: for the apps alone, the window server compositing on the CPU.
     * SERVICES: built-in wallpapers (and camera on iPhone) use the GPU, the rest draws on the CPU.
     * REFUSED: all attempts reported missing capabilities. FAILED: the check was inconclusive.
     */
    enum Probe {
        YES, EXPERIMENTAL, APPS, SERVICES, NO_HOST, REFUSED, FAILED;

        // Accelerating these services does not change scrolling or app rendering.
        boolean cpuRendering() {
            return this == SERVICES || this == NO_HOST || this == REFUSED || this == FAILED;
        }

        // Only the probe describes device support. A failed boot can still pass this check.
        int message(Device device, boolean cpuAllowed) {
            switch (this) {
                case YES: return R.string.gpu_ok;
                case EXPERIMENTAL: return R.string.gpu_experimental;
                case APPS: return device == Device.WATCH ? R.string.gpu_apps : R.string.gpu_apps_device;
                case NO_HOST: return cpuAllowed ? R.string.gpu_no_host : R.string.gpu_required_build;
                case FAILED: return R.string.gpu_check_failed;
                case REFUSED: return cpuAllowed ? R.string.gpu_refused : R.string.gpu_unsupported;
                case SERVICES:
                    if (!cpuAllowed) return R.string.gpu_unsupported;
                    return device == Device.PAD ? R.string.gpu_pad_services : R.string.gpu_services;
                default: throw new AssertionError(this);
            }
        }
    }

    /**
     * Can this device's GPU draw for iOS? The host is started as a boot starts it (without
     * the display, on a socket of its own) and asked nothing: it listens once the library
     * has taken the device. With the device's driver, then bundled Mesa drivers where the
     * package carries them. Runs off the main thread. Setup and safe mode share a probe log,
     * so their checks must not interleave.
     */
    static synchronized Probe probe(Context c) {
        if (!supportsHost()) return Probe.NO_HOST;
        String libs = c.getApplicationInfo().nativeLibraryDir;
        File host = new File(libs, HOST);
        if (!host.exists()) return Probe.NO_HOST;
        File home = Kernel.home(c);
        File dir = new File(home, "gpu"), log = new File(home, "gpu-probe.log");
        new File(dir, "tmp").mkdirs();
        log.delete();
        DriverPolicy policy = DriverPolicy.current(c, home);
        List<Attempt> order = attempts(c, home, policy);
        boolean allRefused = !order.isEmpty();
        try {
            boolean timedOut = false;
            for (Attempt a : order) {
                List<String> cmd = a.command(libs, host, policy.turnip, policy.customDriver);
                String socket = newSocket(true);
                Collections.addAll(cmd, "-v", socket);
                long from = log.length();
                Process p = launch(cmd, dir, log, a.small);
                boolean up = listens(p, log, from, socket);
                if (!up && p.isAlive()) timedOut = true;
                boolean ended = end(p);
                if (up) {
                    remember(c, home, a, policy.driver, policy.customDriver, !timedOut);
                    return a.effectiveProbe(policy.device, policy.appsOnly, log, from);
                }
                if (!ended) return Probe.FAILED;
                if (timedOut || !missingCapabilities(log, from)) allRefused = false;
            }
            Log.w(TAG, "GPU check failed (see " + log + ")");
        } catch (IOException | InterruptedException e) {
            Log.w(TAG, "the GPU's host did not start", e);
            return Probe.FAILED;
        }
        return allRefused ? Probe.REFUSED : Probe.FAILED;
    }

    private static final String FLOOR = "the device is below the runtime floor: it lacks";
    private static final String FLOOR_ALT = "the device is below the runtime's floor: it lacks";

    static boolean missingCapabilities(File log, long from) {
        return says(log, from, FLOOR) || says(log, from, FLOOR_ALT);
    }

    /** The setup probe and the actual boot must agree about which processes can use Metal. */
    static final class Attempt {
        final Driver driver;
        final boolean small, adapt;
        final Probe probe;

        Attempt(Driver driver, boolean small, boolean adapt, Probe probe) {
            this.driver = driver;
            this.small = small;
            this.adapt = adapt;
            this.probe = probe;
        }

        // A phone's adapter that bridges ordered attachment access gives the iOS
        // compositor its blends: backboardd draws with the GPU too.
        Probe effectiveProbe(Device device, boolean appsOnly, File log, long from) {
            boolean full = probe == Probe.APPS && adapt && device == Device.PHONE
                    && !appsOnly
                    && says(log, from, "ordered attachment access bridged");
            return full ? Probe.YES : probe;
        }

        List<String> command(String libs, File host, TurnipMode turnip) {
            return command(libs, host, turnip, null);
        }

        /**
         * 组装一次 gpu-host 启动参数。自定义驱动必须传入已复制到应用目录的文件，
         * 这样 host 通过同一个 Vulkan shim 加载它，预置驱动的环境变量仍保持原样。
         */
        List<String> command(String libs, File host, TurnipMode turnip, File custom) {
            List<String> cmd = new ArrayList<>();
            cmd.add(host.getPath());
            cmd.addAll(driver(libs, driver, turnip, custom));
            if (adapt) cmd.add("--adapt");
            return cmd;
        }

        String name() {
            return driver.label + (adapt ? " through the 1.3 adapter" : "");
        }

        String mode() {
            return adapt ? "adapt" : small ? "small" : "";
        }
    }

    private static List<Attempt> attempts(Context c, File home, DriverPolicy policy) {
        boolean shim = new File(c.getApplicationInfo().nativeLibraryDir, SHIM).isFile();
        // 启动候选和本次探测必须使用同一个驱动文件快照。用户在探测期间切换列表项时，
        // 不能让新的偏好文件名污染当前进程的候选排序和结果记录。
        String currentStamp = stamp(c, policy.driver, policy.customDriver);
        List<String> saved = home != null
                ? Kernel.lines(new File(home, DRIVER))
                : Collections.emptyList();
        List<Attempt> order = attempts(policy.device, drivers(c, home, policy, saved, currentStamp),
                shim, policy.appsOnly, cpuAllowed(c, home));
        if (home != null)
            promoteRemembered(order, saved, currentStamp);
        return order;
    }

    /** Without the attempts that leave iOS drawn on the CPU (a host for the wallpapers alone), unless allowed. */
    static List<Attempt> attempts(Device device, List<Driver> drivers, boolean shim, boolean appsOnly, boolean cpu) {
        List<Attempt> order = attempts(device, drivers, shim, appsOnly);
        if (!cpu) order.removeIf(a -> a.probe.cpuRendering());
        return order;
    }

    static void promoteRemembered(List<Attempt> order, List<String> record, String currentStamp) {
        if (order.isEmpty() || record.size() < 3 || !currentStamp.equals(record.get(1))) return;
        String savedDriver = record.get(0), savedMode = record.get(2);
        if (savedMode.isEmpty() || !order.get(0).driver.id.equals(savedDriver)) return;
        for (int i = 1; i < order.size(); i++) {
            Attempt a = order.get(i);
            if (a.driver.id.equals(savedDriver) && a.mode().equals(savedMode)) {
                order.remove(i);
                order.add(0, a);
                return;
            }
        }
    }

    static List<Attempt> attempts(Device device, List<Driver> drivers, boolean shim, boolean appsOnly) {
        List<Attempt> order = new ArrayList<>();
        for (Driver driver : drivers) {
            Probe mode = driver == Driver.PANVK ? Probe.EXPERIMENTAL : Probe.YES;
            order.add(new Attempt(driver, false, false, appsOnly ? Probe.APPS : mode));
        }
        // A native Vulkan 1.3+ driver passes the unadapted small floor without the adapter
        // (BGR10_XR blends without dualSrcBlend fall back to shader blends, and options() caps
        // its refresh rate at 60 Hz). PanVK's small floor is the full-GPU attempt for a driver
        // that only lacks shaderOutputLayer or 1024-thread compute workgroups (e.g. Mali-G78).
        // Promote it ahead of the system small floor and adapter fallback only when PanVK
        // precedes System (explicit or remembered PanVK); explicit System and fresh Auto keep
        // the system adapter first.
        boolean panvkBeforeSystem = drivers.indexOf(Driver.PANVK) >= 0
                && drivers.indexOf(Driver.PANVK) < drivers.indexOf(Driver.SYSTEM);
        if (device != Device.WATCH) {
            for (Driver driver : drivers) {
                if (driver == Driver.SYSTEM && (device == Device.PHONE || device == Device.PAD))
                    order.add(new Attempt(Driver.SYSTEM, true, false, appsOnly ? Probe.APPS : Probe.YES));
                else if (driver == Driver.PANVK && panvkBeforeSystem)
                    order.add(new Attempt(driver, true, false, appsOnly ? Probe.APPS : Probe.EXPERIMENTAL));
            }
        }
        // Try the system driver with the 1.3 adapter for Vulkan 1.1/1.2 devices before
        // settling for lower-tier fallbacks. Start with apps only; the probe log says
        // whether the adapter can bridge ordered attachment access for the compositor.
        if (shim && device == Device.PHONE)
            order.add(new Attempt(Driver.SYSTEM, true, true, Probe.APPS));
        for (Driver driver : drivers) {
            if (device == Device.WATCH)
                order.add(new Attempt(driver, true, false, Probe.APPS));
            else if (driver == Driver.PANVK) {
                if (!panvkBeforeSystem)
                    order.add(new Attempt(driver, true, false, appsOnly ? Probe.APPS : Probe.EXPERIMENTAL));
            } else if (device == Device.PHONE && driver != Driver.SYSTEM)
                order.add(new Attempt(driver, true, false, Probe.SERVICES));
        }
        if (shim && device != Device.PHONE)
            order.add(new Attempt(Driver.SYSTEM, true, true, device == Device.MAC ? Probe.YES : Probe.APPS));
        return order;
    }

    private static boolean hasDriver(Context c, Driver drv) {
        if (drv == Driver.SYSTEM) return true;
        if (drv == Driver.CUSTOM) return customDriver(c) != null;
        File libs = new File(c.getApplicationInfo().nativeLibraryDir);
        if (!new File(libs, SHIM).exists()) return false;
        String lib = drv == Driver.PANVK ? PANVK : TURNIP;
        return new File(libs, lib).exists();
    }

    /** 返回应用私有目录中的全部自定义驱动，按最近导入时间从新到旧排列。 */
    static List<File> customDrivers(Context c) {
        File directory = new File(c.getFilesDir(), CUSTOM_DRIVER_DIRECTORY);
        File[] files = directory.listFiles(file -> file.isFile() && file.length() > 0
                && !file.getName().endsWith(".part")
                && (file.getName().startsWith(CUSTOM_DRIVER_PREFIX)
                || file.getName().equals(CUSTOM_DRIVER_FILE)
                || file.getName().equals(LEGACY_CUSTOM_DRIVER_FILE)));
        List<File> result = new ArrayList<>();
        if (files != null) Collections.addAll(result, files);
        Collections.sort(result, Comparator.comparingLong(File::lastModified).reversed()
                .thenComparing(File::getName));
        return result;
    }

    /** 返回当前选中的自定义驱动。没有选择记录时自动使用列表中的第一个驱动。 */
    private static File customDriver(Context c) {
        List<File> files = customDrivers(c);
        if (files.isEmpty()) return null;
        String active = WatchSettings.string(c, CUSTOM_DRIVER_ACTIVE, "");
        for (File file : files) if (file.getName().equals(active)) return file;
        return files.get(0);
    }

    /** 返回指定自定义驱动的显示名称，找不到名称时使用文件名。 */
    static String customDriverName(Context c, File file) {
        if (file == null || !file.isFile()) return "";
        String fallback = file.getName();
        String key = CUSTOM_DRIVER_NAME_PREFIX + file.getName();
        String name = WatchSettings.string(c, key, null);
        if (name == null && file.getName().equals(CUSTOM_DRIVER_FILE))
            name = WatchSettings.string(c, CUSTOM_DRIVER_NAME, null);
        if (name == null && file.getName().equals(LEGACY_CUSTOM_DRIVER_FILE))
            name = WatchSettings.string(c, LEGACY_CUSTOM_DRIVER_NAME, null);
        if (name == null || name.trim().isEmpty()) name = fallback;
        name = name.replace('\n', ' ').replace('\r', ' ').trim();
        return name.length() > 128 ? name.substring(0, 128) : name;
    }

    /** 当前选中的自定义驱动的显示名称。 */
    static String customDriverName(Context c) {
        return customDriverName(c, customDriver(c));
    }

    /** 当前列表中是否已经存在可用的自定义驱动。 */
    static boolean carriesCustomDriver(Context c) {
        return !customDrivers(c).isEmpty();
    }

    /** 返回当前选中的驱动文件名，供列表页标记选中项。 */
    static boolean isCustomDriverSelected(Context c, File file) {
        File active = customDriver(c);
        return active != null && file != null && active.equals(file);
    }

    /** 选择列表中的某个自定义驱动，实际加载在下一次 iOS 启动时发生。 */
    static void selectCustomDriver(Context c, File file) {
        if (file == null || !file.isFile()) return;
        c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit()
                .putString(CUSTOM_DRIVER_ACTIVE, file.getName()).apply();
    }

    /** 删除指定自定义驱动，删除当前驱动后自动选择列表中的下一个。 */
    static boolean removeCustomDriver(Context c, File file) {
        // 先解析当前驱动再删除文件。旧版本可能没有保存活动文件名，此时
        // customDriver() 会按列表顺序推导当前项，不能仅凭偏好为空就认为任意文件是当前项。
        File activeFile = customDriver(c);
        if (file == null || !file.isFile() || !file.delete()) return false;
        android.content.SharedPreferences prefs = c.getSharedPreferences("panel", Context.MODE_PRIVATE);
        boolean removedActive = activeFile != null && activeFile.equals(file);
        android.content.SharedPreferences.Editor edit = prefs.edit()
                .remove(CUSTOM_DRIVER_NAME_PREFIX + file.getName());
        List<File> remaining = customDrivers(c);
        if (removedActive) {
            if (remaining.isEmpty()) {
                edit.remove(CUSTOM_DRIVER_ACTIVE).remove(CUSTOM_DRIVER_NAME)
                        .putString(DriverMode.PREF, DriverMode.AUTO.name());
            } else {
                edit.putString(CUSTOM_DRIVER_ACTIVE, remaining.get(0).getName());
            }
        }
        edit.apply();
        return true;
    }

    /** 兼容旧调用方，删除当前选中的自定义驱动。 */
    static boolean removeCustomDriver(Context c) {
        return removeCustomDriver(c, customDriver(c));
    }

    /** 带 GPU host 和 Vulkan shim 的 APK 都能导入自定义驱动，即使没有打包 Mesa 驱动。 */
    static boolean driverSettingsAvailable(Context c) {
        if (!supportsHost()) return false;
        File libs = new File(c.getApplicationInfo().nativeLibraryDir);
        return new File(libs, HOST).isFile() && new File(libs, SHIM).isFile();
    }

    /**
     * 从 Android 文件选择器复制自定义驱动，并在替换前验证它是 arm64 ELF 文件。
     * 临时文件验证通过后才替换目标文件，避免应用被中断时留下半个驱动。
     */
    static void importCustomDriver(Context c, Uri source) throws IOException {
        if (source == null) throw new IOException("no driver file");
        File directory = new File(c.getFilesDir(), CUSTOM_DRIVER_DIRECTORY);
        if (!directory.exists() && !directory.mkdirs())
            throw new IOException("cannot create the driver directory");
        // 先固定导入前的活动文件。旧测试包没有活动文件偏好时，customDriver() 会按
        // 列表顺序推导当前项，导入新文件也必须继续保留这个选择，等待用户确认切换。
        File activeBeforeImport = customDriver(c);
        String id = CUSTOM_DRIVER_PREFIX + UUID.randomUUID().toString().replace("-", "") + ".so";
        File temporary = new File(directory, id + ".part");
        File target = new File(directory, id);
        boolean moved = false;
        try {
            try (InputStream in = c.getContentResolver().openInputStream(source)) {
                if (in == null) throw new IOException("cannot read the driver file");
                try (OutputStream out = new FileOutputStream(temporary)) {
                    byte[] buffer = new byte[64 * 1024];
                    long copied = 0;
                    for (int n; (n = in.read(buffer)) != -1; ) {
                        if (n <= 0) continue;
                        copied += n;
                        if (copied > MAX_CUSTOM_DRIVER_BYTES)
                            throw new IOException("the driver file is too large");
                        out.write(buffer, 0, n);
                    }
                    out.flush();
                }
            }
            validateCustomDriver(temporary);
            if (!temporary.setReadable(true, false) || !temporary.setExecutable(true, false))
                throw new IOException("cannot prepare the driver file");
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            moved = true;
            String name = displayName(c, source);
            if (name == null || name.length() == 0) name = CUSTOM_DRIVER_FILE;
            name = name.replace('\n', ' ').replace('\r', ' ').trim();
            if (name.length() == 0) name = CUSTOM_DRIVER_FILE;
            if (name.length() > 128) name = name.substring(0, 128);
            android.content.SharedPreferences.Editor edit =
                    c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit()
                    .putString(CUSTOM_DRIVER_NAME_PREFIX + target.getName(), name);
            // 首次导入时自动成为当前驱动。已有驱动时保留导入前的活动文件，避免旧版
            // 单驱动数据升级后导入第二个文件时按修改时间悄悄切换。
            if (activeBeforeImport == null)
                edit.putString(CUSTOM_DRIVER_ACTIVE, target.getName());
            else
                edit.putString(CUSTOM_DRIVER_ACTIVE, activeBeforeImport.getName());
            edit.apply();
        } finally {
            // 失败时清理临时文件，下一次导入不会误读上一次未完成的内容。
            if (!moved) temporary.delete();
        }
    }

    /** 检查 ELF 魔数、64 位类别和 AArch64 机器类型，阻止无法被当前 host 加载的文件。 */
    static void validateCustomDriver(File file) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            byte[] header = new byte[20];
            if (in.read(header) != header.length
                    || (header[0] & 0xff) != 0x7f || header[1] != 'E'
                    || header[2] != 'L' || header[3] != 'F'
                    || header[4] != 2 || header[5] != 1
                    || (header[18] & 0xff) != 0xb7 || header[19] != 0)
                throw new IOException("the driver is not a 64-bit ARM ELF library");
        }
    }

    /** 从内容提供者读取名称，仅用于界面显示，不参与实际加载路径。 */
    private static String displayName(Context c, Uri source) {
        if ("file".equals(source.getScheme())) {
            String path = source.getLastPathSegment();
            return path == null ? null : new File(path).getName();
        }
        try (Cursor cursor = c.getContentResolver().query(source,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                String name = cursor.getString(0);
                return name == null ? null : new File(name).getName();
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot read the custom driver name", e);
        }
        return null;
    }

    /** ARM Mali's kbase kernel interface, the node PanVK loads against; no SoC name needed. */
    static boolean hasMaliKbase() {
        return new File("/dev/mali0").exists() || new File("/dev/mali").exists();
    }

    /** The driver choices this package carries, in the order Settings offers them. */
    static List<DriverMode> driverModes(Context c) {
        List<DriverMode> modes = new ArrayList<>();
        modes.add(DriverMode.AUTO);
        if (hasDriver(c, Driver.TURNIP)) modes.add(DriverMode.TURNIP);
        if (hasDriver(c, Driver.PANVK)) modes.add(DriverMode.PANVK);
        modes.add(DriverMode.SYSTEM);
        // 自定义驱动始终出现在选择器中，便于首次选择后进入管理页导入文件。
        if (driverSettingsAvailable(c)) modes.add(DriverMode.CUSTOM);
        return modes;
    }

    static boolean carriesBundledDriver(Context c) {
        return hasDriver(c, Driver.TURNIP) || hasDriver(c, Driver.PANVK)
                || hasDriver(c, Driver.CUSTOM);
    }

    /**
     * The drivers to try, in order. On a first boot or after the package, system or driver mode
     * changes, Auto tries the device's own driver first, so a usable system driver is not passed
     * over for PanVK; PanVK is offered only where Mali's kbase exists or where the user chose it.
     * Turnip is preferred on the SoC named in preferTurnipSoc, and whichever driver last took
     * the device (with this package, system and driver mode) goes first, PanVK included.
     */
    private static List<Driver> drivers(Context c, File home, DriverPolicy policy,
                                        List<String> saved, String currentStamp) {
        List<Driver> available = new ArrayList<>();
        available.add(Driver.SYSTEM);
        if (hasDriver(c, Driver.TURNIP)) available.add(Driver.TURNIP);
        DriverMode pref = policy.driver;
        if (includePanvk(hasDriver(c, Driver.PANVK), hasMaliKbase(), pref))
            available.add(Driver.PANVK);
        // 自定义驱动只在用户明确选择 CUSTOM 时加入候选，避免 Auto 因为曾经导入过
        // 一个实验性文件而改变默认启动行为。
        // 应用更新后即使保留了导入文件，也要确认当前 APK 仍带有 Vulkan shim。
        // 没有 shim 时让原有系统驱动流程接管，避免把不可执行的 CUSTOM 当作候选。
        if (pref == DriverMode.CUSTOM && policy.customDriver != null
                && new File(c.getApplicationInfo().nativeLibraryDir, SHIM).isFile())
            available.add(Driver.CUSTOM);
        boolean preferTurnip = available.contains(Driver.TURNIP)
                && preferTurnip(home, saved, currentStamp, policy.device, prefersTurnipSoc());
        return orderDrivers(available, pref, preferTurnip, saved, currentStamp);
    }

    /**
     * Whether PanVK is offered: in Auto only on a Mali kbase, where PanVK can load; an
     * explicit PanVK choice still tries a packaged driver.
     */
    static boolean includePanvk(boolean packaged, boolean maliKbase, DriverMode mode) {
        return packaged && (maliKbase || mode == DriverMode.PANVK);
    }

    /**
     * Applies the user's driver choice, the Turnip SoC preference and the last driver that
     * took the device, in that order. Returns a new list; the inputs are not modified.
     */
    static List<Driver> orderDrivers(List<Driver> available, DriverMode pref, boolean preferTurnip,
                                     List<String> saved, String currentStamp) {
        List<Driver> order = new ArrayList<>(available);
        if (pref == DriverMode.SYSTEM) return order;
        Driver chosen = pref == DriverMode.TURNIP ? Driver.TURNIP
                : pref == DriverMode.PANVK ? Driver.PANVK
                : pref == DriverMode.CUSTOM ? Driver.CUSTOM : null;
        if (chosen != null && order.remove(chosen)) {
            order.add(0, chosen);
            return order;
        }
        if (preferTurnip && order.remove(Driver.TURNIP)) {
            order.add(0, Driver.TURNIP);
        } else if (saved.size() >= 2 && currentStamp.equals(saved.get(1))) {
            for (Driver d : order) {
                if (d.id.equals(saved.get(0))) {
                    order.remove(d);
                    order.add(0, d);
                    break;
                }
            }
        }
        return order;
    }

    static List<String> hostFlags(File home) {
        return Kernel.lines(new File(home, "gpu-host.args"));
    }

    static boolean preferTurnip(File home, String stamp, Device device) {
        return preferTurnip(home, stamp, device, prefersTurnipSoc());
    }

    static boolean preferTurnip(File home, String stamp, Device device, boolean preferSoc) {
        List<String> record = home != null ? Kernel.lines(new File(home, DRIVER))
                : Collections.emptyList();
        return preferTurnip(home, record, stamp, device, preferSoc);
    }

    static boolean preferTurnip(File home, List<String> record, String stamp, Device device, boolean preferSoc) {
        boolean stamped = record.size() >= 2 && stamp.equals(record.get(1));
        if (preferSoc && !stamped) return true;
        if (stamped && "turnip".equals(record.get(0))) return true;
        // The probe only creates a device. It can still be lost drawing the first
        // login frame. Check the previous boot's first 64 KiB before clearing it.
        return home != null && device == Device.MAC
                && stamped && "system".equals(record.get(0))
                && says(new File(home, "gpu-host.log"), 0, "(rt-device-lost)");
    }

    static boolean carriesTurnip(Context c) {
        return hasDriver(c, Driver.TURNIP);
    }

    private static List<String> driver(String libs, Driver drv, TurnipMode turnip, File custom) {
        List<String> o = new ArrayList<>();
        if (drv == Driver.SYSTEM) return o;
        if (drv == Driver.CUSTOM) {
            if (custom == null) throw new IllegalStateException("custom GPU driver is missing");
            // 仍然走 libidroid_vulkan.so，只把 shim 的目标文件切换到用户导入的目录。
            Collections.addAll(o, "--env", "IDROID_VULKAN_DRIVER_NAME=" + custom.getName(),
                    "--env", "IDROID_VULKAN_REQUIRE_CUSTOM=1",
                    "--driver", custom.getParent());
            return o;
        }
        if (drv == Driver.PANVK) {
            Collections.addAll(o,
                    "--env", "IDROID_VULKAN_DRIVER_NAME=" + PANVK,
                    "--env", "PAN_I_WANT_A_BROKEN_VULKAN_DRIVER=1",
                    "--env", "MESA_VK_ENABLE_SUBMIT_THREAD=1",
                    "--driver", libs);
        } else {
            Collections.addAll(o, "--env", "IDROID_VULKAN_DRIVER_NAME=" + TURNIP);
            for (String env : turnip.env) Collections.addAll(o, "--env", env);
            Collections.addAll(o, "--driver", libs);
        }
        return o;
    }

    // The preference can change after a probe. The last recorded winner is
    // not necessarily the driver running now. Keep the install stamp private.
    static String driverSummary(Context c, File home) {
        DriverMode mode = DriverMode.current(c);
        File file = new File(home, DRIVER);
        String prefix = "preference " + mode.name() + ", cached ";
        if (!file.isFile()) return prefix + "none";
        if (file.length() > 4096) return prefix + "invalid";
        return prefix + cachedDriver(Kernel.lines(file),
                stamp(c, mode, mode == DriverMode.CUSTOM ? customDriver(c) : null));
    }

    static String cachedDriver(List<String> saved, String currentStamp) {
        if (saved.isEmpty()) return "none";
        if (saved.size() < 2 || saved.size() > 3) return "invalid";
        String mode = saved.size() == 3 ? saved.get(2) : "";
        if (!mode.isEmpty() && !mode.equals("small") && !mode.equals("adapt")) return "invalid";
        for (Driver driver : Driver.values()) {
            if (driver.id.equals(saved.get(0)))
                return driver.id + (mode.isEmpty() ? "" : "/" + mode)
                        + (currentStamp.equals(saved.get(1)) ? " (stamp matches)" : " (stale)");
        }
        return "invalid";
    }

    static String formatRecord(Attempt a, String stamp, boolean persistMode) {
        String mode = persistMode ? a.mode() : "";
        return a.driver.id + "\n" + stamp + "\n" + (mode.isEmpty() ? "" : mode + "\n");
    }

    /** Records the attempt that took the device, with this package's, system's and driver mode's stamp. */
    private static void remember(Context c, File home, Attempt a, DriverMode mode,
            File custom, boolean persistMode) {
        if (home == null) return;
        String record = formatRecord(a, stamp(c, mode, custom), persistMode);
        try (OutputStream out = new FileOutputStream(new File(home, DRIVER))) {
            out.write(record.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "cannot record the GPU's driver", e);
        }
    }

    /**
     * Scopes a package-and-system stamp to the selected driver mode, so a driver remembered
     * under an explicit choice (such as PanVK or Turnip) does not stick after switching back
     * to Auto or another mode.
     */
    static String driverStamp(String baseStamp, DriverMode mode) {
        return baseStamp + " " + mode.name();
    }

    /** This package's install (its last update), this system's build and the selected driver mode. */
    private static String stamp(Context c, DriverMode mode, File custom) {
        long installed = 0;
        try {
            installed = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).lastUpdateTime;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            Log.w(TAG, "no package info", e);
        }
        String result = driverStamp(installed + " " + android.os.Build.FINGERPRINT, mode);
        if (mode == DriverMode.CUSTOM) {
            // 自定义文件内容变化后必须丢弃上一次的探测结果，避免继续使用旧缓存。
            result += custom == null ? " missing" : " " + custom.getName()
                    + " " + custom.length() + " " + custom.lastModified();
        }
        return result;
    }

    /**
     * SIGTERM ends a host that has not started at once (gpu-host.cpp, exit_on_sigterm).
     * Allow 3 s for shutdown, then 3 s for SIGKILL if a driver call has not returned.
     */
    private static boolean end(Process p) throws InterruptedException {
        p.destroy();
        if (p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) return true;
        p.destroyForcibly();
        return p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
    }

    /** The host started in `dir`, its output added to `log`, its caches (compiled pipelines) under HOME. */
    private static Process launch(List<String> cmd, File dir, File log, boolean small) throws IOException {
        File mesaCache = new File(dir, ".cache/mesa");
        mesaCache.mkdirs();
        ProcessBuilder b = new ProcessBuilder(cmd)
                .directory(dir)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log));
        if (WatchActivity.companion) b.environment().put("IDROID_COMPANION_DISPLAY", "1");
        b.environment().put("HOME", dir.getPath());
        b.environment().put("XDG_CACHE_HOME", new File(dir, ".cache").getPath());
        b.environment().put("MESA_SHADER_CACHE_DIR", mesaCache.getPath());
        b.environment().put("MESA_SHADER_CACHE_MAX_SIZE", "512M");
        if (small) b.environment().put("M2V_SMALL_FLOOR", "1");
        b.environment().put("TMPDIR", new File(dir, "tmp").getPath());
        b.environment().put(ShaderPrecompile.ENV, ShaderPrecompile.dir(dir).getPath());
        return b.start();
    }

    /**
     * Whether the host listens on `socket` within 15 s, once it has its device, and is still
     * running then. A host that ends, even after saying it listens, or a driver the library
     * refuses (which it says, and then ends), is no. `from`: the log's length before the host
     * started, so that only its own output counts, however fast it comes.
     */
    private static boolean listens(Process p, File log, long from, String socket)
            throws InterruptedException {
        String ready = "gpu-host: listening on " + socket + "\n";
        return BootWait.await(p, 15, () -> says(log, from, ready));
    }

    /**
     * The panel the guest draws, from the identity the firmware's preparation wrote
     * (kernel/identity.cpp), or null where there is none or it is the default's.
     */
    private static int[] panel(File home) {
        int w = 0, h = 0;
        for (String line : Kernel.lines(new File(home, "root/System/Library/Caches/idroid/identity"))) {
            try {
                if (line.startsWith("panel_width=")) w = Integer.parseInt(line.substring(12).trim());
                else if (line.startsWith("panel_height=")) h = Integer.parseInt(line.substring(13).trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return w > 0 && h > 0 ? new int[]{w, h} : null;
    }

    /** The probe's own log, kept short enough to read and paste from the setup screen. */
    static String probeDetail(Context c, Probe outcome) {
        StringBuilder detail = new StringBuilder();
        // NO_HOST did not run the host or replace a log left by an earlier probe.
        if (outcome != Probe.NO_HOST) {
            File log = new File(Kernel.home(c), "gpu-probe.log");
            try (RandomAccessFile r = new RandomAccessFile(log, "r")) {
                byte[] b = new byte[(int) Math.min(r.length(), 65536)];
                r.readFully(b);
                for (String line : new String(b, java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
                    line = line.trim();
                    if (!line.contains(FLOOR) && !line.contains(FLOOR_ALT)
                            && !line.startsWith("gpu-host:")
                            && !line.startsWith("vulkan_adapt:")
                            && !line.startsWith("libidroid_vulkan:")) continue;
                    int limit = Math.min(1024, 4096 - detail.length() - (detail.length() > 0 ? 1 : 0));
                    if (limit < 2) break;
                    if (detail.length() > 0) detail.append('\n');
                    detail.append(line.length() > limit ? line.substring(0, limit - 1) + "…" : line);
                    if (detail.length() >= 4096) break;
                }
            } catch (IOException e) {
                // A missing or unreadable log is a finding too, not another probe.
            }
        }
        return outcome.name() + "\n" + (detail.length() == 0
                ? c.getString(R.string.gpu_detail_missing) : detail.toString());
    }

    /** The rendering options shared with scripts/boot-gpu.sh. */
    static void addRenderingEnvironment(List<String> o, Device device, Attempt a) {
        if (device != Device.MAC) {
            Collections.addAll(o, "--system-env", "CA_DISABLE_PRECOMPILED_PIPELINES=1",
                    "--system-env", "CA_DISABLE_COMPRESSED_CG_IMAGES=1");
        }
        // Clamp vibrancy before blending into the 8-bit framebuffer (GuestFiles).
        // Otherwise the press highlight turns a light button and its glyph white together.
        if (device.ios() && (a.probe == Probe.YES || a.probe == Probe.EXPERIMENTAL))
            Collections.addAll(o, "--system-env", "CA_VIBRANT_CLAMP_LIMIT=1");
        String rbDisable = supportsRenderBoxGpu(a) ? "RB_DISABLE_GPU=0" : "RB_DISABLE_GPU=1";
        Collections.addAll(o, "--system-env", rbDisable,
                "--system-env", "CA_DISABLE_COMPUTE_BLUR=1",
                "--system-env", "CA_DISABLE_BACKDROP_COMPUTE=1",
                "--system-env", "CA_DISABLE_COMPUTE_COPY_BASE_MIP=1",
                "--system-env", "CA_DISABLE_COMPUTE_DOWNSAMPLE_BLUR=1");
    }

    private static List<String> options(Context c, File home, String socket, Device device, Attempt a, boolean enableCamera) {
        List<String> o = serviceOptions(home, socket, false, enableCamera);
        addRenderingEnvironment(o, device, a);
        // iOS draws as often as this screen refreshes, up to the rate the system allows.
        // The fastest advertised mode can be above that (a 165 Hz mode on a panel capped
        // at 120 Hz): asking for it makes SurfaceFlinger repeat and drop frames unevenly.
        // Sampled at boot, this fixes the guest's beat for the session: kernel/main.cpp
        // takes it from --refresh into the guest's environment once, and nothing can
        // change it short of a reboot. The boot rate ignores battery saver: capping it
        // at 60 Hz under saver would latch the guest there for the whole session.
        // PanelView caps only its own window and layer requests at 60 Hz while saver
        // is on, and lets them back to the guest's rate when saver goes off. While
        // saver is on the guest may pace above the 60 Hz panel until saver turns off.
        // Settings' refresh rate lowers that rate, for this boot, the same way: the guest then
        // paces its frames at the limit and PanelView asks the panel for its reported rate.
        // Keep 60 Hz on small-floor GPUs (e.g. 2-core Mali-G57) so high-refresh panels do not saturate them.
        float allowed = allowedRate(c, device, a.small);
        int limit = RefreshMode.current(c).hz;
        if (limit > 0 && allowed > limit) allowed = limit;
        if (allowed >= 10) Collections.addAll(o, "--refresh", String.valueOf(Math.round(allowed)));
        return o;
    }

    /**
     * The refresh rate Settings gives iOS from the next boot: as fast as the screen allows, or
     * lowered to 60 or 30 Hz (steadier motion and less battery; the least work for a slow
     * processor). The one source of the guest's --refresh, with allowedRate.
     */
    enum RefreshMode {
        AUTO(R.string.settings_refresh_auto, R.string.settings_refresh_auto_detail, 0),
        HZ60(R.string.settings_refresh_60, R.string.settings_refresh_60_detail, 60),
        HZ30(R.string.settings_refresh_30, R.string.settings_refresh_30_detail, 30);

        private static final String PREF = "refresh_mode";
        /** The earlier "Limit to 60 Hz" switch: still read, so that a person who set it keeps it. */
        private static final String LEGACY_CAP_60 = "cap-60hz";
        final int label;
        final int detail;
        /** The limit in Hz; 0 for none. */
        final int hz;

        RefreshMode(int label, int detail, int hz) {
            this.label = label;
            this.detail = detail;
            this.hz = hz;
        }

        static RefreshMode current(Context c) {
            String saved = WatchSettings.string(c, PREF, null);
            if (saved == null) return WatchSettings.flag(c, LEGACY_CAP_60, false) ? HZ60 : AUTO;
            try { return valueOf(saved); }
            catch (IllegalArgumentException e) { return AUTO; }
        }

        void save(Context c) {
            c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putString(PREF, name()).apply();
        }
    }

    /**
     * ikernel's --refresh for a boot that draws on the CPU, where options() is not used: the
     * selected ceiling bounded by the screen, including equality; Auto remains 0.
     */
    static int limitedRate(Context c) {
        int limit = RefreshMode.current(c).hz;
        if (limit <= 0) return 0;
        float rate = Math.min(limit, allowedRate(c, false));
        return rate >= 10 ? Math.round(rate) : 0;
    }

    /**
     * The rate the guest's or default display may refresh at: for macOS or tvOS with a
     * connected presentation display, uses that external display's active mode rate
     * (capped at 60 Hz under battery saver); otherwise uses DEFAULT_DISPLAY's highest
     * mode at its current resolution at or under the peak the system allows (`saver`:
     * capped at 60 Hz). 0 with no display.
     */
    static float allowedRate(Context c, boolean saver) {
        return allowedRate(c, Device.current(c), saver);
    }

    private static float allowedRate(Context c, Device device, boolean saver) {
        Display d = device == Device.MAC || device == Device.TV ? ExternalDisplay.pickDisplay(c) : null;
        boolean external = d != null;
        if (d == null) {
            DisplayManager dm = c.getSystemService(DisplayManager.class);
            d = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
        }
        if (d == null) return 0;
        Display.Mode now = d.getMode();
        if (now == null) return 0;
        float active = now.getRefreshRate();
        if (external) return saver ? Math.min(active, 60f) : active;
        float peak = Settings.System.getFloat(c.getContentResolver(), "peak_refresh_rate", 0);
        if (saver) peak = Math.min(peak == 0 ? 60 : peak, 60);
        float allowed = 0;
        // No known cap (no setting): keep the fastest mode at this resolution, as
        // before. With a cap but no mode fitting under it, clamp to the cap.
        for (Display.Mode m : d.getSupportedModes())
            if (m.getPhysicalWidth() == now.getPhysicalWidth()
                    && m.getPhysicalHeight() == now.getPhysicalHeight()
                    && (peak == 0 || m.getRefreshRate() <= peak + 1))
                allowed = Math.max(allowed, m.getRefreshRate());
        if (allowed == 0) allowed = peak == 0 ? active : Math.min(active, peak);
        return allowed;
    }

    /** An APK reinstall can change all the timestamps without changing any GPU code. */
    private static void invalidateStaleCache(Context c, File dir, File host, File bundleDst) {
        File bundleBin = new File(bundleDst, "reims-graphics");
        if (!bundleBin.exists()) bundleBin = new File(bundleDst, "Contents/MacOS/reims-graphics");
        File apk = new File(c.getApplicationInfo().sourceDir);
        String fp = "v2|" + apk.getPath() + "|" + apk.length() + ":" + apk.lastModified()
                + "|" + host.length() + ":" + host.lastModified()
                + "|" + bundleBin.length() + ":" + bundleBin.lastModified()
                + "|" + Build.FINGERPRINT;
        File marker = new File(dir, ".cache-version");
        List<String> prev = Kernel.lines(marker);
        if (prev.size() == 2 && fp.equals(prev.get(0))) return;
        String key = null;
        try {
            key = GpuCacheKey.content(host, bundleBin, Build.FINGERPRINT);
        } catch (IOException e) {
            Log.w(TAG, "cannot verify GPU cache compatibility", e);
        }
        try {
            updateCaches(dir, marker, prev, fp, key);
        } catch (IOException e) {
            Log.w(TAG, "GPU cache invalidation incomplete; will retry", e);
        }
    }

    static void updateCaches(File dir, File marker, List<String> prev, String fp, String key) throws IOException {
        if (key == null || prev.size() != 2 || !key.equals(prev.get(1))) {
            // A failed cleanup must never leave a reusable key for a later rollback.
            Files.deleteIfExists(marker.toPath());
            resetCaches(dir, key != null && prev.size() == 2 && prev.get(1).matches("[A-Za-z0-9+/]{43}=")
                    && sameSystem(prev.get(0), fp));
            ShaderPrecompile.start(ShaderPrecompile.dir(dir));
            if (key == null) return;
        }
        try (FileOutputStream out = new FileOutputStream(marker)) {
            out.write((fp + "\n" + key + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    // v2 records the Android build after the APK, host and bundle stamps.
    // A system update or an unrecognised marker still gets a full reset.
    private static boolean sameSystem(String old, String now) {
        String[] a = old.split("\\|", -1), b = now.split("\\|", -1);
        return a.length == 6 && b.length == 6 && a[0].equals("v2") && b[0].equals("v2")
                && !a[5].isEmpty() && a[5].equals(b[5]);
    }

    private static void resetCaches(File dir, boolean keepDriver) throws IOException {
        File cacheDir = new File(dir, ".cache");
        if (!Files.notExists(cacheDir.toPath(), LinkOption.NOFOLLOW_LINKS)
                && !Files.isDirectory(cacheDir.toPath(), LinkOption.NOFOLLOW_LINKS))
            throw new IOException("invalid GPU cache directory " + cacheDir);
        deleteTree(new File(cacheDir, "reims-vgpu-rt"), keepDriver);
        deleteTree(new File(cacheDir, "mesa"), false);
    }

    private static void deleteTree(File f, boolean keepDriver) throws IOException {
        if (Files.isDirectory(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            File[] children = f.listFiles();
            if (children == null) throw new IOException("cannot enumerate " + f);
            boolean kept = false;
            for (File child : children) {
                // 只保留顶层驱动缓存。metal2vulkan 加载前会检查完整的 32 字节 Vulkan 头和内容。
                if (keepDriver && child.getName().matches("pipelines-[0-9a-f]{64}")
                        && Files.isRegularFile(child.toPath(), LinkOption.NOFOLLOW_LINKS))
                    kept = true;
                else
                    deleteTree(child, false);
            }
            if (kept) return;
        }
        Files.deleteIfExists(f.toPath());
    }

    /** The bundle's files (those under `from` in the package) into `to`, where they differ; false where the package has none. */
    private static boolean installBundle(Context c, String from, File to) throws IOException {
        File stamp = BundleAssets.stampFile(new File(c.getFilesDir(), "bundle-stamps"), from, to);
        return BundleAssets.install(
                new File(c.getApplicationInfo().sourceDir), from, to, false, GuestFiles::chmod, stamp) > 0;
    }

    /** tvOS's bundle, which fwprep makes of the watch's (unpacked into `watch`); false where it cannot. */
    private static boolean installTvBundle(Context c, File watch, File to) throws IOException, InterruptedException {
        if (!installBundle(c, WATCH_BUNDLE, watch)) return false;
        File output = new File(watch.getParentFile(), "tv-graphics.log");
        Process p = new ProcessBuilder(Pin.wrap(
                c.getApplicationInfo().nativeLibraryDir + "/libfwprep.so", "tv-graphics",
                watch.getPath(), to.getPath()))
                .redirectErrorStream(true)
                .redirectOutput(output)
                .start();
        if (BootWait.exited(p, 30) && p.exitValue() == 0) return true;
        p.destroy();
        Log.w(TAG, "cannot make tvOS's Metal bundle (see " + output + ")");
        return false;
    }

    /** Whether `log`, from byte `from` on (its first 64 KiB of that), says `what`. */
    private static boolean says(File log, long from, String what) {
        try (RandomAccessFile r = new RandomAccessFile(log, "r")) {
            r.seek(Math.min(from, r.length()));
            byte[] b = new byte[(int) Math.min(r.length() - r.getFilePointer(), 65536)];
            r.readFully(b);
            return new String(b, java.nio.charset.StandardCharsets.ISO_8859_1).contains(what);
        } catch (IOException e) {
            return false;
        }
    }
}
