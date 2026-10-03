# Audio Read (Android app)

A React Native Android reader that imports PDF, EPUB and TXT files and reads
them aloud over the page, highlighting each word as it is spoken.

## Voices

- **Natural voice (default):** [Kokoro-7M-Distill](https://huggingface.co/oddadmix/Kokoro-7M-Distill),
  a 9 MB neural voice built into the app. It runs on the phone's CPU, needs no
  network, and generates speech many times faster than it plays: on a
  Snapdragon 8+ Gen 1 it takes 0.07–0.17 s per second of audio.
- **Device voices:** any voice installed in Android's text-to-speech. These are
  also the automatic fallback if the natural voice cannot load.

Pick either one under the voice button.

How the natural voice works (`android/.../kokoro/`):

- `EnglishG2P`, `Lexicon`, `NumberWords`: text to phonemes. This is a Kotlin
  port of [misaki](https://github.com/hexgrad/misaki), the front end Kokoro was
  trained with, and the model mispronounces with anything else.
- `EspeakFallback`: words missing from misaki's dictionaries (names, Latin)
  go through [espeak-ng](https://github.com/espeak-ng/espeak-ng), via a small
  JNI library (`src/main/cpp/espeak_jni.c`).
- `KokoroVoice`: runs the model with ONNX Runtime. The model also outputs
  per-phoneme durations, which give exact word timing for the highlight.
- `KokoroEngine`: generates the next sentence while the current one plays,
  splits long paragraphs so sound starts within a fraction of a second, and
  keeps synthesis on the phone's fastest cores.

## Build

```bash
npm install
bash scripts/setup-kokoro.sh          # model, dictionaries, espeak (needs the Android NDK + SDK CMake)
./scripts/build-android-release.sh
```

`setup-kokoro.sh` downloads pinned inputs and checks their hashes. The model
itself is built by `scripts/kokoro-export/` from the original Apache-2.0
weights; see its README.

The build produces an arm64 APK (every phone from the last several years) at
`android/app/build/outputs/apk/release/app-release.apk`.

## Tests

```bash
cd android && ./gradlew :app:testReleaseUnitTest   # Kokoro text front end and word timing
npm test                                           # JS
```

## Crash logs

Each app launch writes a new run log under app-private storage. Use **Export
logs** in the menu to share the latest runs. The same lines also go to logcat
(`adb logcat -s AudioReadKokoro AudioReadSystemTts`).

## Licence

Audio Read is free software under the [GNU GPL v3](../../LICENSE), which
espeak-ng's licence requires. It includes:

- Kokoro-7M-Distill (Apache-2.0)
- misaki's dictionaries (Apache-2.0)
- espeak-ng (GPL-3.0)
- ONNX Runtime (MIT)
- React Native Paper (MIT)
- Material Design Icons (Apache-2.0)
