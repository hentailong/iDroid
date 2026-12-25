// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

public class GpuDriverTest {
    private static void checkAttempt(Gpu.Attempt a, Gpu.Driver driver, boolean small, boolean adapt, Gpu.Probe mode) {
        if (a.driver != driver || a.small != small || a.adapt != adapt || a.probe != mode)
            throw new AssertionError(a.name() + " / small=" + a.small + " / " + a.probe);
    }

    private static void checkCachedDriver(String expected, String... lines) {
        String actual = Gpu.cachedDriver(Arrays.asList(lines), "install fingerprint AUTO");
        if (!expected.equals(actual)) throw new AssertionError(actual);
    }

    private static void checkAttempts() {
        List<Gpu.Driver> system = Arrays.asList(Gpu.Driver.SYSTEM);
        List<Gpu.Driver> bundled = Arrays.asList(Gpu.Driver.TURNIP, Gpu.Driver.SYSTEM, Gpu.Driver.PANVK);
        // All normal drivers, in the requested order, before any small-floor attempt.
        List<Gpu.Attempt> phone = Gpu.attempts(Device.PHONE, bundled, true, false);
        checkAttempt(phone.get(0), Gpu.Driver.TURNIP, false, false, Gpu.Probe.YES);
        checkAttempt(phone.get(1), Gpu.Driver.SYSTEM, false, false, Gpu.Probe.YES);
        checkAttempt(phone.get(2), Gpu.Driver.PANVK, false, false, Gpu.Probe.EXPERIMENTAL);
        // When PanVK follows System, keep the existing adapter and services order.
        checkAttempt(phone.get(3), Gpu.Driver.SYSTEM, true, false, Gpu.Probe.YES);
        checkAttempt(phone.get(4), Gpu.Driver.SYSTEM, true, true, Gpu.Probe.APPS);
        checkAttempt(phone.get(5), Gpu.Driver.TURNIP, true, false, Gpu.Probe.SERVICES);
        checkAttempt(phone.get(6), Gpu.Driver.PANVK, true, false, Gpu.Probe.EXPERIMENTAL);
        // An explicit PanVK choice reaches its small-floor full-GPU attempt before the
        // system driver's small-floor and adapter fallbacks (Mali-G78 / Exynos 2100).
        List<Gpu.Attempt> panvkFirst = Gpu.attempts(Device.PHONE,
                Arrays.asList(Gpu.Driver.PANVK, Gpu.Driver.SYSTEM, Gpu.Driver.TURNIP), true, false);
        checkAttempt(panvkFirst.get(0), Gpu.Driver.PANVK, false, false, Gpu.Probe.EXPERIMENTAL);
        checkAttempt(panvkFirst.get(1), Gpu.Driver.SYSTEM, false, false, Gpu.Probe.YES);
        checkAttempt(panvkFirst.get(2), Gpu.Driver.TURNIP, false, false, Gpu.Probe.YES);
        checkAttempt(panvkFirst.get(3), Gpu.Driver.PANVK, true, false, Gpu.Probe.EXPERIMENTAL);
        checkAttempt(panvkFirst.get(4), Gpu.Driver.SYSTEM, true, false, Gpu.Probe.YES);
        checkAttempt(panvkFirst.get(5), Gpu.Driver.SYSTEM, true, true, Gpu.Probe.APPS);
        checkAttempt(panvkFirst.get(6), Gpu.Driver.TURNIP, true, false, Gpu.Probe.SERVICES);
        if (panvkFirst.size() != 7) throw new AssertionError("unexpected attempts with PanVK first");
        List<Gpu.Attempt> panvkFirstPad = Gpu.attempts(Device.PAD,
                Arrays.asList(Gpu.Driver.PANVK, Gpu.Driver.SYSTEM, Gpu.Driver.TURNIP), true, false);
        if (panvkFirstPad.size() != 6) throw new AssertionError("unexpected iPad attempts with PanVK first");
        checkAttempt(panvkFirstPad.get(3), Gpu.Driver.PANVK, true, false, Gpu.Probe.EXPERIMENTAL);
        checkAttempt(panvkFirstPad.get(4), Gpu.Driver.SYSTEM, true, false, Gpu.Probe.YES);
        checkAttempt(panvkFirstPad.get(5), Gpu.Driver.SYSTEM, true, true, Gpu.Probe.APPS);
        List<Gpu.Attempt> panvkFirstAppsOnly = Gpu.attempts(Device.PHONE,
                Arrays.asList(Gpu.Driver.PANVK, Gpu.Driver.SYSTEM), true, true);
        if (panvkFirstAppsOnly.size() != 5) throw new AssertionError("unexpected apps-only attempts with PanVK");
        checkAttempt(panvkFirstAppsOnly.get(2), Gpu.Driver.PANVK, true, false, Gpu.Probe.APPS);
        checkAttempt(panvkFirstAppsOnly.get(4), Gpu.Driver.SYSTEM, true, true, Gpu.Probe.APPS);
        // A package without the shim still tries the native small floor on Vulkan 1.3+ drivers.
        List<Gpu.Attempt> bare = Gpu.attempts(Device.PHONE, system, false, false);
        if (bare.size() != 2) throw new AssertionError("unexpected attempt without shim");
        checkAttempt(bare.get(1), Gpu.Driver.SYSTEM, true, false, Gpu.Probe.YES);
        List<Gpu.Attempt> appsOnlyPhone = Gpu.attempts(Device.PHONE, system, true, true);
        checkAttempt(appsOnlyPhone.get(0), Gpu.Driver.SYSTEM, false, false, Gpu.Probe.APPS);
        checkAttempt(appsOnlyPhone.get(1), Gpu.Driver.SYSTEM, true, false, Gpu.Probe.APPS);
        // Drawing on the CPU is a developer's: no attempt that leaves iOS to it otherwise.
        List<Gpu.Attempt> gpuOnly = Gpu.attempts(Device.PHONE, bundled, true, false, false);
        if (gpuOnly.size() != 6) throw new AssertionError("attempts without CPU drawing");
        for (Gpu.Attempt a : gpuOnly)
            if (a.probe.cpuRendering()) throw new AssertionError(a.name() + " draws on the CPU");
        if (Gpu.attempts(Device.PHONE, bundled, true, false, true).size() != phone.size())
            throw new AssertionError("attempts with CPU drawing allowed");
        List<Gpu.Attempt> watch = Gpu.attempts(Device.WATCH, system, true, false);
        checkAttempt(watch.get(1), Gpu.Driver.SYSTEM, true, false, Gpu.Probe.APPS);
        checkAttempt(watch.get(2), Gpu.Driver.SYSTEM, true, true, Gpu.Probe.APPS);
        List<Gpu.Attempt> pad = Gpu.attempts(Device.PAD, system, false, false);
        if (pad.size() != 2) throw new AssertionError("iPad without adapter");
        checkAttempt(pad.get(0), Gpu.Driver.SYSTEM, false, false, Gpu.Probe.YES);
        checkAttempt(pad.get(1), Gpu.Driver.SYSTEM, true, false, Gpu.Probe.YES);
        // Native small-floor Vulkan 1.3+ runs full GPU before the Vulkan 1.1/1.2 adapter fallback.
        List<Gpu.Attempt> adapted = Gpu.attempts(Device.PAD, system, true, false);
        if (adapted.size() != 3) throw new AssertionError("iPad with adapter");
        checkAttempt(adapted.get(1), Gpu.Driver.SYSTEM, true, false, Gpu.Probe.YES);
        checkAttempt(adapted.get(2), Gpu.Driver.SYSTEM, true, true, Gpu.Probe.APPS);
        checkAttempt(Gpu.attempts(Device.MAC, system, true, false).get(1),
                Gpu.Driver.SYSTEM, true, true, Gpu.Probe.YES);

        // Remembered small/adapt attempts jump ahead of full-floor probes on the next boot.
        List<Gpu.Attempt> panvkSmall = Gpu.attempts(Device.PHONE,
                Arrays.asList(Gpu.Driver.PANVK, Gpu.Driver.SYSTEM, Gpu.Driver.TURNIP), true, false);
        Gpu.promoteRemembered(panvkSmall, Arrays.asList("panvk", "current", "small"), "current");
        checkAttempt(panvkSmall.get(0), Gpu.Driver.PANVK, true, false, Gpu.Probe.EXPERIMENTAL);
        checkAttempt(panvkSmall.get(1), Gpu.Driver.PANVK, false, false, Gpu.Probe.EXPERIMENTAL);

        List<Gpu.Attempt> systemSmall = Gpu.attempts(Device.PHONE, system, true, false);
        Gpu.promoteRemembered(systemSmall, Arrays.asList("system", "current", "small"), "current");
        checkAttempt(systemSmall.get(0), Gpu.Driver.SYSTEM, true, false, Gpu.Probe.YES);

        List<Gpu.Attempt> systemAdapt = Gpu.attempts(Device.PHONE, system, true, false);
        Gpu.promoteRemembered(systemAdapt, Arrays.asList("system", "current", "adapt"), "current");
        checkAttempt(systemAdapt.get(0), Gpu.Driver.SYSTEM, true, true, Gpu.Probe.APPS);

        // Stale stamps or an explicit/preferred driver ahead of the saved one are not overridden.
        List<Gpu.Attempt> stale = Gpu.attempts(Device.PHONE,
                Arrays.asList(Gpu.Driver.PANVK, Gpu.Driver.SYSTEM), true, false);
        Gpu.promoteRemembered(stale, Arrays.asList("panvk", "old", "small"), "current");
        checkAttempt(stale.get(0), Gpu.Driver.PANVK, false, false, Gpu.Probe.EXPERIMENTAL);

        List<Gpu.Attempt> overridden = Gpu.attempts(Device.PHONE,
                Arrays.asList(Gpu.Driver.SYSTEM, Gpu.Driver.PANVK), true, false);
        Gpu.promoteRemembered(overridden, Arrays.asList("panvk", "current", "small"), "current");
        checkAttempt(overridden.get(0), Gpu.Driver.SYSTEM, false, false, Gpu.Probe.YES);

        // A transient startup timeout does not persist a reduced mode, so the next boot
        // retries the full floor and recovers once the temporary failure clears.
        Gpu.Attempt adaptedAttempt = systemAdapt.get(0);
        if (!Gpu.formatRecord(adaptedAttempt, "current", true).equals("system\ncurrent\nadapt\n"))
            throw new AssertionError("expected persisted adapt mode");
        String afterTimeout = Gpu.formatRecord(adaptedAttempt, "current", false);
        if (!afterTimeout.equals("system\ncurrent\n"))
            throw new AssertionError("timeout must not persist reduced mode: " + afterTimeout);
        List<Gpu.Attempt> recovered = Gpu.attempts(Device.PHONE, system, true, false);
        Gpu.promoteRemembered(recovered, Arrays.asList(afterTimeout.trim().split("\n")), "current");
        checkAttempt(recovered.get(0), Gpu.Driver.SYSTEM, false, false, Gpu.Probe.YES);
    }

    private static List<String> turnipArgs(Gpu.TurnipMode mode) {
        switch (mode) {
            case SAFE: return Arrays.asList("--env", "TU_DEBUG=noubwc");
            case UBWC_HINT: return Arrays.asList("--env", "TU_DEBUG=",
                    "--env", "FD_DEV_FEATURES=enable_tp_ubwc_flag_hint=1");
            case UBWC: return Arrays.asList("--env", "TU_DEBUG=");
            case SYSMEM: return Arrays.asList("--env", "TU_DEBUG=sysmem,noubwc");
            default: throw new AssertionError("unrecognized Turnip policy: " + mode);
        }
    }

    private static void checkDriverPolicy() {
        File host = new File("libs", Gpu.HOST);
        for (Gpu.TurnipMode mode : Gpu.TurnipMode.values()) {
            Gpu.DriverPolicy policy = new Gpu.DriverPolicy(Device.WATCH, Gpu.DriverMode.AUTO, mode, false);
            Gpu.DriverPolicy next = new Gpu.DriverPolicy(Device.PHONE, Gpu.DriverMode.SYSTEM,
                    Gpu.TurnipMode.values()[(mode.ordinal() + 1) % Gpu.TurnipMode.values().length], true);
            List<Gpu.Attempt> order = Gpu.attempts(policy.device,
                    Arrays.asList(Gpu.Driver.TURNIP, Gpu.Driver.SYSTEM, Gpu.Driver.PANVK), true, policy.appsOnly);
            boolean sawTurnip = false;
            for (Gpu.Attempt attempt : order) {
                if (attempt.driver != Gpu.Driver.TURNIP) continue;
                sawTurnip = true;
                List<String> cmd = attempt.command("libs", host, policy.turnip);
                int first = cmd.indexOf("--env");
                int end = cmd.indexOf("--driver");
                if (first < 0 || end < first + 2 || !cmd.subList(first + 2, end).equals(turnipArgs(mode)))
                    throw new AssertionError("unexpected Turnip policy for " + mode + ": " + cmd);
            }
            // 自定义驱动沿用同一个 host 命令，但目标目录和文件名来自导入文件。
            Gpu.Attempt custom = new Gpu.Attempt(Gpu.Driver.CUSTOM, false, false, Gpu.Probe.YES);
            List<String> customCommand = custom.command("libs", host, mode,
                    new File("custom/libvulkan_custom.so"));
            if (!customCommand.contains("--driver")
                    || !customCommand.contains("custom")
                    || !customCommand.contains("IDROID_VULKAN_DRIVER_NAME=libvulkan_custom.so")
                    || !customCommand.contains("IDROID_VULKAN_REQUIRE_CUSTOM=1"))
                throw new AssertionError("custom driver command lost its path: " + customCommand);
            if (!sawTurnip) throw new AssertionError("missing Turnip attempt");
            if (policy.device != Device.WATCH || policy.driver != Gpu.DriverMode.AUTO || policy.appsOnly
                    || policy.turnip != mode || next.device != Device.PHONE)
                throw new AssertionError("a later policy altered the current operation");
        }
    }

    private static void checkAdapterCompositor(File home, File log) throws Exception {
        Gpu.DriverPolicy policy = new Gpu.DriverPolicy(Device.PHONE, Gpu.DriverMode.AUTO, Gpu.TurnipMode.SAFE, home);
        Gpu.Attempt adapter = new Gpu.Attempt(Gpu.Driver.SYSTEM, true, true, Gpu.Probe.APPS);
        if (adapter.effectiveProbe(Device.PHONE, policy.appsOnly, log, 0) != Gpu.Probe.APPS)
            throw new AssertionError("missing log must keep apps only");
        Files.write(log.toPath(), Arrays.asList("ordered attachment access bridged"));
        if (adapter.effectiveProbe(Device.PHONE, policy.appsOnly, log, 0) != Gpu.Probe.YES)
            throw new AssertionError("bridged adapter must enable phone compositing");
        long from = log.length();
        Files.write(log.toPath(), Arrays.asList("other probe"), java.nio.file.StandardOpenOption.APPEND);
        if (adapter.effectiveProbe(Device.PHONE, policy.appsOnly, log, from) != Gpu.Probe.APPS)
            throw new AssertionError("a previous attempt's capability must not promote the current one");
        if (adapter.effectiveProbe(Device.PAD, policy.appsOnly, log, 0) != Gpu.Probe.APPS
                || adapter.effectiveProbe(Device.WATCH, policy.appsOnly, log, 0) != Gpu.Probe.APPS)
            throw new AssertionError("adapter promotion is for phones");
        Gpu.Attempt unadapted = new Gpu.Attempt(Gpu.Driver.SYSTEM, true, false, Gpu.Probe.APPS);
        if (unadapted.effectiveProbe(Device.PHONE, policy.appsOnly, log, 0) != Gpu.Probe.APPS)
            throw new AssertionError("unadapted attempt must keep apps only");
        File appsOnly = new File(home, "gpu-apps-only");
        Files.createFile(appsOnly.toPath());
        try {
            if (adapter.effectiveProbe(policy.device, policy.appsOnly, log, 0) != Gpu.Probe.YES)
                throw new AssertionError("changing the marker must not change an active probe");
            Gpu.DriverPolicy next = new Gpu.DriverPolicy(policy.device, policy.driver, policy.turnip, home);
            if (adapter.effectiveProbe(next.device, next.appsOnly, log, 0) != Gpu.Probe.APPS)
                throw new AssertionError("apps-only override must be respected on the next probe");
        } finally {
            Files.delete(appsOnly.toPath());
            Files.delete(log.toPath());
        }
    }

    private static void checkDriverOrder() {
        List<Gpu.Driver> bundled = Arrays.asList(
                Gpu.Driver.SYSTEM, Gpu.Driver.TURNIP, Gpu.Driver.PANVK);
        // Auto tries the device's own driver first on a first boot or after a stale record.
        if (!Gpu.orderDrivers(bundled, Gpu.DriverMode.AUTO, false,
                java.util.Collections.emptyList(), "current")
                .equals(Arrays.asList(Gpu.Driver.SYSTEM, Gpu.Driver.TURNIP, Gpu.Driver.PANVK)))
            throw new AssertionError("auto system first");
        if (!Gpu.orderDrivers(bundled, Gpu.DriverMode.AUTO, false,
                Arrays.asList("panvk", "old"), "current")
                .equals(Arrays.asList(Gpu.Driver.SYSTEM, Gpu.Driver.TURNIP, Gpu.Driver.PANVK)))
            throw new AssertionError("stale PanVK record");
        // A driver that took the device with this package and system goes first, PanVK included.
        if (!Gpu.orderDrivers(bundled, Gpu.DriverMode.AUTO, false,
                Arrays.asList("panvk", "current"), "current")
                .equals(Arrays.asList(Gpu.Driver.PANVK, Gpu.Driver.SYSTEM, Gpu.Driver.TURNIP)))
            throw new AssertionError("remembered PanVK");
        if (!Gpu.orderDrivers(bundled, Gpu.DriverMode.AUTO, false,
                Arrays.asList("panvk", "current", "small"), "current")
                .equals(Arrays.asList(Gpu.Driver.PANVK, Gpu.Driver.SYSTEM, Gpu.Driver.TURNIP)))
            throw new AssertionError("remembered PanVK with a saved mode");
        // The remembered reduced mode still becomes the first attempt on the next boot.
        List<Gpu.Attempt> rememberedPanvk = Gpu.attempts(Device.PHONE,
                Gpu.orderDrivers(bundled, Gpu.DriverMode.AUTO, false,
                        Arrays.asList("panvk", "current", "small"), "current"),
                true, false);
        Gpu.promoteRemembered(rememberedPanvk, Arrays.asList("panvk", "current", "small"), "current");
        checkAttempt(rememberedPanvk.get(0), Gpu.Driver.PANVK, true, false, Gpu.Probe.EXPERIMENTAL);
        // A stale record does not promote a reduced mode over the device's own driver.
        List<Gpu.Attempt> stalePanvk = Gpu.attempts(Device.PHONE,
                Gpu.orderDrivers(bundled, Gpu.DriverMode.AUTO, false,
                        Arrays.asList("panvk", "old", "small"), "current"),
                true, false);
        Gpu.promoteRemembered(stalePanvk, Arrays.asList("panvk", "old", "small"), "current");
        checkAttempt(stalePanvk.get(0), Gpu.Driver.SYSTEM, false, false, Gpu.Probe.YES);
        if (!Gpu.orderDrivers(bundled, Gpu.DriverMode.PANVK, false,
                Arrays.asList("system", "current"), "current")
                .equals(Arrays.asList(Gpu.Driver.PANVK, Gpu.Driver.SYSTEM, Gpu.Driver.TURNIP)))
            throw new AssertionError("chosen PanVK");
        List<Gpu.Driver> custom = Arrays.asList(
                Gpu.Driver.SYSTEM, Gpu.Driver.TURNIP, Gpu.Driver.PANVK, Gpu.Driver.CUSTOM);
        if (!Gpu.orderDrivers(custom, Gpu.DriverMode.CUSTOM, false,
                Arrays.asList("system", "current"), "current")
                .equals(Arrays.asList(Gpu.Driver.CUSTOM, Gpu.Driver.SYSTEM,
                        Gpu.Driver.TURNIP, Gpu.Driver.PANVK)))
            throw new AssertionError("chosen custom driver");
        // 选中自定义驱动后，失败时仍保留现有的 system、Turnip 和 PanVK 回退候选。
        List<Gpu.Attempt> customAttempts = Gpu.attempts(Device.PHONE,
                Gpu.orderDrivers(custom, Gpu.DriverMode.CUSTOM, false,
                        java.util.Collections.emptyList(), "current"), true, false);
        checkAttempt(customAttempts.get(0), Gpu.Driver.CUSTOM, false, false, Gpu.Probe.YES);
        if (!customAttempts.stream().anyMatch(a -> a.driver == Gpu.Driver.SYSTEM))
            throw new AssertionError("custom driver removed system fallback");
        if (!Gpu.orderDrivers(bundled, Gpu.DriverMode.SYSTEM, true,
                Arrays.asList("panvk", "current"), "current")
                .equals(Arrays.asList(Gpu.Driver.SYSTEM, Gpu.Driver.TURNIP, Gpu.Driver.PANVK)))
            throw new AssertionError("chosen system");
        // Explicit System and fresh Auto retain the adapter fallback before PanVK's small floor.
        List<Gpu.Attempt> systemChosen = Gpu.attempts(Device.PHONE,
                Gpu.orderDrivers(bundled, Gpu.DriverMode.SYSTEM, false,
                        Arrays.asList("panvk", "current"), "current"), true, false);
        if (systemChosen.size() != 7) throw new AssertionError("unexpected chosen-System attempts");
        checkAttempt(systemChosen.get(3), Gpu.Driver.SYSTEM, true, false, Gpu.Probe.YES);
        checkAttempt(systemChosen.get(4), Gpu.Driver.SYSTEM, true, true, Gpu.Probe.APPS);
        checkAttempt(systemChosen.get(6), Gpu.Driver.PANVK, true, false, Gpu.Probe.EXPERIMENTAL);
        List<Gpu.Attempt> freshAuto = Gpu.attempts(Device.PHONE,
                Gpu.orderDrivers(bundled, Gpu.DriverMode.AUTO, false,
                        java.util.Collections.emptyList(), "current"), true, false);
        if (freshAuto.size() != 7) throw new AssertionError("unexpected fresh-Auto attempts");
        checkAttempt(freshAuto.get(4), Gpu.Driver.SYSTEM, true, true, Gpu.Probe.APPS);
        checkAttempt(freshAuto.get(6), Gpu.Driver.PANVK, true, false, Gpu.Probe.EXPERIMENTAL);
        if (!Gpu.orderDrivers(bundled, Gpu.DriverMode.AUTO, true,
                java.util.Collections.emptyList(), "current")
                .equals(Arrays.asList(Gpu.Driver.TURNIP, Gpu.Driver.SYSTEM, Gpu.Driver.PANVK)))
            throw new AssertionError("Turnip SoC preference");
        if (!Gpu.orderDrivers(bundled, Gpu.DriverMode.AUTO, true,
                Arrays.asList("panvk", "current", "small"), "current")
                .equals(Arrays.asList(Gpu.Driver.TURNIP, Gpu.Driver.SYSTEM, Gpu.Driver.PANVK)))
            throw new AssertionError("Turnip SoC preference over remembered PanVK");

        // Auto offers PanVK only on a Mali kbase (or when the user chose it), and never
        // without a packaged driver.
        if (!Gpu.includePanvk(true, true, Gpu.DriverMode.AUTO)) throw new AssertionError("Mali auto");
        if (Gpu.includePanvk(true, false, Gpu.DriverMode.AUTO)) throw new AssertionError("non-Mali auto");
        if (!Gpu.includePanvk(true, false, Gpu.DriverMode.PANVK)) throw new AssertionError("chosen PanVK");
        if (Gpu.includePanvk(false, true, Gpu.DriverMode.AUTO)) throw new AssertionError("unpackaged PanVK");
    }

    private static void checkCustomDriverValidation(File home) throws Exception {
        File valid = new File(home, "valid-driver.so");
        byte[] header = new byte[20];
        header[0] = 0x7f;
        header[1] = 'E';
        header[2] = 'L';
        header[3] = 'F';
        header[4] = 2;       // 64 位 ELF 类别。
        header[5] = 1;       // 小端字节序。
        header[18] = (byte) 0xb7; // AArch64 的机器类型编号。
        Files.write(valid.toPath(), header);
        Gpu.validateCustomDriver(valid);

        File invalid = new File(home, "invalid-driver.so");
        Files.write(invalid.toPath(), new byte[] {0x7f, 'E', 'L', 'F'});
        try {
            Gpu.validateCustomDriver(invalid);
            throw new AssertionError("invalid custom driver accepted");
        } catch (java.io.IOException expected) {
            // 选择器可能返回任意文件，格式校验必须在覆盖旧驱动前拒绝它。
        }
        Files.delete(valid.toPath());
        Files.delete(invalid.toPath());
    }

    private static void checkDriverModeStamp(File home, File driver, File log) throws Exception {
        String base = "1700000000000 build/fingerprint";
        java.util.Set<String> stamps = new java.util.HashSet<>();
        for (Gpu.DriverMode mode : Gpu.DriverMode.values()) {
            if (!stamps.add(Gpu.driverStamp(base, mode)))
                throw new AssertionError("duplicate driver stamp for " + mode);
        }

        String autoStamp = Gpu.driverStamp(base, Gpu.DriverMode.AUTO);
        String panvkStamp = Gpu.driverStamp(base, Gpu.DriverMode.PANVK);
        String turnipStamp = Gpu.driverStamp(base, Gpu.DriverMode.TURNIP);
        String systemStamp = Gpu.driverStamp(base, Gpu.DriverMode.SYSTEM);

        // Switching Auto -> PanVK -> Auto on Mali-G78 must not leave Auto stuck on PanVK.
        List<Gpu.Driver> mali = Arrays.asList(Gpu.Driver.SYSTEM, Gpu.Driver.PANVK);
        Gpu.Attempt panvkSmall = new Gpu.Attempt(Gpu.Driver.PANVK, true, false, Gpu.Probe.EXPERIMENTAL);
        List<String> panvkSaved = Arrays.asList(Gpu.formatRecord(panvkSmall, panvkStamp, true).trim().split("\n"));

        // Staying in explicit PanVK still promotes its remembered small-floor attempt.
        List<Gpu.Attempt> stillPanvk = Gpu.attempts(Device.PHONE,
                Gpu.orderDrivers(mali, Gpu.DriverMode.PANVK, false, panvkSaved, panvkStamp),
                true, false);
        Gpu.promoteRemembered(stillPanvk, panvkSaved, panvkStamp);
        checkAttempt(stillPanvk.get(0), Gpu.Driver.PANVK, true, false, Gpu.Probe.EXPERIMENTAL);

        // Returning to Auto ignores the PanVK-mode record and restores the system-first order
        // with the phone adapter ahead of PanVK's small floor.
        List<Gpu.Driver> backToAutoDrivers = Gpu.orderDrivers(mali, Gpu.DriverMode.AUTO, false, panvkSaved, autoStamp);
        if (!backToAutoDrivers.equals(Arrays.asList(Gpu.Driver.SYSTEM, Gpu.Driver.PANVK)))
            throw new AssertionError("Auto stayed on explicit PanVK: " + backToAutoDrivers);
        List<Gpu.Attempt> backToAuto = Gpu.attempts(Device.PHONE, backToAutoDrivers, true, false);
        Gpu.promoteRemembered(backToAuto, panvkSaved, autoStamp);
        checkAttempt(backToAuto.get(0), Gpu.Driver.SYSTEM, false, false, Gpu.Probe.YES);
        checkAttempt(backToAuto.get(3), Gpu.Driver.SYSTEM, true, true, Gpu.Probe.APPS);
        checkAttempt(backToAuto.get(4), Gpu.Driver.PANVK, true, false, Gpu.Probe.EXPERIMENTAL);

        // A PanVK fallback discovered under Auto is still remembered on the next Auto boot.
        List<String> autoPanvkSaved = Arrays.asList(Gpu.formatRecord(panvkSmall, autoStamp, true).trim().split("\n"));
        List<Gpu.Attempt> autoPanvk = Gpu.attempts(Device.PHONE,
                Gpu.orderDrivers(mali, Gpu.DriverMode.AUTO, false, autoPanvkSaved, autoStamp),
                true, false);
        Gpu.promoteRemembered(autoPanvk, autoPanvkSaved, autoStamp);
        checkAttempt(autoPanvk.get(0), Gpu.Driver.PANVK, true, false, Gpu.Probe.EXPERIMENTAL);

        // Pre-fix records stamped without a driver mode do not match Auto after an upgrade.
        List<String> legacyPanvk = Arrays.asList("panvk", base, "small");
        if (!Gpu.orderDrivers(mali, Gpu.DriverMode.AUTO, false, legacyPanvk, autoStamp)
                .equals(Arrays.asList(Gpu.Driver.SYSTEM, Gpu.Driver.PANVK)))
            throw new AssertionError("legacy unstamped-mode PanVK record matched Auto");

        // Switching Auto -> Turnip -> Auto must not leave Auto stuck on Turnip.
        List<Gpu.Driver> adreno = Arrays.asList(Gpu.Driver.SYSTEM, Gpu.Driver.TURNIP);
        Files.write(driver.toPath(), Arrays.asList("turnip", turnipStamp));
        boolean preferAfterTurnip = Gpu.preferTurnip(home, autoStamp, Device.PHONE, false);
        if (preferAfterTurnip) throw new AssertionError("explicit Turnip stuck in preferTurnip");
        if (!Gpu.orderDrivers(adreno, Gpu.DriverMode.AUTO, preferAfterTurnip,
                Arrays.asList("turnip", turnipStamp), autoStamp)
                .equals(Arrays.asList(Gpu.Driver.SYSTEM, Gpu.Driver.TURNIP)))
            throw new AssertionError("Auto stayed on explicit Turnip");

        // Switching Auto -> System -> Auto on a Turnip-preferred SoC restores the SoC preference,
        // while a system fallback recorded under Auto still sticks in Auto.
        Files.write(driver.toPath(), Arrays.asList("system", systemStamp));
        if (!Gpu.preferTurnip(home, autoStamp, Device.PHONE, true))
            throw new AssertionError("explicit System suppressed SoC Turnip preference after returning to Auto");
        Files.write(driver.toPath(), Arrays.asList("system", autoStamp));
        if (Gpu.preferTurnip(home, autoStamp, Device.PHONE, true))
            throw new AssertionError("Auto system fallback did not suppress SoC Turnip preference");

        // On Mac, rt-device-lost falls back to Turnip under Auto, while a System-mode record
        // does not carry across into a fresh Auto boot.
        Files.write(log.toPath(), Arrays.asList("reims-vgpu: device lost (rt-device-lost)"));
        if (!Gpu.preferTurnip(home, autoStamp, Device.MAC, false))
            throw new AssertionError("Mac rt-device-lost did not prefer Turnip under Auto");
        Files.write(driver.toPath(), Arrays.asList("system", systemStamp));
        if (Gpu.preferTurnip(home, autoStamp, Device.MAC, false))
            throw new AssertionError("Mac System-mode record carried into Auto");

        // Passing a snapshotted record into preferTurnip() must not re-read gpu-driver from disk.
        List<String> snapshottedTurnip = Arrays.asList("turnip", autoStamp);
        List<String> snapshottedSystem = Arrays.asList("system", autoStamp);
        Files.write(driver.toPath(), Arrays.asList("panvk", panvkStamp));
        if (!Gpu.preferTurnip(home, snapshottedTurnip, autoStamp, Device.PHONE, false))
            throw new AssertionError("snapshotted Turnip record ignored in preferTurnip");
        if (!Gpu.preferTurnip(home, snapshottedSystem, autoStamp, Device.MAC, false))
            throw new AssertionError("snapshotted Mac system record ignored in preferTurnip");
        Files.deleteIfExists(log.toPath());
        Files.deleteIfExists(driver.toPath());
    }

    private static void checkDriverCache(File home) throws Exception {
        File cache = new File(home, ".cache"), marker = new File(home, ".cache-version");
        File rt = new File(cache, "reims-vgpu-rt"), mesa = new File(cache, "mesa");
        File records = ShaderPrecompile.dir(home), force = new File(records, "force");
        String name = String.format("pipelines-%064x", 1);
        String old = "v2|old.apk|1:2|3:4|5:6|system", now = "v2|new.apk|7:8|9:0|5:6|system";
        String key = java.util.Base64.getEncoder().encodeToString(new byte[32]);
        File blob = new File(rt, name);
        Files.createDirectories(new File(rt, "g1").toPath());
        Files.createDirectories(mesa.toPath());
        Files.write(blob.toPath(), new byte[] { 42 });
        Files.createFile(new File(rt, name + ".tmp").toPath());
        Files.createFile(new File(rt, "g1/" + name).toPath());
        Files.createFile(new File(mesa, name).toPath());
        Files.createDirectory(new File(rt, name.replace('1', '2')).toPath());
        if (File.separatorChar == '/')
            Files.createSymbolicLink(new File(rt, name.replace('1', '3')).toPath(), blob.toPath());
        Gpu.updateCaches(home, marker, Arrays.asList(old, key), now, "changed");
        if (!Arrays.equals(Files.readAllBytes(blob.toPath()), new byte[] { 42 })
                || rt.list().length != 1 || mesa.exists() || !force.isFile())
            throw new AssertionError("only regular top-level driver blobs survive a GPU update");
        for (List<String> previous : Arrays.asList(Arrays.asList(old + "-ota", key),
                Arrays.asList("v1|old.apk|1:2|3:4|5:6|system", key), Arrays.asList("broken", key),
                Arrays.asList(old, "truncated"))) {
            Files.createDirectories(rt.toPath());
            Files.write(blob.toPath(), new byte[] { 42 });
            Gpu.updateCaches(home, marker, previous, now, "changed");
            if (rt.exists()) throw new AssertionError("driver blob survived a full reset");
        }
        Files.createDirectories(rt.toPath());
        Files.createFile(blob.toPath());
        Gpu.updateCaches(home, marker, Arrays.asList(old, key), now, null);
        if (rt.exists()) throw new AssertionError("driver blob survived an unknown GPU key");
        Files.delete(force.toPath());
        Files.delete(records.toPath());
        Files.delete(cache.toPath());
    }

    private static void checkCacheReset(File home) throws Exception {
        File cache = new File(home, ".cache"), marker = new File(home, ".cache-version");
        File records = ShaderPrecompile.dir(home), force = new File(records, "force");
        File kept = new File(records, "record");
        Files.createDirectories(records.toPath());
        Files.createFile(kept.toPath());
        Files.write(marker.toPath(), Arrays.asList("old"));
        Files.createFile(cache.toPath());
        try {
            Gpu.updateCaches(home, marker, Files.readAllLines(marker.toPath()), "new", "key");
            throw new AssertionError("invalid cache root accepted");
        } catch (java.io.IOException expected) {
            if (marker.exists()) throw new AssertionError("failed cleanup left a reusable marker");
            if (force.exists()) throw new AssertionError("failed cleanup requested replay");
        }
        Files.delete(cache.toPath());
        File rt = new File(cache, "reims-vgpu-rt"), mesa = new File(cache, "mesa");
        for (File f : Arrays.asList(rt, mesa)) {
            Files.createDirectories(f.toPath());
            Files.createFile(new File(f, "stale").toPath());
        }
        Gpu.updateCaches(home, marker, java.util.Collections.emptyList(), "new", "key");
        if (rt.exists() || mesa.exists() || !Files.readAllLines(marker.toPath()).equals(Arrays.asList("new", "key")))
            throw new AssertionError("cache retry");
        if (!force.isFile() || !kept.isFile()) throw new AssertionError("retry lost shader replay");
        Files.delete(force.toPath());
        Files.createDirectory(rt.toPath());
        Files.createDirectory(mesa.toPath());
        Gpu.updateCaches(home, marker, Files.readAllLines(marker.toPath()), "again", "key");
        if (!rt.exists() || !mesa.exists() || !Files.readAllLines(marker.toPath()).equals(Arrays.asList("again", "key")))
            throw new AssertionError("same GPU inputs lost the cache on reinstall");
        if (force.exists()) throw new AssertionError("unchanged GPU inputs requested replay");
        Gpu.updateCaches(home, marker, Files.readAllLines(marker.toPath()), "changed", "other");
        if (rt.exists() || mesa.exists()) throw new AssertionError("different GPU inputs kept stale cache");
        if (!force.isFile() || !kept.isFile()) throw new AssertionError("GPU change lost shader replay");
        Files.delete(force.toPath());
        Files.createDirectory(rt.toPath());
        Gpu.updateCaches(home, marker, Files.readAllLines(marker.toPath()), "unknown", null);
        if (marker.exists() || rt.exists()) throw new AssertionError("unknown GPU inputs accepted");
        if (!force.isFile()) throw new AssertionError("cache wipe without a key missed replay");
        Files.delete(force.toPath());
        Files.delete(kept.toPath());
        Files.delete(records.toPath());
        Files.delete(cache.toPath());
    }

    private static void checkRenderBoxGpu() {
        if (!Gpu.supportsRenderBoxGpu(new Gpu.Attempt(Gpu.Driver.SYSTEM, false, false, Gpu.Probe.YES)))
            throw new AssertionError("expected RenderBox GPU enabled on full-floor system driver");
        Gpu.Attempt[] disabled = {
            null,
            new Gpu.Attempt(Gpu.Driver.SYSTEM, true, false, Gpu.Probe.YES),
            new Gpu.Attempt(Gpu.Driver.SYSTEM, true, true, Gpu.Probe.APPS),
            new Gpu.Attempt(Gpu.Driver.SYSTEM, false, false, Gpu.Probe.APPS),
            new Gpu.Attempt(Gpu.Driver.SYSTEM, true, false, Gpu.Probe.SERVICES),
            new Gpu.Attempt(Gpu.Driver.TURNIP, false, false, Gpu.Probe.YES),
            new Gpu.Attempt(Gpu.Driver.PANVK, false, false, Gpu.Probe.EXPERIMENTAL),
            new Gpu.Attempt(Gpu.Driver.PANVK, true, false, Gpu.Probe.EXPERIMENTAL),
        };
        for (Gpu.Attempt a : disabled) {
            if (Gpu.supportsRenderBoxGpu(a))
                throw new AssertionError("expected RenderBox GPU disabled for " + (a == null ? "null" : a.name() + "/" + a.probe));
        }
    }

    private static void checkVibrancy(Device device, Gpu.Attempt attempt, boolean expected) {
        List<String> options = new java.util.ArrayList<>();
        Gpu.addRenderingEnvironment(options, device, attempt);
        boolean clamped = java.util.Collections.indexOfSubList(options,
                Arrays.asList("--system-env", "CA_VIBRANT_CLAMP_LIMIT=1")) >= 0;
        if (clamped != expected)
            throw new AssertionError("vibrancy clamp for " + device + "/" + attempt.probe);
    }

    private static void checkHostIsolation(File log) throws Exception {
        java.util.Set<String> sockets = new java.util.HashSet<>();
        for (boolean probe : new boolean[]{false, true, false, true}) {
            String socket = Gpu.newSocket(probe);
            if (!socket.startsWith("@") || socket.getBytes("UTF-8").length >= 108
                    || !sockets.add(socket) || socket.equals("@dev.idroid.panel.gpu")
                    || socket.equals("@dev.idroid.panel.gpu-probe"))
                throw new AssertionError("host socket " + socket);
        }
        Files.write(log.toPath(), Arrays.asList("the device is below the runtime's floor: it lacks VK_KHR_swapchain"));
        if (!Gpu.missingCapabilities(log, 0)) throw new AssertionError("explicit capability refusal");
        long from = log.length();
        Files.write(log.toPath(), Arrays.asList("gpu-host: cannot listen on @dev.idroid.panel.gpu: Address already in use"),
                java.nio.file.StandardOpenOption.APPEND);
        if (Gpu.missingCapabilities(log, from)) throw new AssertionError("stale refusal after socket error");
        Files.delete(log.toPath());
        if (Gpu.missingCapabilities(log, 0)) throw new AssertionError("missing log");
    }

    private static void checkProbeMessages() {
        for (Device device : Device.values()) {
            if (Gpu.Probe.YES.message(device, false) != R.string.gpu_ok
                    || Gpu.Probe.APPS.message(device, false) == R.string.gpu_unsupported
                    || Gpu.Probe.EXPERIMENTAL.message(device, false) == R.string.gpu_unsupported)
                throw new AssertionError("successful probe marked unsupported on " + device);
            if (Gpu.Probe.FAILED.message(device, false) != R.string.gpu_check_failed
                    || Gpu.Probe.NO_HOST.message(device, false) != R.string.gpu_required_build
                    || Gpu.Probe.REFUSED.message(device, false) != R.string.gpu_unsupported
                    || Gpu.Probe.REFUSED.message(device, true) != R.string.gpu_refused)
                throw new AssertionError("inconclusive check, missing host or refusal on " + device);
        }
    }

    public static void main(String[] args) throws Exception {
        checkDriverPolicy();
        checkProbeMessages();
        checkAttempts();
        checkCachedDriver("none");
        checkCachedDriver("system/small (stamp matches)", "system", "install fingerprint AUTO", "small");
        checkCachedDriver("system/small (stale)", "system", "install fingerprint PANVK", "small");
        checkCachedDriver("turnip/adapt (stale)", "turnip", "other fingerprint AUTO", "adapt");
        checkCachedDriver("panvk (stamp matches)", "panvk", "install fingerprint AUTO");
        checkCachedDriver("custom (stamp matches)", "custom", "install fingerprint AUTO");
        checkCachedDriver("invalid", "turnip");
        checkCachedDriver("invalid", "unknown", "private");
        checkCachedDriver("invalid", "system", "private", "unexpected");
        checkCachedDriver("invalid", "panvk", "private", "adapt", "extra");
        checkDriverOrder();
        checkRenderBoxGpu();
        Gpu.Attempt system = new Gpu.Attempt(Gpu.Driver.SYSTEM, false, false, Gpu.Probe.YES);
        checkVibrancy(Device.PHONE, system, true);
        checkVibrancy(Device.PAD, new Gpu.Attempt(Gpu.Driver.PANVK, true, false, Gpu.Probe.EXPERIMENTAL), true);
        checkVibrancy(Device.PHONE, new Gpu.Attempt(Gpu.Driver.SYSTEM, true, true, Gpu.Probe.APPS), false);
        checkVibrancy(Device.MAC, system, false);
        checkVibrancy(Device.WATCH, system, false);
        // At 8 GB there is no memory warning. The CPU result alone keeps the notice.
        if (!Gpu.Probe.SERVICES.cpuRendering() || !Gpu.Probe.NO_HOST.cpuRendering()
                || !Gpu.Probe.REFUSED.cpuRendering() || !Gpu.Probe.FAILED.cpuRendering() || Gpu.Probe.YES.cpuRendering()
                || Gpu.Probe.EXPERIMENTAL.cpuRendering()
                || Gpu.Probe.APPS.cpuRendering()) throw new AssertionError("CPU performance notice");
        File home = Files.createTempDirectory("gpu-driver").toFile();
        File driver = new File(home, "gpu-driver"), log = new File(home, "gpu-host.log");
        File isp = new File(home, "root/System/Library/MediaCapture/ISP.mediacapture");
        try {
            checkCacheReset(home);
            checkDriverCache(home);
            checkAdapterCompositor(home, log);
            checkHostIsolation(log);
            checkDriverModeStamp(home, driver, log);
            checkCustomDriverValidation(home);
            String socket = Gpu.newSocket(false);
            List<String> expected = new java.util.ArrayList<>(Arrays.asList(
                    "--gpu", socket, "--gpu-only", "MercuryPosterExtension",
                    "--gpu-only", "CollectionsPoster"));
            if (!Gpu.serviceOptions(home, socket, true, true).equals(expected)) throw new AssertionError("no ISP");
            List<String> noCapture = Arrays.asList("--gpu", socket,
                    "--gpu-not", "cameracaptured");
            if (!Gpu.serviceOptions(home, socket, false, true).equals(noCapture)) throw new AssertionError("no ISP, full");
            Files.createDirectories(isp.getParentFile().toPath());
            Files.createFile(isp.toPath());
            if (!Gpu.serviceOptions(home, socket, true, false).equals(expected)) throw new AssertionError("off, restricted");
            if (!Gpu.serviceOptions(home, socket, false, false).equals(noCapture)) throw new AssertionError("off, full");
            if (!Gpu.serviceOptions(home, socket, false, true).equals(Arrays.asList("--gpu", socket)))
                throw new AssertionError("on again, full");
            expected.addAll(Arrays.asList("--gpu-only", "cameracaptured"));
            if (!Gpu.serviceOptions(home, socket, true, true).equals(expected)) throw new AssertionError("ISP preview");
            if (!Gpu.preferTurnip(null, "current", Device.PHONE, true)) throw new AssertionError("unstamped null home");
            if (!Gpu.preferTurnip(home, "current", Device.PHONE, true)) throw new AssertionError("unstamped soc");
            Files.write(driver.toPath(), Arrays.asList("system", "old"));
            if (!Gpu.preferTurnip(home, "current", Device.PHONE, true)) throw new AssertionError("upgrade from old system stamp");
            Files.write(driver.toPath(), Arrays.asList("system", "current"));
            if (Gpu.preferTurnip(home, "current", Device.PHONE, true)) throw new AssertionError("explicit system overrides soc");
            if (Gpu.preferTurnip(home, "current", Device.MAC)) throw new AssertionError("no log");
            Files.write(log.toPath(), Arrays.asList("reims-vgpu: device lost (rt-device-lost)"));
            if (!Gpu.preferTurnip(home, "current", Device.MAC)) throw new AssertionError("lost GPU");
            if (Gpu.preferTurnip(home, "new", Device.MAC)) throw new AssertionError("update");
            if (Gpu.preferTurnip(home, "current", Device.PHONE)) throw new AssertionError("phone");
            Files.write(driver.toPath(), Arrays.asList("turnip", "current"));
            if (!Gpu.preferTurnip(home, "current", Device.PHONE)) throw new AssertionError("remembered");
            Files.write(driver.toPath(), Arrays.asList("turnip", "current", "small"));
            if (!Gpu.preferTurnip(home, "current", Device.PHONE)) throw new AssertionError("remembered small");
            Files.write(driver.toPath(), Arrays.asList("system", "current", "adapt"));
            if (!Gpu.preferTurnip(home, "current", Device.MAC)) throw new AssertionError("lost adapted GPU");
            Files.write(driver.toPath(), Arrays.asList("panvk", "current"));
            if (Gpu.preferTurnip(home, "current", Device.PHONE)) throw new AssertionError("panvk");
            if (!Gpu.hostFlags(home).isEmpty()) throw new AssertionError("missing gpu-host.args");
            if (!Gpu.needsIdentityPanel(Device.PAD, null))
                throw new AssertionError("iPad must wait for identity before GPU mode");
            if (!Gpu.needsIdentityPanel(Device.PHONE, null))
                throw new AssertionError("phone without display must wait for identity");
            if (Gpu.needsIdentityPanel(Device.PHONE, new PhoneDisplay(390, 3)))
                throw new AssertionError("phone with PhoneDisplay should overlap GPU startup");
            if (Gpu.needsIdentityPanel(Device.WATCH, null))
                throw new AssertionError("watch does not read identity panel");
            if (Gpu.needsIdentityPanel(Device.MAC, null))
                throw new AssertionError("mac does not read identity panel");
            File argsFile = new File(home, "gpu-host.args");
            try {
                Files.write(argsFile.toPath(), Arrays.asList(""));
                if (!Gpu.hostFlags(home).isEmpty()) throw new AssertionError("empty gpu-host.args");
                Files.write(argsFile.toPath(), Arrays.asList("-v", "--trace"));
                if (!Gpu.hostFlags(home).equals(Arrays.asList("-v", "--trace")))
                    throw new AssertionError("populated gpu-host.args");
            } finally {
                Files.deleteIfExists(argsFile.toPath());
            }
        } finally {
            for (File f = isp; !f.equals(home); f = f.getParentFile()) Files.deleteIfExists(f.toPath());
            Files.deleteIfExists(log.toPath());
            Files.deleteIfExists(driver.toPath());
            Files.delete(home.toPath());
        }
    }
}
