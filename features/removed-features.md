# Removed Features (Pixel 9a Slim Fork)

This fork strips upstream Square down to a minimal build tailored for a single **Pixel 9a** running **Android 15+ (`arm64-v8a`)**.

## 1. Non-English Localization
- **Removed:** All non-English resource directories (`app/src/main/res/values-*`), `locales_config.xml`, `LanguageStore`, runtime locale wrapping (`MainActivity`, `WebSdkActivity`, `MediaBrowseTree`), and language selection screens in onboarding and settings.
- **Kept:** English (`res/values/`) only.

## 2. YouTube Music / InnerTube Source
- **Removed:**
  - The `:innertube` Gradle module (`innertube/`, `settings.gradle.kts`, `gradle/libs.versions.toml`, `app/build.gradle.kts`).
  - All YouTube backend classes (`backend/youtube/*` including `YouTubeBackend`, `YouTubeAccount`, `YouTubePlayerFactory`, `YouTubeVideoMode`, `NewPipeDownloader`, `SponsorBlock`, `SongCounterparts`, etc.).
  - YouTube history/downloads/onboarding/switching (`YouTubeListening*`, `YouTubeDownloads`, `BackendChoiceScreen`, `SignInHint`, `DownloadHandoff`, `SetupPreview`).
- **Kept:** Spotify-only source (`librespot` + Web Playback SDK fallback), Spotify Connect, Spotify DJ, Spotify Video + Picture-in-Picture, and Spotify Canvas.

## 3. Non-Equalizer Audio DSP
- **Removed:**
  - C++ Bungee time-stretching / pitch-shifting native code (`app/src/main/cpp/`, `native-dsp/`) and CMake build wiring.
  - `BungeeAudioProcessor`, `Stretcher`, `CentreExtractor`, `KaraokeDial`, `PlayerReverb`, `ReverbTuning`, `EffectPresets`, `AudioEffects`, and `EffectQualityStore`.
  - Speed, pitch, reverb, karaoke, effect preset, and DSP quality controls across playback, service, panel, and settings.
- **Kept:** [`EqualizerAudioProcessor`](../app/src/main/java/dev/lelonio/square/playback/EqualizerAudioProcessor.kt) (per-output multi-band equalizer), lyrics timing delay slider, and sleep timer.

## 4. Apple Music Animated Covers & Catalogue Artwork
- **Removed:**
  - `AppleCatalog`, `MotionCover`, `motion_cover.xml`, and `media3-exoplayer-hls`.
  - Cover source selection (`CoverSource` / `animatedCoverSource`), `AppleCatalog` album/artist/hero/logo lookups (`dressPage`, `loadNowPlayingArt`, `prefetchArt`), and Apple artwork download caching.
- **Kept:** Spotify artwork & ambient color extraction, Spotify Canvas looping clips, and Spotify Music Videos (`media3-exoplayer-dash`).

## 5. Pre-API 35, Non-`arm64` & Low-End Fallbacks
- **Removed:**
  - Support below Android 15 (`minSdk` raised from 26 to **35**; Cargo NDK platform raised to `-P 35`).
  - `armeabi-v7a`, universal APK splits, and the `square.allAbis` build option.
  - `READ_EXTERNAL_STORAGE` (`maxSdkVersion="32"`) permission.
  - Lower-density launcher mipmaps (`mipmap-mdpi`, `mipmap-hdpi`, `mipmap-xhdpi`).
  - `GlassProfile.Performance`, low-RAM fallbacks (`isLowRamDevice`, Coil `allowRgb565`), and `< 35` `Build.VERSION.SDK_INT` runtime compatibility branches across glass rendering, audio routing, local media queries, downloads, refresh-rate selection, notifications, and diagnostics.
- **Kept:** Full hardware `RenderEffect` / AGSL Liquid Glass (`Balanced` and `Quality` profiles), `arm64-v8a`-only native build, `READ_MEDIA_AUDIO`, and `xxhdpi`/`xxxhdpi`/`anydpi-v26` launcher icons.

## 6. Non-Spotify Lyrics Providers
- **Removed:**
  - All third-party online lyrics providers (`Amll`, `BetterLyrics`, `KuGou`, `Lossless`, `LrcLib`, `LyricsOvh`, `NetEase`, `SpicyLyrics`), `LocalLyrics`, `Ttml`, `TrackTitle`, and `LyricsLibrary` multi-source orchestration.
  - Lyrics source picker, `LyricsCredit` / `LyricsCreditLine`, preferred lyrics source, Spicy Lyrics API key, and local `.lrc` folder settings.
- **Kept:** Spotify lyrics via [`SpotifyLyrics`](../app/src/main/java/dev/lelonio/square/backend/lyrics/SpotifyLyrics.kt) (`Catalog.lyrics` with in-memory and `DownloadExtras` caching), Animated/Classic lyrics style toggle, ICU romanization (`Romanize`), and opt-in lyrics translation (`Translate`).

## 7. Soloist Playback Engine & Spotify Jam
- **Removed:**
  - Soloist engine, runtime, CDN downloader, ZeroConf NSD announcer, and player (`playback/soloist/*`, `SoloistSetup`, `SoloistGuide`, `SoloistProbe`).
  - Bundled glibc/PulseAudio/seccomp shims (`soloist/` and `app/src/soloist/jniLibs/arm64-v8a/libsq*.so`), `useLegacyPackaging`, and `Soloist` engine switcher in onboarding and settings.
  - Soloist-only lossless FLAC / USB DAC bit-perfect float path (`HiFi`, `AudioOutput.writeFloat`, `AudioLevel.ofFloats`) and engine handover/overlap hooks (`HIDE_DEVICE`, `KEEP_SOUNDING`, `setConnectHidden`, `setKeepSounding`, `Mixes.soloistMixing`/`offHere`, `PlaybackService.handOver`).
  - **Spotify Jam** (`Jam`, `JamSection`, `socialsession` link handling, `ACTION_SEND` share filter, `zxing` & `play-services-code-scanner` QR dependencies).
- **Kept:** `librespot` + Web Playback SDK fallback, Spotify Connect (including remote play-on-device via [`RemoteConnect`](../app/src/main/java/dev/lelonio/square/data/RemoteConnect.kt)), Spotify DJ with voice, Smart Shuffle, `Mixes` (playlist mixes/automix on `librespot`), volume normalisation, and stream quality badge/picker.

## 8. Scroll-Folding Bottom Bar
- **Removed:**
  - Scroll-driven inline/collapsed bottom bar transition (`FloatingTabBar`, `GeometricFloatingTabBar`, `FoldGeometry`, `GooeyTransition`, `ScrollActivity` fold/top callbacks, `barFolds` preference in [`GlassStore`](../app/src/main/java/dev/lelonio/square/data/GlassStore.kt), and the "Bar folds away" toggle in [`SettingsScreen`](../app/src/main/java/dev/lelonio/square/ui/settings/SettingsScreen.kt)).
- **Kept:** Persistent always-expanded [`FloatingMiniPlayer`](../app/src/main/java/dev/lelonio/square/ui/player/FloatingMiniPlayer.kt) (artwork, track/artist, Skip Forward + Play/Pause buttons, progress bar) stacked above the full 5-tab [`SquareBottomBar`](../app/src/main/java/dev/lelonio/square/ui/glass/SquareBottomBar.kt) / [`LiquidBottomTabs`](../app/src/main/java/dev/lelonio/square/ui/glass/LiquidBottomTabs.kt), including the Search tab to search input field morph.

## 9. Settings Support / Donation Links
- **Removed:**
  - Ko-fi "Support development" tile in [`SettingsScreen`](../app/src/main/java/dev/lelonio/square/ui/settings/SettingsScreen.kt) (`SettingsIndex` / `SupportTile`), the Ko-fi row under "Developed by" in `SettingsPage.About`, `KOFI_URL`, and the `support_development` string.
- **Kept:** Developer GitHub attribution row and Help/Feedback links in `SettingsPage.About`.

## 10. Android Auto Voice & Browse Search
- **Removed:** `MediaBrowseTree.onSearch`, `onGetSearchResult`, `search`, `searchNode`, `SEARCH_PREFIX`/`SEARCH_LIMIT`, and `COMMAND_CODE_LIBRARY_SEARCH`/`COMMAND_CODE_LIBRARY_GET_SEARCH_RESULT` advertisement in `onConnect`.
- **Kept:** In-app Search tab, Android Auto browse tree, transport controls, Shuffle/Like/Radio custom buttons, and playback resumption.
