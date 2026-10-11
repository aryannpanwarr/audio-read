const REPO = 'https://github.com/aryannpanwarr/audio-read'
const LATEST_RELEASE = `${REPO}/releases/latest`
const VERSION = 'v1.0.1'

const features = [
  {
    title: 'A natural voice, fully offline',
    body: 'A 9 MB neural voice (Kokoro) runs on your phone, about 14× faster than real time on a recent phone. No network, no account. Prefer a voice from your device? Pick any installed Android voice.',
  },
  {
    title: 'Word-by-word, on the real page',
    body: 'Your PDF or EPUB is read over its original layout, and the word being spoken is highlighted as it is heard. Tap any paragraph to jump there.',
  },
  {
    title: 'Skips headers and footers',
    body: 'Running headers, page numbers and footers in PDFs are left out automatically. For tricky layouts, crop the page margins once and every page follows.',
  },
  {
    title: 'Private by design',
    body: 'Books are read on the device and stay there. Nothing is uploaded, nothing is tracked.',
  },
  {
    title: 'A player you already know',
    body: 'Speed control, a sleep timer (including end of chapter), lock-screen and Bluetooth controls, and reading that carries on with the screen off.',
  },
  {
    title: 'Open source',
    body: 'Free software under the GPL-3.0. The voice pipeline, the pronunciation engine and the model export are all in the repository.',
  },
]

const credits = [
  {name: 'Kokoro-7M-Distill', href: 'https://huggingface.co/oddadmix/Kokoro-7M-Distill', note: 'voice model, Apache-2.0'},
  {name: 'Kokoro & misaki', href: 'https://github.com/hexgrad/misaki', note: 'original voice and pronunciation, Apache-2.0'},
  {name: 'espeak-ng', href: 'https://github.com/espeak-ng/espeak-ng', note: 'unknown words, GPL-3.0'},
  {name: 'ONNX Runtime', href: 'https://github.com/microsoft/onnxruntime', note: 'on-device inference, MIT'},
]

export default function App() {
  return (
    <div className="page">
      <header className="nav">
        <span className="wordmark">
          <span aria-hidden>🔊</span> Audio Read
        </span>
        <a className="nav-link" href={REPO} target="_blank" rel="noreferrer">
          GitHub
        </a>
      </header>

      <main>
        <section className="hero">
          <p className="eyebrow">Android · Free · Open source · Offline</p>
          <h1>
            Turn any PDF or EPUB <br className="wide-only" />
            into an <span className="spoken">audiobook</span>.
          </h1>
          <p className="lede">
            Audio Read reads your books aloud in a natural voice that runs entirely on your phone,
            highlighting each word on the original page as it goes.
          </p>

          <div className="cta">
            <a className="btn btn-primary" href={LATEST_RELEASE} target="_blank" rel="noreferrer">
              Download {VERSION}
            </a>
            <a className="btn btn-ghost" href={REPO} target="_blank" rel="noreferrer">
              View the source
            </a>
          </div>
          <p className="fineprint">
            Android 7.0 or later, 64-bit (arm64) phones · APK from GitHub releases
          </p>
          <p className="fineprint">
            Upgrading from v0.9? Install {VERSION}, then uninstall the old Audio Read.
          </p>
        </section>

        <section className="features">
          {features.map((f) => (
            <div className="feature" key={f.title}>
              <h2>{f.title}</h2>
              <p>{f.body}</p>
            </div>
          ))}
        </section>

        <section className="credits">
          <h2>Built on</h2>
          <ul>
            {credits.map((c) => (
              <li key={c.name}>
                <a href={c.href} target="_blank" rel="noreferrer">
                  {c.name}
                </a>
                <span>{c.note}</span>
              </li>
            ))}
          </ul>
        </section>
      </main>

      <footer className="footer">
        <span>Audio Read · GPL-3.0</span>
        <a href={REPO} target="_blank" rel="noreferrer">
          Source on GitHub
        </a>
      </footer>
    </div>
  )
}
