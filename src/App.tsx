const REPO = 'https://github.com/aryannpanwarr/audio-read'
const LATEST_RELEASE = `${REPO}/releases/latest`
const VERSION = 'v1.1.0'

const features = [
  {
    title: 'Natural voices, fully offline',
    body: 'A male and a female voice, from one 9 MB neural model, run on your phone about 30× faster than real time (Snapdragon 8+ Gen 1, two cores). No network, no account. Prefer a voice from your device? Pick any installed Android voice.',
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
    body: 'Free software under the GPL-3.0. The app and its pronunciation engine are in the repository.',
  },
]

const credits = [
  {name: 'Qwen3-TTS', href: 'https://github.com/QwenLM/Qwen3-TTS', note: 'the large model the voices were distilled from'},
  {name: 'misaki', href: 'https://github.com/hexgrad/misaki', note: 'pronunciation, Apache-2.0'},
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
