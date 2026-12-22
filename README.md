# CharEditor v2

CharEditor v2 (`com.resomi.chareditor`) is a touch-first Android Tablet and Android Desktop calligraphy vector editor built with
Jetpack Compose. It produces `512x512` natural cubic spline JSON assets compatible with
[arthurhsu/calligraphy](https://github.com/arthurhsu/calligraphy), supports tracing directly over scanned handwriting PNGs from
`calligraphy/assets/`, prioritizes unvectorized scanned characters in the browser, and batches completed drafts into GitHub Pull
Requests.

## Prerequisites

- **JDK 17 or 21** (Gradle 9.1.0 and Android Gradle Plugin 9.0.1 require JDK 17+; Android Studio's bundled JBR works directly).
- **Android SDK** with Platform **API 36** (`compileSdk = 36`, `targetSdk = 36`, `minSdk = 32`) and Android SDK Platform-Tools
  (`adb`).
- **SDK location** configured via either:
  - `ANDROID_HOME` environment variable (for example `~/Library/Android/sdk` on macOS or `~/Android/Sdk` on Linux), or
  - a local `local.properties` file at the repository root (gitignored):

    ```properties
    sdk.dir=/path/to/your/Android/sdk
    ```

## Building from the Command Line

The repository includes the Gradle Wrapper (`./gradlew` on macOS/Linux, `gradlew.bat` on Windows; Gradle `9.1.0`), so no system
Gradle installation is needed.

### 1. Ensure `JAVA_HOME` points to JDK 17+

On macOS with Android Studio installed:

```bash
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
```

On Linux / Windows, set `JAVA_HOME` to your JDK 17+ or Android Studio `jbr` directory.

### 2. Build a Debug APK

```bash
./gradlew assembleDebug
```

Output APK: `app/build/outputs/apk/debug/app-debug.apk`

### 3. Build a Release APK

```bash
./gradlew assembleRelease
```

Output APK: `app/build/outputs/apk/release/app-release-unsigned.apk` (sign with your own release keystore before distribution).

## Installing and Running on an Emulator or Device

`adb` lives in your Android SDK's `platform-tools` directory and is not on the default `PATH` on macOS. Add it to your shell
(or `~/.zshrc` / `~/.bashrc`):

```bash
# macOS (default Android Studio SDK location)
export ANDROID_HOME="$HOME/Library/Android/sdk"
export PATH="$ANDROID_HOME/platform-tools:$PATH"
```

On Linux, use `$HOME/Android/Sdk/platform-tools`; on Windows, add `%LOCALAPPDATA%\Android\Sdk\platform-tools` to `Path`.

For a physical tablet, enable **Developer options → USB debugging** on the tablet, connect it over a data-capable USB cable,
and accept the **Allow USB debugging** prompt. Verify your target (Android 12L / API 32+) shows as `device`:

```bash
adb devices -l
```

Using Gradle (`installDebug` does not require `adb` on `PATH`):

```bash
./gradlew installDebug
adb shell am start -n com.resomi.chareditor/.MainActivity
```

Or installing the built APK directly with `adb`:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.resomi.chareditor/.MainActivity
```

You can also open the repository root directly in **Android Studio**, let Gradle sync, and press **Run** targeting a Tablet or
Android Desktop AVD.

## Tests, Lint, and Formatting

Run the full verification suite (ktlint, Markdown line-length check, unit tests, and Android Lint):

```bash
./gradlew check
```

Useful individual tasks:

| Task | Description |
| --- | --- |
| `./gradlew :app:testDebugUnitTest` | Run JVM + Robolectric unit tests (domain math, JSON codec, Room migrations, ViewModel) |
| `./gradlew ktlintFormat` | Auto-format Kotlin and `.kts` files (enforces 135-char max line length) |
| `./gradlew checkStyle` | Run `ktlintCheck` and `checkMarkdownLineLength` (<= 135 chars/line) |
| `./gradlew :app:lintDebug` | Run Android Lint on the debug variant |

## Runtime Integrations (Optional)

- **GitHub Read-Only (Zero Setup):** Syncing the `arthurhsu/calligraphy` tree index, loading existing JSON characters, and
  auto-loading scanned handwriting PNGs from `assets/{4..9}/{CODE}.png` work out of the box without authentication.
- **GitHub Batch PR Publish:** In the app's **Settings** dialog, configure a GitHub Personal Access Token (PAT) with Contents and
  Pull Requests read/write access on `arthurhsu/calligraphy`. The token is encrypted locally with Android Keystore.
- **Google Drive Stage Sync:** Optional cross-device draft staging (`CharEditor/stage/` and `word.txt`) via Google Play Services
  Auth / Google Identity Services (`drive.file` / `DRIVE_FILE` scope; requires an Android OAuth client matching your signing
  keystore SHA-1 in Google Cloud).

## Project Structure

```text
app/
├── schemas/                     # Exported Room database schemas (v1, v2)
└── src/
    ├── main/kotlin/com/resomi/chareditor/
    │   ├── domain/              # Pure Kotlin models, v1 JSON codec, spline/simplify/transform math
    │   ├── data/                # Room database, DataStore, Keystore PAT, UnderlayStore, GitHub & Drive clients
    │   └── ui/                  # Jetpack Compose editor canvas, browser, panels, and settings
    └── test/                    # JUnit + Robolectric unit tests and golden v1 JSON fixtures
artifacts/                       # Implementation plan and planning context docs
```
