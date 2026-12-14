# Audio Read (Android app)

A React Native Android reader that imports PDF, EPUB and TXT files and reads
them aloud over the page, highlighting each word as it is spoken.

## Voices

- **Natural voices (default):** a male and a female voice from Ribbit, a 9 MB
  neural model built into the app. It runs on the phone's CPU, needs no
  network, and generates speech many times faster than it plays: on a
  Snapdragon 8+ Gen 1 it takes about 0.03 s per second of audio on two cores.
- **Device voices:** any voice installed in Android's text-to-speech. These are
  also the automatic fallback if the natural voice cannot load.

Pick either one under the voice button.

How the natural voices work (`android/.../ribbit/`):

- `EnglishG2P`, `Lexicon`, `NumberWords`: text to phonemes. This is a Kotlin
  port of [misaki](https://github.com/hexgrad/misaki), the front end Ribbit was
  trained with, and the model mispronounces with anything else.
- `RibbitFallback`: words missing from misaki's dictionaries (names, Latin)
  come from a table and, for new words, a small guesser model.
- `RibbitVoice`: runs the model on its own C++ engine (`libribbit.so`). It also outputs
  per-phoneme durations, which give exact word timing for the highlight.
- `RibbitEngine`: generates the next sentence while the current one plays,
  splits long paragraphs so sound starts within a fraction of a second, and
  keeps synthesis on the phone's fastest cores.

## Build

```bash
npm install
RIBBIT_DIR=<folder> bash scripts/setup-ribbit.sh   # model, engine, dictionaries
./scripts/build-android-release.sh
```

The Ribbit model and engine have their own repository, which is not public yet.
`RIBBIT_DIR` is a folder with its files; `setup-ribbit.sh` lists them.

The build produces an arm64 APK (every phone from the last several years) at
`android/app/build/outputs/apk/release/app-release.apk`.

## Tests

```bash
cd android && ./gradlew :app:testReleaseUnitTest   # text front end and word timing
npm test                                           # JS
```

## Crash logs

Each app launch writes a new run log under app-private storage. Use **Export
logs** in the menu to share the latest runs. The same lines also go to logcat
(`adb logcat -s AudioReadRibbit AudioReadSystemTts`).

## Licence

Audio Read is free software under the [GNU GPL v3](../../LICENSE).
It includes:

- misaki's dictionaries (Apache-2.0)
- React Native Paper (MIT)
- Material Design Icons (Apache-2.0)
