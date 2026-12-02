# GigaView Android

A native Android image viewer: explore many images together on a tiled, zoomable workspace, with optional access to a compatible WebGL tile server. It uses Android's hardware-accelerated canvas and region decoding, with no WebView or third-party runtime dependencies. Android **8.0 / API 26** or newer is required.

## Build and install

Open this directory in Android Studio, install SDK Platform 35 and Build Tools 35.0.0, sync, then run `app` on your phone or emulator. The project includes the Gradle wrapper; its JAR and distribution checksums match [Gradle's published checksums](https://gradle.org/release-checksums/).

From a terminal with JDK 17+ and an Android SDK installed:

```sh
export ANDROID_HOME=/path/to/Android/Sdk
./gradlew :app:assembleDebug :app:lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Alternatively set `sdk.dir=/absolute/path/to/Android/Sdk` in `local.properties`. Initial builds need network access to Gradle, Google Maven, and Maven Central. Build versions are pinned to AGP 8.9.2, Gradle 8.11.1, and compile/target SDK 35, following the [AGP compatibility requirements](https://developer.android.com/build/releases/agp-8-9-0-release-notes).

The GitHub Actions workflow builds and lints the app and uploads a debug APK when this project is hosted in a repository with Actions enabled. Debug APKs use the standard development signing key.

### Signed production APK

A dedicated RSA 3072-bit GigaView release key has been generated locally in `.signing/gigaview-release.p12`, with private environment settings in `.signing/credentials.env`. These files are ignored by version control and have owner-only permissions. Back up **both files** securely; future updates must use the same release key. Do not send the credentials or keystore with the APK.

With an Android SDK installed and build dependencies available, run:

```sh
sh scripts/build-release.sh
```

This loads the local signing settings, builds the non-debuggable release variant, runs release lint, and copies the signed APK to `dist/gigaview-release.apk`. The original Gradle output is `app/build/outputs/apk/release/app-release.apk`. Missing signing inputs fail the release build instead of silently producing an unsigned package. Release minification remains disabled.

On a fresh checkout, restore the backed-up `.signing` directory. For a separate, new application signing identity, `python3 scripts/generate-release-key.py` creates a key and credentials; it refuses to overwrite existing files. To supply an existing PKCS12 keystore instead, configure `GIGAVIEW_KEYSTORE`, `GIGAVIEW_STORE_PASSWORD`, `GIGAVIEW_KEY_ALIAS`, and `GIGAVIEW_KEY_PASSWORD`, with no local credentials file overriding them.

A verified signed **1.2 (version code 3)** release is available in `dist/gigaview-1.2-release.apk` and `dist/gigaview-release.apk`. It is signed with the local GigaView release key, with debugging disabled. Device performance and instrumentation remain unverified here.

When Gradle cannot open its local daemon socket, the installed SDK tools can build this dependency-free app directly:

```sh
sh scripts/build-release-sdk.sh
```

This fallback compiles fresh Java/resources, runs D8 in release mode, aligns the APK, signs it with APK v2/v3, and verifies both its certificate and non-debuggable manifest before replacing the output. It does not run Android lint or device tests. It supports the current dependency-free module; use Gradle if adding external Android libraries.

If Gradle reports that `/usr/lib/jvm/java-21-openjdk-amd64` lacks `JAVA_COMPILER`, the selected installation is missing its `bin/javac` executable. Install the full JDK and select it:

```sh
sudo apt install openjdk-21-jdk-headless
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
export PATH="$JAVA_HOME/bin:$PATH"
javac -version
sh scripts/build-release.sh
```

An existing full JDK 17 or 21 can also be selected through `JAVA_HOME`. The release script checks for the compiler before starting Gradle.

## Open images

- **Open images** uses Android's document picker and accepts multiple images.
- **Folder** grants access to a selected document tree and scans it recursively.
- **Cache** imports a prepared GigaView SQLite file, including both current (`file_id`, `jpeg_bytes`) and legacy (`fileid`, `data`) schemas.
- **Server** connects to the image manifest and tile endpoints of the existing WebGL server.
- Use **Share → GigaView** or **Open with → GigaView** from another Android app.

There is no broad storage permission. Picked documents use persistable read grants when the provider supports them. Shared images may have temporary grants and require reopening after a restart. Folder providers control which directories Android makes available; Android restricts access to some system and application directories.

Local sources use tiled region decoding for JPEG, PNG, WebP, and device-supported HEIF/AVIF. EXIF rotations and reflections are applied, including correct tile culling. PNG transparency is retained. Unsupported or unreadable files are skipped with a count. GIF, BMP, and TIFF are not supported as direct local sources; use the WebGL server for formats Pillow can read, or prepare a GigaView cache first. Animated images display a still frame through the server.

### Prepared SQLite caches

Choose the **SQLite file**, rather than its parent directory. The app streams a copy into private app storage, validates it, and opens it read-only. Source files are never modified, and missing original image files are fine when their tiles are prepared. The copy requires free storage roughly equal to the database size. **Refresh sources** recopies selected databases; **Reset workspace** removes private snapshots.

Copy a consistent SQLite snapshot. If the desktop cache is being written in WAL mode, use SQLite's backup API or close/checkpoint its writer before transferring the database file. The Android picker does not automatically include a separate `-wal` file. For a live desktop cache, use the server connection instead.

### Connect to the WebGL server

On your computer:

```sh
python3 /path/to/webgl-viewer/server.py --host 0.0.0.0 --port 8080 /path/to/images
# Or serve prepared tiles:
python3 /path/to/webgl-viewer/server.py --host 0.0.0.0 --port 8080 -d /path/to/cache.sqlite3
```

On the phone, choose **Server** and enter `http://YOUR_COMPUTER_LAN_IP:8080`. Both devices must be able to reach each other, and the computer's firewall must allow the port. On the standard Android emulator, use `http://10.0.2.2:8080`. With a USB-connected device you can instead run `adb reverse tcp:8080 tcp:8080` and connect to `http://127.0.0.1:8080`; the server can then retain its default loopback listener.

The app reads `/api/images` and `/api/tile/{id}/{level}/{x}/{y}` and honors initial layout/display defaults from the manifest. No image upload endpoint is used. HTTP is allowed for this local service; the existing server has no authentication, so expose it only on a trusted network.

**More → Live server refresh** sets a polling interval, or uses the server's `--watch` default for a newly opened workspace. Polling runs while the viewer is visible and preserves camera, selection, filtering, and workspace removals. **Refresh sources** manually rescans all sources and retries unavailable tiles. Local document trees and database snapshots refresh manually.

## Controls

| Action | Android control |
| --- | --- |
| Pan | Drag |
| Zoom around touch focus | Pinch; mouse wheel also works |
| Zoom around viewport center | `+` / `−` |
| Select | Tap |
| Toggle an image in selection | Long press, or enable **Select** and tap |
| Fit selection, or all visible images | **Fit** |
| One source pixel per physical display pixel | Double tap an image, or **1:1** |
| Filename search | Search field; case-insensitive regular expressions |
| Name / modified / path sorting, reverse, columns, spacing, filenames | **Arrange** |
| Isolate selected images | **More → Explore selection** |
| Return from selection workspace | **More → Show full workspace**, or Back |
| Separate viewer in Android Recents | **More → Duplicate workspace** / **Selection in new viewer** |
| Remove selected images from this workspace | **More → Remove selected from workspace** |
| Background, refresh, cache clearing, fullscreen | **More** |
| Exit fullscreen | Tap the status strip, or Back |

Removal never deletes a source file or database row. Selection survives filtering. Hidden selected images remain selected, and **Fit** uses visible selected images. Clearing search and selection does not undo removals; **Reset workspace** starts a fresh workspace.

External keyboard: arrows or I/J/K/L pan (Ctrl speeds up), W/S zoom, X fits, N sets original size, B cycles backgrounds, `/` focuses search, Delete removes selected images, and Escape clears selection/search or exits fullscreen. Ctrl E toggles keyboard selection: arrows move the yellow focus border and Enter toggles the focused image; Shift + arrows pans. 1/2/3 sort by name/modified/path, with Shift to reverse. O opens selection in a new viewer; Shift D duplicates the workspace. C clears tiles, F5 refreshes sources, and H opens controls. Press Done in search to return keyboard focus to the canvas.

## Rendering and saved state

Prepared SQLite tiles are still 256 pixels, but the renderer assembles them into **1024-pixel blocks** on three background workers. Blocks include a one-pixel gutter containing actual neighboring pixels, and shared screen edges are clipped to matching integer coordinates with antialiasing disabled. This removes background gaps between tiles and reduces draw calls. Block reads use indexed X-column seeks with bounded Y ranges. SQLite access covers only blob copying; decode/composition can run concurrently. An additional 8 MiB CPU tile LRU reuses decoded border pixels.

The main bitmap LRU uses one quarter of the maximum app heap, bounded to 16–128 MiB. Completed blocks remain reusable after panning out of view, while old cache generations are rejected. Coarse blocks and blocks nearest the viewport center have request priority. Existing fine blocks remain visible during gestures, and new fine reads wait until motion has settled for 80 ms. Ancestor levels supply fallback rather than reverting immediately to the coarsest overview. Local/HTTP source requests retain their 256-pixel protocol. Native decoder, temporary decode, graphics, and SQLite memory are additional to these budgets.

Drawing uses the equal-height row layout to skip offscreen rows and binary-search within a row. Matrices and rectangles are reused rather than allocated per image/tile each frame. Rendering is synchronized to Android animation frames; drag release supports inertial panning. Status text updates are capped to roughly eight per second in a fixed-height strip, keeping text formatting and layout work off the gesture path. Region decoders remain limited to four local images.

Canvas rendering wakes for input, completed tile reads, or resizing. It does not continuously redraw an idle view. The camera, sources, selection, regex, removals, selection workspace, and display settings are saved privately and restored after rotation or reopening. App backup is disabled. Each duplicated viewer has its own saved state and appears in Android Recents. Private database snapshots are shared between those viewers until refreshed; resetting a workspace retains snapshots referenced by another saved workspace. Console diagnostics and desktop process controls are not included.

## Verification

Run the platform-independent behavior tests without an SDK:

```sh
sh scripts/test-core.sh
```

This compiles and runs real Java checks for camera anchoring and limits, fit, layout, regex errors, sort order, clipping, partial pyramid tiles, and resolution selection. The script invokes the compiler via its Java main class, so it also works on installations with the compiler module but no `javac` launcher.

With an SDK and a connected device/emulator:

```sh
./gradlew :app:assembleDebug :app:lintDebug
./gradlew :app:connectedDebugAndroidTest
```

The dependency-free instrumentation runner reports standard instrumentation test events and checks local region decoding, all eight EXIF transforms, PNG transparency, partial edge tiles, current/legacy SQLite tile loading, unchanged source databases, and offline private snapshots. It also runs the core tests on Android.

For UI verification, open several differently shaped images, pinch and pan, select and fit, filter to hide and reveal a selection, rotate/relaunch, and test refresh after adding/removing a folder image. Connect to the WebGL server with both file and database sources and verify live refresh keeps the camera in place.

In the implementation environment, **2040 core checks passed**, and all production plus instrumentation Java sources compiled against Android SDK 35. The signed 1.2 APK was produced with the SDK-only builder; signature, alignment, package/version, and non-debuggable-manifest checks passed. A SQLite regression check returned identical tile data with direct indexed column seeks rather than scanning entire columns. Instrumentation includes pixel-gap tests at fractional zoom with all eight EXIF orientations, plus current/legacy block-gutter and partial-edge tests. Those device tests and Android lint were not run here: Gradle and adb require sockets denied by this sandbox. No on-device frame-rate improvement is claimed without measuring it on the phone.
