# LowSpec Deck

Open-source Android app that aims to run compatible Windows games on 4-6 GB ARM64 phones through a minimal Linux userspace (PRoot), CPU translation (Box64 / FEX-Emu), Wine and graphics translation (DXVK). It is inspired by DroidDeck and built for low-spec hardware first.

**Status: Phase 1 of 6 (architecture and hardware detection).** The app detects the device, classifies it, and previews the configuration it would generate. It cannot launch games yet.

| Phase | Scope | State |
|---|---|---|
| 1 | Project, hardware profiler, config generator | done |
| 2 | Rootfs bootstrapper, resumable downloader, PRoot lifecycle | planned |
| 3 | JNI, display surface, Vulkan validation, driver selection | planned |
| 4 | Compose console UI, library, Room | planned |
| 5 | Quick access menu, HUD, virtual controller | planned |
| 6 | Controller forwarding, thermal and RAM tuning, benchmarks | planned |

## Build

Requires JDK 17 and the Android SDK (platform 34, build-tools 34.0.0). Android Studio works out of the box.

```bash
./gradlew testDebugUnitTest      # 116 JVM unit tests, no device needed
./gradlew assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

GitHub Actions builds the APK on every push (Actions tab, artifact `lowspec-deck-debug-apk`) and attaches it to a release when a `v*` tag is pushed.

## Layout

```
app/src/main/java/dev/lowspecdeck/
  model/      Detection<T>, Provenance, HardwareProfile, config models (pure Kotlin)
  hardware/   HardwareSource (interface), AndroidHardwareSource, HardwareProfiler, parsers, classifiers
  config/     DeviceClassifier, LowSpecConfigGenerator
  ui/         MainActivity, ReportFormatter (Phase 1 report screen)
app/src/test/ fakes, parser, profiler, classifier and generator tests
```

Detection (`hardware/`) and generation (`config/`) are separate. The generator is a pure function of its request: same input, same output, no device access.

## Design decisions

- **targetSdk 28.** Android 10+ blocks `execve()` of files in app data for apps targeting API 29+, and the PRoot runtime has to execute extracted binaries. Targeting 28 (as Termux does) allows it, so the app cannot be published on Google Play; use GitHub Releases or F-Droid. minSdk is 29. The profiler reports this as inferred, not verified.
- **Provenance everywhere.** Each fact is `DETECTED`, `INFERRED`, `USER_CONFIGURED` or `RUNTIME_VERIFIED`. Phase 1 never produces `RUNTIME_VERIFIED`.
- **Version-gated variables.** Box64, FEX and DXVK settings are only emitted for versions at or above the upstream version they were checked against (Box64 0.4.4 docs, FEX-2612.1 `Config.json.in`, DXVK 3.2.1 README and `dxvk.conf`). Unknown or older versions get no generated variables, plus a note.
- **No silent driver substitution.** Vulkan driver candidates are listed with a status; nothing is selected unless requested, and an inapplicable choice (for example Turnip on Mali or Xclipse) is rejected with an error.
- **Phase 1 uses no NDK.** Vulkan device extensions need native code and arrive in Phase 3.

## Known limitations (Phase 1)

- Vulkan version comes from system feature flags, not a driver query. Extensions are reported unavailable.
- GPU utilization, clocks and temperature, per-core CPU frequencies and global ZRAM changes are not available to unrooted apps; the app never reports or claims them.
- Only Arm Ltd. core IDs are named; other implementers are counted but unnamed.
- The RAM tiers and the Turnip 6xx/7xx range are heuristics, not guarantees. FEX-Emu inside PRoot is experimental and unconfirmed until Phase 2 runtime tests.
- Not yet tested on physical hardware. Unit tests use synthetic fixtures.
- Android 12+ may kill child processes of apps (phantom process limits); this matters from Phase 2 on.

## License

Apache-2.0. See [LICENSE](LICENSE).

## Phase 2 status: Linux runtime and bootstrapper

Implemented in `runtime/`: resumable HTTPS downloader (Range/If-Range, retry with backoff, SHA-256, atomic rename), safe tar.gz extractor (zip-slip, symlink and hardlink handling), ELF AArch64 check, atomic asset installer with failed-install recovery, rootfs bootstrapper (Ubuntu Base 24.04.5 arm64), PRoot command builder and process manager, runtime self-test, and a Runtime screen.

Pinned assets: PRoot build from green-green-avk/build-proot-android at commit 01f83b8, Ubuntu Base 24.04.5 arm64. Both are SHA-256 verified before use.

Limitations:
- targetSdk is 28 on purpose, because Android 10+ blocks executing binaries from app data for newer targets. The app is not Play-publishable.
- No foreground service. If Android kills the process, a download resumes from its .part file.
- Downloads are sequential, not parallel chunks.
- Hardlinks in archives fall back to copies. Android 12+ may kill child processes.
- The PRoot self-test needs a real device, and some devices may need seccomp acceleration disabled. Nothing is tested on hardware yet.
- Box64, FEX, Wine, graphics drivers and Steam are not pinned or installed. Steam login and game play are not implemented.

## Steam vertical slice (v0.3.0, experimental, untested on hardware)

What the code does:
- Installs Box64 (own CI build), x86 libs, Ubuntu packages via apt inside PRoot, Wine 10.12 staging WoW64 (Kron4ek build) and SteamCMD for Windows, each downloaded with SHA-256 verification before use.
- Sign in through SteamCMD running under Wine. The password is sent once over stdin and never stored or logged. Steam Guard and two-factor codes can be entered in the app. Prompt detection is heuristic; a raw console and free-text command box are always available.
- Install a game by App ID, then launch it with Wine on an Xvfb display shown in the app with touch and keyboard input through xdotool.
- Optional full Steam client: runs the official SteamSetup.exe under Wine with user-editable CEF flags (community-reported, not guaranteed).

Limitations:
- Nothing here has been run on a physical device. apt inside PRoot, Box64 plus Wine start-up and SteamCMD prompt handling are unverified.
- Rendering is software only (Xvfb/llvmpipe). No Vortek, Turnip, DXVK or Zink. Expect slow graphics.
- Games needing the Steam client for DRM or online services may not start through direct launch. Reading manifests gives no access to DRM, cloud or encrypted content.
- Needs roughly 2 GB free storage plus game size. The Steam client is heavy on 4 to 6 GB devices.
- No foreground service; Android 12+ may kill background processes. targetSdk is 28 so exec from app storage works; not Play-publishable.
- Controller forwarding, Compose console library with Room, and HUD are not done.
- 140 unit tests pass on the JVM.
