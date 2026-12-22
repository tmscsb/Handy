# Handy for Android

Speak, and the text lands in whatever field you're typing in. A small bubble floats over other
apps; tap it to start and stop, or hold it while you speak.

Everything happens on the phone. The app doesn't have the internet permission, so Android itself
stops it from sending anything.

The interface is written for Android (Kotlin, Compose). The speech engine, model catalog and
start/stop sounds are the desktop app's, taken from `src-tauri/` when building.

## Install

Android 16 or newer on a 64-bit ARM phone.

```bash
cd android && ./gradlew :app:assembleRelease
```

The APK is `app/build/outputs/apk/release/app-release.apk` (about 126 MB, 85 MB of it the built-in
model). Copy it to the phone and open it, or install it over USB:

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```

The app then asks for two things:

- **Microphone**, used only while you dictate.
- **Accessibility**, which lets it show the bubble and type into other apps.

If Android says Accessibility is a _restricted setting_ (when the APK was opened on the phone): **Settings > Apps > Handy > ⋮ > Allow restricted settings**, then try again.

## Using it

- Drag the bubble anywhere along the sides. Drag it onto **Hide** to put it away for an hour.
- While recording, ✓ finishes and ✕ throws the recording away.
- If the field is gone or refuses text, the text is copied and the bubble says so.
- The bubble stays away from password fields.
- On **General**, pick the languages you speak. Handy then only chooses among those.

## Models

Whisper Base is built in. For another one, tap **Get** on the Models screen: your browser downloads
it, then **Import a model file** checks it against the catalog's SHA-256 and copies it in. You can
delete the download afterwards.

**Compare models** runs a sample or your own recording through each installed model, on the processor
and on the graphics chip, and shows the time, memory and mistakes. Run it on your phone: speed
differs a lot between phones.

Translating to English needs Whisper Small or bigger. In a German test, Whisper Base
produced nonsense.

## Speed and battery

Handy uses the phone's graphics chip (GPU) through Vulkan. Turn that off under **Advanced**.
Seconds to transcribe an 11-second clip on a Galaxy A56 (Exynos 1580):

| Model           | Processor | GPU |
| --------------- | --------- | --- |
| Whisper Tiny    | 0.8       | 0.6 |
| Whisper Base    | 1.5       | 0.9 |
| Parakeet TDT v3 | 2.3       | 0.9 |
| Whisper Small   | 5.5       | 2.6 |
| Whisper Turbo   | 32        | 11  |

With Whisper Base, a transcription on the GPU took about a fifth of the battery charge.
That is a rough figure, from the phone's own current sensor. When idle, Handy uses no processor time.

- Each time Handy starts, it runs the sample through the GPU once the phone is unlocked. That takes
  a few seconds, and until it's done, dictation uses the processor.
- The GPU is used only if the text is right and it isn't slower. If it fails, or crashes Handy
  twice, Handy goes back to the processor and says so under **Advanced**.
- In a pause, Handy already transcribes what you said, so there's less to wait for at the end. In
  Battery Saver it doesn't, because that work is sometimes wasted.
- `app/build.gradle.kts` leaves out the engine builds for newer ARM processors. In the engine's
  current version those lack its fastest matrix code, and were much slower here.
- The AI chip (NPU) isn't used. It would need a second engine and models converted for each chip, and
  Google's and PyTorch's tools support only the Exynos 2500 and 2600 among Samsung's own chips.

## Privacy

- No internet permission, analytics or crash reports. Backup is off.
- Audio stays in memory and is dropped after transcribing, unless you turn on **Keep recordings**.
- History is a private file on the phone. You can limit it or turn it off.
- Accessibility lets an app read the screen. Handy uses it to find the field you're typing in and to
  see the text around the cursor, so spaces come out right. It keeps none of that.
- Downloads happen in your browser, so Hugging Face sees those like any other download.

## Building

You need JDK 17+, Android SDK 37.2, NDK 30.0.16248370, and CMake and Ninja. Put the SDK path in
`local.properties` (`sdk.dir=...`). The first build downloads the engine and the built-in models
and the Vulkan headers
(about 120 MB), checks their hashes and keeps them in `.cache/`.

To sign with your own key, add `keystore.properties` with `storeFile`, `storePassword`, `keyAlias`
and `keyPassword`. Without it the APK is signed with this computer's debug key. That's fine for
trying it out, but an APK signed with another key can't update it.

`handy.bundledModels` in `gradle.properties` sets which models go into the APK.

## Tests

```bash
./gradlew :app:testDebugUnitTest :app:lintDebug
```

```bash
./gradlew :app:connectedDebugAndroidTest
```

The second needs a phone or emulator. Models pushed to `/data/local/tmp/handy-models` are imported
and run too.

### What has been checked

On an Android 16 emulator:

- the test suites, including that a network connection is refused
- all 11 offered models: import, an English clip, removal
- dictating into Chrome (text areas and rich text), Messages and Settings search, up to 47 seconds

On a Galaxy A56 with Android 17:

- the device tests, on the processor and the GPU
- the GPU gives the same text as the processor for English, German, Spanish, French and Russian clips
  (Whisper Tiny and Base, Parakeet v3); Japanese and Chinese differ in a few characters
- a crash during GPU work: remembered, and the GPU is off after the second

**Not checked:** other phones and graphics chips, Bluetooth microphones, a full day's battery use, and
phone makers' background limits.
