# PocketStream

**Lightweight, Fully Offline Android Media Server & Multi-Device Streaming Platform**

PocketStream turns any Android phone into an offline local media server over its Wi-Fi hotspot. Connected devices (Windows PC, tablets, other phones) browse a Netflix-style library and stream movies and TV series in any modern browser—with **zero internet, zero cloud accounts, zero telemetry, and zero external APIs**.

---

## Key Capabilities

1. **100% Offline Architecture**
   - No Firebase, analytics, ads, cloud sync, or online metadata/poster fetching.
   - `network_security_config.xml` disables outbound cleartext traffic (`INTERNET` permission is used strictly to bind the local `ServerSocket` on the hotspot/LAN).
   - Local SQLite database (`pocketstream.db`, WAL mode) stores library metadata, subtitles, settings, and per-device playback history.

2. **Recursive SAF Scanning & Codec Inspection**
   - Select one or more root folders via Android Storage Access Framework (`OpenDocumentTree`).
   - Incrementally scans nested subfolders for `.mp4`, `.mkv`, `.avi`, `.mov`, `.m4v`, `.webm`, `.3gp`, `.ts`, `.mpeg`, `.mpg`.
   - Never copies, moves, or deletes original files.
   - Detects duplicate files and checks real device decoder capabilities via `MediaCodecList`.

3. **Offline Movie & TV Series Classification**
   - Automatically identifies Movies (`Interstellar (2014).mkv`), TV Series/Seasons/Episodes (`Breaking.Bad.S01E02.720p.mkv`, `Dark/Season 02/Dark - S02E03 - Ghosts.mp4`), and folder genres (`Movies/Sci-Fi/...`).
   - Includes manual classification & metadata editing for any video.

4. **Embedded HTTP/1.1 + Range + WebSocket Server (`port 8080`)**
   - Pure-Kotlin `ServerSocket` server (no heavy backend framework) running inside `StreamingForegroundService`.
   - Full RFC 7233 HTTP `Range` (`206 Partial Content`) seeking using bounded `64 KB` buffered file descriptor streaming (never loads entire videos into RAM).
   - Configurable simultaneous stream limit (`Semaphore`) and random 6-digit LAN PIN authentication + session tokens + path traversal protection.

5. **Independent Audio/Video Modes & Android Phone as Wireless Speaker**
   - Each connected device has its own independent session ID and playback state.
   - Supported output modes per device:
     - `VIDEO_AUDIO`: synchronized video + audio.
     - `VIDEO_ONLY`: renders video while muting browser audio.
     - `AUDIO_ONLY`: unloads `<video>` completely and streams only demuxed audio (`/api/stream-audio/{id}` — ADTS-AAC zero-reencode or WAV PCM fallback) to `<audio>`.
     - `DISABLED`: pauses and unloads active media elements.
   - **Android Audio Output for PC Video**: switching Audio Speaker to **Android Phone** mutes the PC browser (`VIDEO_ONLY`) and runs `AndroidAudioSyncEngine` (`MediaExtractor` + `MediaCodec` + `AudioTrack`) on the phone, reading only the local audio track and staying locked to the PC's WebSocket timeline with `PlaybackParams` drift correction.

6. **Local Subtitles**
   - Automatically discovers sidecar `.srt`, `.vtt`, `.ass`, and `.ssa` files.
   - Converts subtitles locally to WebVTT (`/api/subtitles/{id}?track=0`) for browsers and renders timed subtitle cues on the Android local player.

---

## Project Structure

- `app/src/main/java/com/pocketstream/app/model/Models.kt` — Core data models
- `app/src/main/java/com/pocketstream/app/data/db/` — `PocketStreamDbHelper.kt`, `MediaRepository.kt`
- `app/src/main/java/com/pocketstream/app/scanner/` — `MediaScanner.kt`, `MediaClassifier.kt`, `CodecCapabilityDetector.kt`, `SubtitleConverter.kt`
- `app/src/main/java/com/pocketstream/app/thumbnails/ThumbnailManager.kt` — Throttled on-demand frame extraction + bounded RAM/disk LRU cache
- `app/src/main/java/com/pocketstream/app/server/` — `PocketHttpServer.kt`, `HttpRangeParser.kt`, `WebSocketHandler.kt`, `SecurityManager.kt`, `StreamingForegroundService.kt`
- `app/src/main/java/com/pocketstream/app/playback/` — `SessionManager.kt`, `AndroidAudioSyncEngine.kt`, `AudioStreamExtractor.kt`, `LocalPlayerActivity.kt`
- `app/src/main/java/com/pocketstream/app/ui/` — `MainActivity.kt`, `HomeFragment.kt`, `LibraryBrowseFragment.kt`, `RemoteControlFragment.kt`, `SettingsFragment.kt`, `MediaAdapters.kt`, `MediaDialogs.kt`
- `app/src/main/assets/web-player/` — `index.html`, `style.css`, `player.js`

---

## Build Instructions

1. Ensure Android SDK (`compileSdk 35`, `build-tools 35.0.0`) and JDK 17+ are configured (see `local.properties`).
2. Run unit tests and assemble the minified, resource-shrunk release APK:
   ```bash
   ./gradlew testDebugUnitTest assembleRelease
   ```
3. Output release APK path:
   `app/build/outputs/apk/release/app-release.apk`

*(For production distribution, create `pocketstream-release.jks` in the project root or configure `POCKETSTREAM_STORE_PASSWORD`, `POCKETSTREAM_KEY_ALIAS`, `POCKETSTREAM_KEY_PASSWORD` environment variables.)*

---

## Testing Instructions

### 1. Automated JVM Unit Tests
```bash
./gradlew testDebugUnitTest
```
Covers filename/TV classification, `.srt`/`.ass` -> WebVTT conversion, RFC 7233 HTTP Range parsing, RFC 6455 WebSocket handshake & framing, PIN/token auth, path traversal blocking, and LAN IP validation.

### 2. Real-Device Hotspot & Audio Sync Testing
1. Install `app-release.apk` on an Android phone (Android 8.0+).
2. Enable **Airplane Mode**, then turn on **Portable Wi-Fi Hotspot**.
3. Open **PocketStream**, tap **Select Media Folder**, and pick a folder containing movies, TV series (`Show/Season 01/S01E01.mkv`), and `.srt`/`.ass` subtitles.
4. Tap **Start Server**. Note the LAN URL (e.g., `http://192.168.43.1:8080`) and 6-digit PIN.
5. Connect a Windows PC and/or second phone to the hotspot and open the URL in a browser.
6. Enter the PIN, play a movie on the PC, and verify:
   - Seeking jumps cleanly via `206 Partial Content`.
   - A second device can simultaneously browse and play a different title.
   - Switching **Output Mode** to `Audio Only` switches to `<audio>` playback without video decoding.
   - Switching **Audio Speaker** to `Android Phone` mutes the PC browser (`Video Only`) and plays synchronized audio from the Android phone speakers; seeking or pausing on either PC or Android Remote Control keeps both synchronized.
