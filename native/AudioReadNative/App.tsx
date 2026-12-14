import React, {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {
  Alert,
  BackHandler,
  FlatList,
  NativeEventEmitter,
  NativeModules,
  PermissionsAndroid,
  Platform,
  ScrollView,
  StatusBar,
  StyleSheet,
  View,
} from 'react-native';
import {
  ActivityIndicator,
  Appbar,
  Button,
  Chip,
  Dialog,
  Divider,
  FAB,
  Icon,
  IconButton,
  List,
  Menu,
  Modal,
  Portal,
  ProgressBar,
  RadioButton,
  Surface,
  Text,
  TextInput,
  TouchableRipple,
  useTheme,
  type MD3Theme,
} from 'react-native-paper';
import {SafeAreaView, useSafeAreaInsets} from 'react-native-safe-area-context';
import EpubView from './src/EpubView';
import PdfView from './src/PdfView';
import VoicePicker, {RibbitId, TtsVoice} from './src/VoicePicker';
import {paletteFor, type Palette} from './src/theme';
import CropEditor from './src/CropEditor';
import {cropOf, describeCrop, type PageCrop} from './src/crop';

type EpubChapter = {
  uri: string;
  path: string;
};

type BookManifest = {
  id: string;
  kind: 'pdf' | 'epub' | 'text';
  chapters?: EpubChapter[];
  baseDir?: string;
  pageCount?: number;
  sourcePath?: string;
};

type InitResult = {
  sampleRate: number;
  speakers: number;
  model: string;
  engine?: string;
  voices?: TtsVoice[];
};

type SpeakResult = {
  elapsedSeconds: number;
  audioDurationSeconds: number;
  rtf: number;
  sampleRate: number;
  samples: number;
  source?: string;
  wordCount?: number;
};

type PickedDocument = {
  title: string;
  text: string;
  uri: string;
  kind: 'pdf' | 'epub' | 'text';
};

type LibraryBook = {
  id: string;
  title: string;
  kind: 'pdf' | 'epub' | 'text';
  uri: string;
  sentenceCount: number;
  charCount: number;
  createdAt: number;
  updatedAt: number;
  lastPosition: number;
  lastChapter?: number;
  folderId?: string | null;
  /** PDF page crop (see src/crop.ts), fractions of the page. */
  cropTop?: number;
  cropBottom?: number;
  cropLeft?: number;
  cropRight?: number;
};

type Folder = {
  id: string;
  name: string;
  createdAt: number;
};

type LoadedLibraryBook = LibraryBook & {
  text: string;
};

type SpeechTiming = {
  audioDurationSeconds: number;
  wordCount: number;
};

type Engine = RibbitId | 'system';

type SystemTtsModule = {
  initialize(): Promise<InitResult>;
  /** The saved voice choice; a bundled voice unless the user picked a device one. */
  getEngine(): Promise<Engine>;
  /** Switch voice. Ribbit loads its model here and rejects if it cannot. */
  setEngine(engine: Engine): Promise<Engine>;
  /** Start generating the next sentence while this one plays (bundled voices only). */
  prefetch(text: string, speed: number): void;
  speak(text: string, voiceName: string | null, speed: number): Promise<SpeakResult>;
  stop(): Promise<void>;
  startPlaybackSession(): Promise<void>;
  stopPlaybackSession(): Promise<void>;
  updateNowPlaying(
    title: string,
    subtitle: string,
    isPlaying: boolean,
    elapsedSeconds: number,
    totalSeconds: number,
  ): Promise<void>;
  requestBackgroundPlaybackPermission(): Promise<boolean>;
  record(message: string): Promise<void>;
  exportLogs(): Promise<string>;
};

type DocumentReaderModule = {
  pickDocument(): Promise<PickedDocument>;
  listLibrary(): Promise<LibraryBook[]>;
  saveLibraryDocument(
    title: string,
    kind: string,
    uri: string,
    text: string,
    sentenceCount: number,
  ): Promise<LibraryBook>;
  loadLibraryDocument(id: string): Promise<LoadedLibraryBook>;
  updateLibraryDocument(id: string, patch: Partial<LibraryBook>): Promise<LibraryBook>;
  deleteLibraryDocument(id: string): Promise<void>;
  listFolders(): Promise<Folder[]>;
  createFolder(name: string): Promise<Folder>;
  renameFolder(id: string, name: string): Promise<Folder>;
  deleteFolder(id: string): Promise<void>;
  moveDocument(id: string, folderId: string | null): Promise<LibraryBook>;
  getBookManifest(id: string): Promise<BookManifest>;
  getEpubCombinedHtml(id: string): Promise<{html: string; baseUrl: string}>;
  getPdfSentenceBoxes(id: string): Promise<PdfSentenceBox[]>;
};

// A paragraph's per-line rectangles (the soft block) + per-word boxes with the char
// span they cover in the spoken text (for exact word-level highlighting).
type PdfRect = {x: number; y: number; w: number; h: number};
type PdfWord = {x: number; y: number; w: number; h: number; start: number; end: number};
type PdfBox = {page: number; rects: PdfRect[]; words: PdfWord[]};
type PdfSentenceBox = PdfBox & {text: string};

const SystemTts = NativeModules.SystemTts as SystemTtsModule;
const DocumentReader = NativeModules.DocumentReader as DocumentReaderModule;

declare const global: {
  ErrorUtils?: {
    getGlobalHandler?: () => (error: unknown, isFatal?: boolean) => void;
    setGlobalHandler?: (handler: (error: unknown, isFatal?: boolean) => void) => void;
  };
};

type Sentence = {
  id: number;
  text: string;
};

const describeError = (error: unknown) => {
  if (error instanceof Error) {
    return `${error.name}: ${error.message}\n${error.stack ?? ''}`;
  }
  return String(error);
};

const recordLog = (message: string) => {
  void SystemTts.record(message).catch(() => {});
};

// Module-level so it is shared across every render/closure (and any re-mounted App
// instance). Any action that should stop playback bumps this; each speak loop captures
// its value and exits the moment it no longer matches, guaranteeing a single live loop.
let playGeneration = 0;

const previousErrorHandler = global.ErrorUtils?.getGlobalHandler?.();
global.ErrorUtils?.setGlobalHandler?.((error, isFatal) => {
  recordLog(`global-js-error fatal=${Boolean(isFatal)} ${describeError(error)}`);
  previousErrorHandler?.(error, isFatal);
});

function splitSentences(text: string): Sentence[] {
  const paragraphs = text
    .replace(/\r/g, '\n')
    .replace(/[ \t]+\n/g, '\n')
    .split(/\n{2,}/)
    .map(part => part.replace(/\s{2,}/g, ' ').trim())
    .filter(isReadableParagraph);
  const rawParts = paragraphs.flatMap(paragraph => {
    if (isHeading(paragraph)) return [paragraph];
    return paragraph.match(/[^.!?]+(?:[.!?]+["')\]]+|[.!?]+)?|[^.!?]+$/g) ?? [paragraph];
  });
  return mergeSpeechParts(rawParts.map(part => part.trim()).filter(isReadableParagraph))
    .slice(0, 8000)
    .map((part, index) => ({id: index, text: part}));
}

function isReadableParagraph(text: string) {
  if (text.length < 2) return false;
  if (/^(?:page\s*)?\d{1,4}$/i.test(text)) return false;
  if (/^\[?(?:pg|page)\s*\d{1,4}\]?$/i.test(text)) return false;
  return /[A-Za-z0-9]/.test(text);
}

function isHeading(text: string) {
  if (text.length > 120) return false;
  return /^(chapter|part|book|volume)\b/i.test(text) || /^[A-Z0-9 ,.'"-]{8,}$/.test(text);
}

function mergeSpeechParts(parts: string[]) {
  const merged: string[] = [];
  let carry = '';
  parts.forEach(part => {
    const current = carry ? `${carry} ${part}`.trim() : part;
    if (isHeading(current)) {
      if (carry && carry !== current) merged.push(carry);
      merged.push(part);
      carry = '';
      return;
    }
    if (current.length < 45) {
      carry = current;
      return;
    }
    merged.push(current);
    carry = '';
  });
  if (carry) {
    if (merged.length && carry.length < 45) {
      merged[merged.length - 1] = `${merged[merged.length - 1]} ${carry}`.trim();
    } else {
      merged.push(carry);
    }
  }
  return merged.filter(Boolean);
}

function splitWords(text: string) {
  return text.split(/(\s+)/).filter(part => part.length > 0);
}

function isWord(part: string) {
  return /\S/.test(part);
}

// Honorifics whose trailing '.' makes the device TTS engine insert a full
// sentence-boundary pause ("Ms. Hiratsuka" -> long gap) even inside one reading
// unit. For the ultra-common ones the engine's lexicon pronounces the bare
// token correctly, so we just drop the period; the rest we spell out so the
// word is still read in full once the period is gone.
const DROP_PERIOD = new Set(['mr', 'mrs', 'ms', 'mx', 'dr', 'st']);
const EXPAND: Record<string, string> = {
  prof: 'Professor', rev: 'Reverend', gen: 'General', col: 'Colonel',
  sgt: 'Sergeant', capt: 'Captain', lt: 'Lieutenant', maj: 'Major',
  hon: 'Honorable', sr: 'Senior', jr: 'Junior', mt: 'Mount',
  messrs: 'Messieurs', vs: 'versus', etc: 'etcetera',
};
// Unit abbreviations the engine tends to spell out ("5km" -> "five k m"); only
// expanded when glued to a number so plain prose words are never touched.
const UNITS: Record<string, string> = {
  km: 'kilometers', cm: 'centimeters', mm: 'millimeters', kg: 'kilograms',
  lbs: 'pounds', lb: 'pounds', ft: 'feet', mph: 'miles per hour',
  kph: 'kilometers per hour',
};

// The spoken form for a matched token, or null to leave it untouched.
function spokenForm(s: string): string | null {
  if (/^et al\.$/i.test(s)) return 'and others';
  if (/^e\.g\.$/i.test(s)) return 'for example';
  if (/^i\.e\.$/i.test(s)) return 'that is';
  const u = /^(\d)\s?([A-Za-z]+)$/.exec(s); // digit + unit, e.g. "5km" / "5 km"
  if (u) return UNITS[u[2].toLowerCase()] ? `${u[1]} ${UNITS[u[2].toLowerCase()]}` : null;
  const a = /^([A-Za-z]+)\.$/.exec(s); // single abbreviation token + period
  if (a) {
    const k = a[1].toLowerCase();
    if (DROP_PERIOD.has(k)) return a[1];
    if (EXPAND[k]) return EXPAND[k];
  }
  return null;
}

// Rewrites the string handed to TTS (expand/normalize known abbreviations,
// units and Latin shorthand) while returning an index map: map[i] is the
// position in `input` that normalized char i came from, so onRangeStart offsets
// translate back to the on-screen text and the word highlight stays aligned
// even when lengths change. Only known tokens are rewritten — never arbitrary
// words/periods — so real sentence-ending periods inside a unit (PDF
// paragraphs) and ordinary prose are left intact.
function normalizeForSpeech(input: string): {text: string; map: number[]} {
  const re =
    /et al\.|e\.g\.|i\.e\.|\d\s?(?:km|cm|mm|kg|lbs|lb|ft|mph|kph)\b|\b[A-Za-z]+\.(?=["')\]]*\s)/gi;
  let out = '';
  const map: number[] = [];
  let last = 0;
  const pushVerbatim = (from: number, to: number) => {
    for (let k = from; k < to; k++) {
      out += input[k];
      map.push(k);
    }
  };
  let m: RegExpExecArray | null;
  while ((m = re.exec(input))) {
    const rep = spokenForm(m[0]);
    if (rep == null) continue; // not a token we rewrite -> leave untouched
    pushVerbatim(last, m.index);
    for (let k = 0; k < rep.length; k++) {
      out += rep[k];
      map.push(m.index); // map the whole replacement back to the original token
    }
    last = m.index + m[0].length;
  }
  pushVerbatim(last, input.length);
  map.push(input.length); // sentinel so end-of-string offsets still resolve
  return {text: out, map};
}

// Music-player style clock: H:MM:SS once past an hour, otherwise M:SS.
/** What is actually spoken for a sentence read from [start]. */
function speechFor(text: string, start: number) {
  return normalizeForSpeech(text.slice(start).trimStart());
}

function formatClock(seconds: number) {
  if (!Number.isFinite(seconds) || seconds <= 0) return '0:00';
  const h = Math.floor(seconds / 3600);
  const m = Math.floor((seconds % 3600) / 60);
  const s = Math.floor(seconds % 60);
  if (h > 0) {
    return `${h}:${m.toString().padStart(2, '0')}:${s.toString().padStart(2, '0')}`;
  }
  return `${m}:${s.toString().padStart(2, '0')}`;
}

// Rough words-per-minute the system voice averages at 1x; used only to estimate
// total/elapsed book length for the player, never for actual timing.
const BASE_WPM = 160;

// Sleep-timer presets shown as chips in the reader settings menu.
const SLEEP_OPTIONS: {label: string; minutes: number | null; endOfChapter?: boolean}[] = [
  {label: 'Off', minutes: null},
  {label: '5 min', minutes: 5},
  {label: '15 min', minutes: 15},
  {label: '30 min', minutes: 30},
  {label: '45 min', minutes: 45},
  {label: '60 min', minutes: 60},
  {label: 'End of chapter', minutes: null, endOfChapter: true},
];

function formatSleepRemaining(ms: number) {
  const total = Math.max(0, Math.ceil(ms / 1000));
  const m = Math.floor(total / 60);
  const s = total % 60;
  return `${m}:${s.toString().padStart(2, '0')}`;
}

function formatTotalLength(seconds: number) {
  if (!Number.isFinite(seconds) || seconds <= 0) return '—';
  const h = Math.floor(seconds / 3600);
  const m = Math.round((seconds % 3600) / 60);
  if (h > 0) return `${h}h ${m}m`;
  if (m > 0) return `${m} min`;
  return 'under 1 min';
}

function App() {
  const theme = useTheme();
  const dark = theme.dark;
  const colors = useMemo(() => paletteFor(theme, dark), [theme, dark]);
  const styles = useMemo(() => makeStyles(theme, colors), [theme, colors]);
  const insets = useSafeAreaInsets();

  const [library, setLibrary] = useState<LibraryBook[]>([]);
  const [folders, setFolders] = useState<Folder[]>([]);
  const [currentFolderId, setCurrentFolderId] = useState<string | null>(null);
  const [showNewFolder, setShowNewFolder] = useState(false);
  const [newFolderName, setNewFolderName] = useState('');
  const [moveBook, setMoveBook] = useState<LibraryBook | null>(null);
  // Long-press selection -> shows a contextual action bar at the top of the library.
  const [selection, setSelection] = useState<
    | {kind: 'book'; book: LibraryBook}
    | {kind: 'folder'; folder: Folder}
    | null
  >(null);
  const [view, setView] = useState<'library' | 'reader'>('library');
  const [activeBookId, setActiveBookId] = useState<string | null>(null);
  const [documentTitle, setDocumentTitle] = useState('');
  const [documentKind, setDocumentKind] = useState<'pdf' | 'epub' | 'text'>('text');
  const [sentences, setSentences] = useState<Sentence[]>([]);
  const [current, setCurrent] = useState(0);
  const [speed, setSpeed] = useState(1);
  const [fontScale, setFontScale] = useState(1);
  const [lineSpacing, setLineSpacing] = useState(1);
  const [ready, setReady] = useState<InitResult | null>(null);
  const [voiceIndex, setVoiceIndex] = useState(0);
  const [engine, setEngineState] = useState<Engine>('system');
  const [playing, setPlaying] = useState(false);
  const [busy, setBusy] = useState(false);
  const [status, setStatus] = useState('Library ready');
  const [activeWordCount, setActiveWordCount] = useState(0);
  const [showVoices, setShowVoices] = useState(false);
  const [showMenu, setShowMenu] = useState(false);
  const [showCrop, setShowCrop] = useState(false);
  // While a PDF's pages and word boxes load: show a spinner, never the plain-text
  // fallback (which flashed up before the pages appeared).
  const [pdfLoading, setPdfLoading] = useState(false);
  // True while the foreground media session/notification is live. Stays true across a
  // pause so the Spotify-style notification persists (paused, resumable from there).
  const [sessionActive, setSessionActive] = useState(false);
  // Sleep timer: minutes selected (null = off) and the absolute wall-clock deadline.
  // `endOfChapter` pauses once the current chapter/heading finishes instead of on a clock.
  const [sleepMinutes, setSleepMinutes] = useState<number | null>(null);
  const [sleepEndOfChapter, setSleepEndOfChapter] = useState(false);
  const [sleepDeadline, setSleepDeadline] = useState<number | null>(null);
  const [sleepRemainingMs, setSleepRemainingMs] = useState(0);
  const [epubHtml, setEpubHtml] = useState('');
  const [epubBaseUrl, setEpubBaseUrl] = useState('');
  const [pageCount, setPageCount] = useState(0);
  const [pdfBoxes, setPdfBoxes] = useState<(PdfBox | null)[]>([]);
  // Char offset of the word currently being spoken, into the active sentence's text
  // (from Android TTS onRangeStart). -1 = none. Used to highlight the exact word.
  const [activeWordStart, setActiveWordStart] = useState(-1);
  const [activeWordBase, setActiveWordBase] = useState(0);
  const listRef = useRef<FlatList<Sentence>>(null);
  const commandHandlerRef = useRef<(command: string) => void>(() => {});
  const timingHandlerRef = useRef<(timing: SpeechTiming) => void>(() => {});
  const wordTimerRef = useRef<ReturnType<typeof setInterval> | null>(null);
  const sentencesRef = useRef(sentences);
  const currentRef = useRef(current);
  const activeWordBaseRef = useRef(0);
  // Index map for the utterance currently being spoken: normalized (spoken)
  // char offset -> offset into the un-normalized sliced sentence text. Lets the
  // word highlight follow onRangeStart even when normalization changes lengths.
  const speechMapRef = useRef<number[] | null>(null);
  const backgroundPermissionPromptedRef = useRef(false);
  const sentencesResolveRef = useRef<((value: Sentence[]) => void) | null>(null);
  // Latest player progress in book-seconds, read by the now-playing pusher without
  // re-subscribing on every word tick.
  const nowPlayingRef = useRef({elapsed: 0, total: 0});
  // Lets timers/effects trigger the same toggle the UI button uses, without stale closures.
  const playPauseRef = useRef<() => void>(() => {});
  const sleepEndOfChapterRef = useRef(false);

  const voices = ready?.voices ?? [];
  const selectedVoice = voices[voiceIndex]?.name ?? null;

  function updateBookInState(book: LibraryBook) {
    setLibrary(items => [book, ...items.filter(item => item.id !== book.id)]);
  }

  // Clock-based sleep timer: when armed, tick down each second (see effect below) and
  // fire a pause at the deadline. Survives manual pause/resume; cleared on stop/leave/finish.
  const clearSleepTimer = useCallback(() => {
    setSleepMinutes(null);
    setSleepEndOfChapter(false);
    setSleepDeadline(null);
    setSleepRemainingMs(0);
  }, []);

  const armSleepTimer = useCallback((minutes: number | null, endOfChapter: boolean) => {
    if (endOfChapter) {
      setSleepEndOfChapter(true);
      setSleepMinutes(null);
      setSleepDeadline(null);
      setSleepRemainingMs(0);
      recordLog('ui sleep timer armed end-of-chapter');
      return;
    }
    if (minutes == null) {
      clearSleepTimer();
      recordLog('ui sleep timer off');
      return;
    }
    setSleepEndOfChapter(false);
    setSleepMinutes(minutes);
    const deadline = Date.now() + minutes * 60_000;
    setSleepDeadline(deadline);
    setSleepRemainingMs(minutes * 60_000);
    recordLog(`ui sleep timer armed minutes=${minutes}`);
  }, [clearSleepTimer]);

  function clearWordProgress() {
    if (wordTimerRef.current) {
      clearInterval(wordTimerRef.current);
      wordTimerRef.current = null;
    }
    setActiveWordCount(0);
    setActiveWordStart(-1);
    setActiveWordBase(0);
    activeWordBaseRef.current = 0;
    speechMapRef.current = null;
  }

  function updateActiveWordBase(offset: number) {
    activeWordBaseRef.current = offset;
    setActiveWordBase(offset);
  }

  function startWordProgress(timing: SpeechTiming) {
    if (wordTimerRef.current) {
      clearInterval(wordTimerRef.current);
      wordTimerRef.current = null;
    }
    setActiveWordCount(0);
    setActiveWordStart(-1);
    const sentence = sentencesRef.current[currentRef.current];
    if (!sentence || timing.audioDurationSeconds <= 0) return;
    const spokenText = sentence.text.slice(activeWordBaseRef.current);
    const wordCount = Math.max(
      1,
      splitWords(spokenText).filter(isWord).length || timing.wordCount,
    );
    const durationMs = Math.max(300, timing.audioDurationSeconds * 1000);
    const startedAt = Date.now();
    setActiveWordCount(1);
    wordTimerRef.current = setInterval(() => {
      const elapsed = Date.now() - startedAt;
      const nextCount = Math.min(wordCount, Math.max(1, Math.ceil((elapsed / durationMs) * wordCount)));
      setActiveWordCount(nextCount);
      if (nextCount >= wordCount && wordTimerRef.current) {
        clearInterval(wordTimerRef.current);
        wordTimerRef.current = null;
      }
    }, 90);
  }

  const refreshLibrary = async () => {
    try {
      const [items, folderList] = await Promise.all([
        DocumentReader.listLibrary(),
        DocumentReader.listFolders().catch(() => [] as Folder[]),
      ]);
      setLibrary(items);
      setFolders(folderList);
      recordLog(`ui library loaded count=${items.length} folders=${folderList.length}`);
    } catch (error) {
      recordLog(`ui library load failed ${describeError(error)}`);
    }
  };

  const createFolderNow = async () => {
    const name = newFolderName.trim();
    setShowNewFolder(false);
    setNewFolderName('');
    if (!name) return;
    try {
      const folder = await DocumentReader.createFolder(name);
      setFolders(list => [...list, folder]);
      recordLog(`ui folder created ${folder.id}`);
    } catch (error) {
      Alert.alert('Could not create folder', describeError(error));
    }
  };

  const deleteFolderNow = (folder: Folder) => {
    Alert.alert(
      'Delete folder?',
      `"${folder.name}" will be removed. Books inside it move back to the library.`,
      [
        {text: 'Cancel', style: 'cancel'},
        {
          text: 'Delete',
          style: 'destructive',
          onPress: () => {
            void (async () => {
              try {
                setSelection(null);
                await DocumentReader.deleteFolder(folder.id);
                if (currentFolderId === folder.id) setCurrentFolderId(null);
                await refreshLibrary();
              } catch (error) {
                Alert.alert('Could not delete folder', describeError(error));
              }
            })();
          },
        },
      ],
    );
  };

  const moveBookTo = async (book: LibraryBook, folderId: string | null) => {
    setMoveBook(null);
    setSelection(null);
    try {
      const updated = await DocumentReader.moveDocument(book.id, folderId);
      updateBookInState(updated);
      recordLog(`ui move book ${book.id} -> ${folderId ?? 'root'}`);
    } catch (error) {
      Alert.alert('Could not move book', describeError(error));
    }
  };

  const requestBackgroundPermission = async () => {
    if (backgroundPermissionPromptedRef.current || Platform.OS !== 'android') return;
    backgroundPermissionPromptedRef.current = true;
    try {
      const opened = await SystemTts.requestBackgroundPlaybackPermission();
      recordLog(`ui background permission prompt opened=${opened}`);
    } catch (error) {
      recordLog(`ui background permission prompt failed ${describeError(error)}`);
    }
  };

  // Kept identity-stable (empty deps) via a ref so the mount effect below runs exactly
  // once. When it depended on `ready`, flipping ready re-ran init/library side effects.
  const readyDataRef = useRef<InitResult | null>(null);
  const ensureReady = useCallback(async () => {
    if (readyDataRef.current) return readyDataRef.current;
    setStatus('Loading Android voice...');
    const info = await SystemTts.initialize();
    readyDataRef.current = info;
    setReady(info);
    setVoiceIndex(Math.max(0, info.voices?.findIndex(voice => voice.locale.toLowerCase().startsWith('en')) ?? 0));
    setStatus(`System TTS ready${info.engine ? ` · ${info.engine}` : ''}`);
    return info;
  }, []);

  /** Switch voice; if Ribbit will not load, stay on the device voice and say so. */
  const chooseEngine = useCallback(async (next: Engine) => {
    if (next !== 'system') setStatus('Loading natural voice...');
    try {
      const active = await SystemTts.setEngine(next);
      setEngineState(active);
      setStatus(active !== 'system' ? 'Natural voice ready' : 'Device voice ready');
      recordLog(`ui engine ${active}`);
    } catch (error) {
      setEngineState('system');
      setStatus('Natural voice unavailable · using device voice');
      recordLog(`ui engine ${next} failed ${describeError(error)}`);
    }
  }, []);

  useEffect(() => {
    recordLog('reader app mounted');
    void Promise.resolve().then(refreshLibrary);
    void Promise.resolve()
      .then(ensureReady)
      .then(() => SystemTts.getEngine())
      .then(chooseEngine)
      .catch(error => recordLog(`tts init failed ${describeError(error)}`));
    // Background playback permission is asked for on first play, not at launch:
    // opening Android settings before the user has done anything is jarring.
    if (Platform.OS === 'android' && Platform.Version >= 33) {
      void PermissionsAndroid.request(PermissionsAndroid.PERMISSIONS.POST_NOTIFICATIONS).catch(error => {
        recordLog(`notification permission request failed ${describeError(error)}`);
      });
    }
  }, [ensureReady, chooseEngine]);

  useEffect(() => {
    const emitter = new NativeEventEmitter(NativeModules.SystemTts);
    const commandSubscription = emitter.addListener('AudioReadPlaybackCommand', command => {
      recordLog(`ui playback command ${String(command)}`);
      commandHandlerRef.current(String(command));
    });
    const timingSubscription = emitter.addListener('AudioReadSpeechTiming', timing => {
      timingHandlerRef.current(timing as SpeechTiming);
    });
    // Exact word boundary from Android TTS: the char offset of the word being spoken.
    let rangeEventCount = 0;
    const rangeSubscription = emitter.addListener('AudioReadSpeechRange', range => {
      const start = (range as {start?: number})?.start;
      const end = (range as {end?: number})?.end;
      if (typeof start === 'number') {
        rangeEventCount += 1;
        // Translate the offset (into the normalized spoken text) back to the
        // on-screen text so the highlight lands on the right word.
        const map = speechMapRef.current;
        const mapped = map ? map[Math.min(start, map.length - 1)] : start;
        if (rangeEventCount <= 6) {
          recordLog(`ui range event #${rangeEventCount} start=${start}->${mapped} end=${end}`);
        }
        setActiveWordStart(mapped);
      }
    });
    return () => {
      commandSubscription.remove();
      timingSubscription.remove();
      rangeSubscription.remove();
      clearWordProgress();
    };
  }, []);

  useEffect(() => {
    sentencesRef.current = sentences;
    currentRef.current = current;
  }, [sentences, current]);

  useEffect(() => {
    if (sentences.length) {
      listRef.current?.scrollToIndex({
        index: current,
        animated: true,
        viewPosition: 0.22,
      });
    }
  }, [current, sentences.length]);

  const progress = sentences.length ? Math.round(((current + 1) / sentences.length) * 100) : 0;
  // The active sentence's on-page rectangle (PDF only); drives both the exact page
  // mapping and the highlight overlay. Falls back to proportional paging if absent.
  const activePdfBox = documentKind === 'pdf' ? pdfBoxes[current] ?? null : null;
  const pdfCurrentPage =
    pageCount <= 0
      ? 0
      : activePdfBox
        ? Math.min(pageCount - 1, Math.max(0, activePdfBox.page))
        : sentences.length > 0
          ? Math.min(pageCount - 1, Math.floor((current / sentences.length) * pageCount))
          : 0;

  // Per-sentence word counts, used to estimate how long the whole book runs and how
  // much has been read so far (music-player style elapsed / total).
  const wordCounts = useMemo(
    () => sentences.map(item => splitWords(item.text).filter(isWord).length),
    [sentences],
  );
  const totalWords = useMemo(() => wordCounts.reduce((sum, n) => sum + n, 0), [wordCounts]);
  const wordsBefore = useMemo(() => {
    let sum = 0;
    for (let i = 0; i < current && i < wordCounts.length; i++) sum += wordCounts[i];
    return sum;
  }, [wordCounts, current]);
  const wordsPerMinute = BASE_WPM * speed;
  const wordsRead = wordsBefore + Math.min(activeWordCount, wordCounts[current] ?? 0);
  const elapsedSeconds = totalWords ? (wordsRead / wordsPerMinute) * 60 : 0;
  const totalSeconds = totalWords ? (totalWords / wordsPerMinute) * 60 : 0;
  const sleepActive = sleepEndOfChapter || sleepDeadline != null;
  const sleepLabel = sleepEndOfChapter
    ? 'End of chapter'
    : sleepDeadline != null
      ? formatSleepRemaining(sleepRemainingMs)
      : '';

  // Diagnostic: trace how the PDF word highlight is resolved each time it advances —
  // exact (onRangeStart) vs estimate fallback, and whether a word box was found.
  useEffect(() => {
    if (documentKind !== 'pdf' || !activePdfBox) return;
    const words = activePdfBox.words;
    let path = 'none';
    let found = false;
    if (activeWordStart >= 0) {
      const w = words.find(x => activeWordStart >= x.start && activeWordStart < x.end);
      found = !!w;
      path = w ? 'exact' : 'exact-nomatch';
    }
    if (!found) {
      const idx = activeWordCount - 1;
      if (idx >= 0 && idx < words.length) {
        found = true;
        path = path === 'exact-nomatch' ? 'exact-nomatch->estimate' : 'estimate';
      }
    }
    recordLog(
      `pdf word resolve path=${path} found=${found ? 'y' : 'n'} ` +
        `rangeStart=${activeWordStart} estCount=${activeWordCount} words=${words.length}`,
    );
  }, [activeWordStart, activeWordCount, documentKind, activePdfBox]);

  // Called by the EPUB WebView once it has wrapped the whole book's text into sentence
  // spans. This is the single source of truth for TTS + highlighting.
  const handleEpubSentences = (list: string[]) => {
    const parsed = list.map((text, id) => ({id, text}));
    setSentences(parsed);
    sentencesRef.current = parsed;
    const resolve = sentencesResolveRef.current;
    if (resolve) {
      sentencesResolveRef.current = null;
      resolve(parsed);
    }
  };

  const loadPdfManifest = async (book: LibraryBook) => {
    setPageCount(0);
    try {
      const manifest = await DocumentReader.getBookManifest(book.id);
      if (manifest.kind === 'pdf' && manifest.pageCount) {
        setPageCount(manifest.pageCount);
        recordLog(`ui pdf manifest pages=${manifest.pageCount}`);
      }
    } catch (error) {
      recordLog(`ui pdf manifest load failed ${describeError(error)}`);
    }
  };

  const enterReader = async (book: LibraryBook, text: string) => {
    playGeneration++;
    await SystemTts.stop();
    setSessionActive(false);
    await SystemTts.stopPlaybackSession();
    clearSleepTimer();
    clearWordProgress();
    setPlaying(false);
    setActiveBookId(book.id);
    setDocumentTitle(book.title);
    setDocumentKind(book.kind);
    setEpubHtml('');
    setEpubBaseUrl('');
    setPageCount(0);
    setPdfBoxes([]);
    setView('reader');
    if (book.kind === 'epub') {
      setSentences([]);
      sentencesRef.current = [];
      setCurrent(Math.max(0, book.lastPosition || 0));
      setStatus('Loading book...');
      try {
        const combined = await DocumentReader.getEpubCombinedHtml(book.id);
        setEpubHtml(combined.html);
        setEpubBaseUrl(combined.baseUrl);
        recordLog(`ui epub combined html bytes=${combined.html.length}`);
      } catch (error) {
        // Older books (saved before original-layout rendering) have no assets;
        // fall back to the plain-text reader so they still work.
        const parsed = splitSentences(text);
        setSentences(parsed);
        sentencesRef.current = parsed;
        setCurrent(Math.max(0, Math.min(parsed.length - 1, book.lastPosition || 0)));
        setStatus('Ready to read');
        recordLog(`ui epub fallback to text reader ${describeError(error)}`);
      }
    } else {
      // PDF: prefer the native glyph-boxed sentence list so the on-page highlight lines
      // up exactly with what TTS reads; fall back to the plain-text splitter on failure.
      if (book.kind === 'pdf') {
        setSentences([]);
        sentencesRef.current = [];
        setPdfLoading(true);
        setStatus('Opening PDF...');
        try {
          const boxed = await DocumentReader.getPdfSentenceBoxes(book.id);
          if (boxed.length) {
            const parsed = boxed.map((b, id) => ({id, text: b.text}));
            setSentences(parsed);
            sentencesRef.current = parsed;
            setPdfBoxes(
              boxed.map(b => ({page: b.page, rects: b.rects, words: b.words})),
            );
            setCurrent(Math.max(0, Math.min(parsed.length - 1, book.lastPosition || 0)));
            setStatus('Ready to read');
            recordLog(`ui pdf sentence boxes count=${boxed.length}`);
            await loadPdfManifest(book);
            setPdfLoading(false);
            return;
          }
        } catch (error) {
          recordLog(`ui pdf sentence boxes failed ${describeError(error)}`);
        }
        setPdfLoading(false);
      }
      const parsed = splitSentences(text);
      setSentences(parsed);
      sentencesRef.current = parsed;
      setCurrent(Math.max(0, Math.min(parsed.length - 1, book.lastPosition || 0)));
      setStatus('Ready to read');
      if (book.kind === 'pdf') await loadPdfManifest(book);
    }
  };

  const openDocument = async () => {
    try {
      recordLog('ui open document pressed');
      setBusy(true);
      setStatus('Opening document...');
      const doc = await DocumentReader.pickDocument();
      const parsed = splitSentences(doc.text);
      if (!parsed.length) throw new Error('No readable sentences found in this document');
      let book = await DocumentReader.saveLibraryDocument(
        doc.title,
        doc.kind,
        doc.uri,
        doc.text,
        parsed.length,
      );
      // New imports land in the folder the user is currently viewing.
      if (currentFolderId) {
        try {
          book = await DocumentReader.moveDocument(book.id, currentFolderId);
        } catch (error) {
          recordLog(`ui import move-to-folder failed ${describeError(error)}`);
        }
      }
      updateBookInState(book);
      await enterReader(book, doc.text);
      setStatus(`${doc.kind.toUpperCase()} added · ready to read`);
      recordLog(`ui document loaded title=${doc.title} kind=${doc.kind} sentences=${parsed.length}`);
    } catch (error) {
      const message = describeError(error);
      if (message.includes('DOCUMENT_PICK_CANCELLED')) {
        setStatus('Ready');
      } else {
        Alert.alert('Could not open document', message);
        setStatus('Document open failed');
      }
      recordLog(`ui open document failed ${message}`);
    } finally {
      setBusy(false);
    }
  };

  const openLibraryBook = async (book: LibraryBook) => {
    try {
      setSelection(null);
      recordLog(`ui library book pressed id=${book.id}`);
      setBusy(true);
      setStatus('Opening book...');
      const loaded = await DocumentReader.loadLibraryDocument(book.id);
      await enterReader(loaded, loaded.text);
    } catch (error) {
      Alert.alert('Could not open book', describeError(error));
      setStatus('Book open failed');
      recordLog(`ui open library book failed ${describeError(error)}`);
    } finally {
      setBusy(false);
    }
  };

  const deleteBook = async (book: LibraryBook) => {
    try {
      setSelection(null);
      await DocumentReader.deleteLibraryDocument(book.id);
      setLibrary(items => items.filter(item => item.id !== book.id));
      if (activeBookId === book.id) {
        playGeneration++;
        await SystemTts.stop();
        setSessionActive(false);
        await SystemTts.stopPlaybackSession();
        clearSleepTimer();
        clearWordProgress();
        setActiveBookId(null);
        setSentences([]);
        setEpubHtml('');
        setPageCount(0);
        setCurrent(0);
        setPlaying(false);
        setView('library');
      }
      setStatus('Book removed');
    } catch (error) {
      Alert.alert('Could not remove book', describeError(error));
    }
  };

  const activeBook = library.find(b => b.id === activeBookId) ?? null;
  const pdfCrop = useMemo(() => (activeBook ? cropOf(activeBook) : null), [activeBook]);

  /**
   * Save a new page crop and re-read the PDF with it. Paragraph numbers change
   * when text is cropped away, so the reader's place is found again by text.
   */
  const applyCrop = async (crop: PageCrop) => {
    setShowCrop(false);
    if (!activeBookId) return;
    try {
      if (playing) {
        playGeneration++;
        await SystemTts.stop();
        setPlaying(false);
        clearWordProgress();
      }
      setBusy(true);
      setStatus('Applying crop...');
      const updated = await DocumentReader.updateLibraryDocument(activeBookId, {
        cropTop: crop.top,
        cropBottom: crop.bottom,
        cropLeft: crop.left,
        cropRight: crop.right,
      });
      updateBookInState(updated);
      const before = pdfBoxes[currentRef.current];
      const boxed = await DocumentReader.getPdfSentenceBoxes(activeBookId);
      const parsed = boxed.map((b, id) => ({id, text: b.text}));
      // Cropping never moves text, so the same place is the first paragraph at or
      // after the old one's page and position. (Text matching could jump to an
      // earlier short paragraph like "The".)
      // On multi-column pages, prefer the same column: y alone would land in the
      // first column whenever the reader was in the second.
      type Box = {page: number; rects: PdfRect[]};
      const top = (b: Box) => b.rects[0]?.y ?? 0;
      const sameColumn = (a1: Box, b1: Box) => {
        const r = a1.rects[0];
        const q = b1.rects[0];
        return !!r && !!q && r.x < q.x + q.w && q.x < r.x + r.w;
      };
      const after = (b: Box) =>
        !!before && (b.page > before.page || (b.page === before.page && top(b) >= top(before) - 0.005));
      let index = before ? boxed.findIndex(b => after(b) && (b.page > before.page || sameColumn(b, before))) : -1;
      if (index < 0 && before) index = boxed.findIndex(after);
      if (index < 0) index = Math.min(parsed.length - 1, currentRef.current);
      setSentences(parsed);
      sentencesRef.current = parsed;
      setPdfBoxes(boxed.map(b => ({page: b.page, rects: b.rects, words: b.words})));
      setCurrent(Math.max(0, index));
      persistProgress(Math.max(0, index));
      setStatus('Crop applied');
      recordLog(`ui crop applied ${JSON.stringify(crop)} units=${parsed.length} index=${index}`);
    } catch (error) {
      Alert.alert('Could not apply crop', describeError(error));
    } finally {
      setBusy(false);
    }
  };

  const persistProgress = (index: number) => {
    if (!activeBookId) return;
    void DocumentReader.updateLibraryDocument(activeBookId, {lastPosition: index})
      .then(updateBookInState)
      .catch(error => recordLog(`ui progress update failed ${describeError(error)}`));
  };

  const speakAt = async (startIndex: number, startCharOffset = 0) => {
    if (!sentencesRef.current.length && documentKind !== 'epub') return;
    const token = ++playGeneration;
    setPlaying(true);
    setBusy(true);
    try {
      void requestBackgroundPermission();
      await ensureReady();
      await SystemTts.startPlaybackSession();
      setSessionActive(true);
      // The EPUB WebView reports the whole book's sentences asynchronously; wait for
      // them before reading so we don't start on an empty list.
      if (documentKind === 'epub' && !sentencesRef.current.length) {
        setStatus('Preparing book...');
        await new Promise<Sentence[]>(resolve => {
          let settled = false;
          const finish = (value: Sentence[]) => {
            if (settled) return;
            settled = true;
            resolve(value);
          };
          sentencesResolveRef.current = finish;
          setTimeout(() => finish(sentencesRef.current), 12000);
        });
        if (token !== playGeneration) return;
      }
      let index = startIndex;
      let sleptAtChapter = false;
      while (true) {
        if (token !== playGeneration) return;
        const segment = sentencesRef.current;
        if (index >= segment.length) break;
        const sentence = segment[index];
        // End-of-chapter sleep: stop just before the next chapter/heading begins,
        // leaving the position there so playback resumes at the new chapter.
        if (sleepEndOfChapterRef.current && index > startIndex && isHeading(sentence.text)) {
          setCurrent(index);
          persistProgress(index);
          sleptAtChapter = true;
          break;
        }
        setCurrent(index);
        persistProgress(index);
        setActiveWordCount(0);
        setActiveWordStart(-1);
        const requestedStart = index === startIndex ? startCharOffset : 0;
        const safeStart = Math.max(0, Math.min(sentence.text.length, requestedStart));
        const leadingWhitespace = sentence.text.slice(safeStart).match(/^\s*/)?.[0].length ?? 0;
        updateActiveWordBase(safeStart + leadingWhitespace);
        const {text: speakText, map: speechMap} = speechFor(sentence.text, safeStart);
        speechMapRef.current = speechMap;
        if (speakText.length < 2) {
          index += 1;
          continue;
        }
        setStatus(`Reading ${index + 1} of ${segment.length}`);
        recordLog(`ui reading sentence=${index} chars=${speakText.length}`);
        const speaking = SystemTts.speak(speakText, selectedVoice, speed);
        // Ribbit generates the next sentence while this one plays. Same text as
        // its own speak() will send, or the prefetch is wasted; and none for a
        // sentence the loop will skip or where the chapter sleep timer stops.
        const next = segment[index + 1];
        if (engine !== 'system' && next && !(sleepEndOfChapterRef.current && isHeading(next.text))) {
          const nextText = speechFor(next.text, 0).text;
          if (nextText.length >= 2) SystemTts.prefetch(nextText, speed);
        }
        await speaking;
        if (token !== playGeneration) return;
        index += 1;
      }
      if (sleptAtChapter) {
        // Pause-in-place: keep the media session alive so the notification stays,
        // showing a paused, resumable card at the new chapter.
        await SystemTts.stop();
        setPlaying(false);
        clearWordProgress();
        clearSleepTimer();
        setStatus('Sleep timer · chapter ended');
        return;
      }
      setStatus('Finished');
      setPlaying(false);
      clearWordProgress();
      setSessionActive(false);
      await SystemTts.stopPlaybackSession();
    } catch (error) {
      const message = describeError(error);
      setStatus('Playback failed');
      setPlaying(false);
      clearWordProgress();
      setSessionActive(false);
      await SystemTts.stopPlaybackSession().catch(() => {});
      Alert.alert('Playback failed', message);
      recordLog(`ui playback failed ${message}`);
    } finally {
      if (token === playGeneration) {
        setBusy(false);
      }
    }
  };

  const playPause = async () => {
    if (busy && !playing) return;
    if (playing) {
      recordLog('ui pause pressed');
      playGeneration++;
      setPlaying(false);
      setBusy(false);
      await SystemTts.stop();
      clearWordProgress();
      setStatus('Paused');
      // Keep the foreground media session so the notification stays as a paused,
      // resumable card (Spotify-style). It is torn down on finish / leave / delete.
      return;
    }
    recordLog(`ui play pressed current=${current}`);
    void speakAt(current);
  };

  const skipTo = async (next: number) => {
    const bounded = Math.max(0, Math.min(sentences.length - 1, next));
    const shouldResume = playing;
    recordLog(`ui skip ${current}->${bounded} resume=${shouldResume}`);
    playGeneration++;
    await SystemTts.stop();
    clearWordProgress();
    setCurrent(bounded);
    persistProgress(bounded);
    setPlaying(false);
    setBusy(false);
    if (shouldResume) {
      void speakAt(bounded);
    } else {
      // Keep any live session; the now-playing effect refreshes the notification.
      setStatus(`Ready at ${bounded + 1} of ${sentences.length}`);
    }
  };

  const playEpubFromWord = async (unit: number, charOffset: number) => {
    if (!sentences.length) return;
    const bounded = Math.max(0, Math.min(sentences.length - 1, unit));
    const sentence = sentences[bounded];
    const boundedChar = Math.max(0, Math.min(sentence.text.length, charOffset));
    recordLog(`ui epub word tap unit=${unit} c=${charOffset} -> unit=${bounded} char=${boundedChar}`);
    playGeneration++;
    await SystemTts.stop();
    clearWordProgress();
    setCurrent(bounded);
    persistProgress(bounded);
    setPlaying(false);
    setBusy(false);
    void speakAt(bounded, boundedChar);
  };

  useEffect(() => {
    commandHandlerRef.current = command => {
      if (command === 'pause') {
        void playPause();
      } else if (command === 'previous') {
        void skipTo(current - 1);
      } else if (command === 'next') {
        void skipTo(current + 1);
      }
    };
    timingHandlerRef.current = startWordProgress;
    playPauseRef.current = () => void playPause();
    sleepEndOfChapterRef.current = sleepEndOfChapter;
  });

  // Push the now-playing card (title, passage, play/pause, progress) to the native
  // MediaStyle notification whenever the meaningful state changes. Progress is read
  // from a ref (not a dep) so this doesn't refire on every word tick.
  useEffect(() => {
    if (!sessionActive) return;
    const subtitle = sentences.length
      ? `Passage ${current + 1} of ${sentences.length}`
      : 'Reading';
    const {elapsed, total} = nowPlayingRef.current;
    void SystemTts.updateNowPlaying(
      documentTitle || 'Audio Read',
      subtitle,
      playing,
      elapsed,
      total,
    ).catch(error => recordLog(`ui now-playing update failed ${describeError(error)}`));
  }, [sessionActive, playing, current, documentTitle, sentences.length]);

  useEffect(() => {
    nowPlayingRef.current = {elapsed: elapsedSeconds, total: totalSeconds};
  }, [elapsedSeconds, totalSeconds]);

  useEffect(() => {
    if (sleepDeadline == null) return;
    const tick = () => {
      const remaining = sleepDeadline - Date.now();
      setSleepRemainingMs(Math.max(0, remaining));
      if (remaining <= 0) {
        recordLog('ui sleep timer fired');
        clearSleepTimer();
        if (playing) playPauseRef.current();
      }
    };
    tick();
    const id = setInterval(tick, 1000);
    return () => clearInterval(id);
  }, [sleepDeadline, playing, clearSleepTimer]);

  const previewVoice = useCallback(async (voice: TtsVoice | RibbitId) => {
    try {
      await ensureReady();
      await SystemTts.stop();
      await chooseEngine(typeof voice === 'string' ? voice : 'system');
      if (typeof voice === 'string') {
        void SystemTts.speak('This is a preview of the natural reading voice.', null, 1).catch(error =>
          recordLog(`ui voice preview failed ${describeError(error)}`),
        );
        return;
      }
      recordLog(`ui voice preview ${voice.name}`);
      void SystemTts.speak(
        'This is a preview of the selected reading voice.',
        voice.name,
        1,
      ).catch(error => recordLog(`ui voice preview failed ${describeError(error)}`));
    } catch (error) {
      recordLog(`ui voice preview failed ${describeError(error)}`);
    }
  }, [ensureReady, chooseEngine]);

  // Android's back button: leave the reader, a folder or a selection before
  // leaving the app. (Open sheets and dialogs handle back themselves.)
  useEffect(() => {
    const sub = BackHandler.addEventListener('hardwareBackPress', () => {
      if (view === 'reader') {
        setView('library');
        return true;
      }
      if (selection) {
        setSelection(null);
        return true;
      }
      if (currentFolderId) {
        setCurrentFolderId(null);
        return true;
      }
      return false;
    });
    return () => sub.remove();
  }, [view, selection, currentFolderId]);

  const handlePdfError = useCallback((message: string) => recordLog(`pdf view ${message}`), []);
  const handleEpubError = useCallback((message: string) => recordLog(`epub view ${message}`), []);

  const exportLogs = async () => {
    try {
      recordLog('ui export logs pressed');
      await SystemTts.exportLogs();
    } catch (error) {
      Alert.alert('Could not export logs', describeError(error));
    }
  };

  const renderSentence = (sentence: Sentence) => {
    if (sentence.id !== current) return sentence.text;
    let spokenWords = 0;
    return splitWords(sentence.text).map((part, index) => {
      if (!isWord(part)) return part;
      spokenWords += 1;
      return (
        <Text key={`${sentence.id}-${index}`} style={spokenWords <= activeWordCount && styles.spokenWord}>
          {part}
        </Text>
      );
    });
  };

  const renderSentenceItem = ({item}: {item: Sentence}) => (
    <Text
      onPress={() => skipTo(item.id)}
      style={[
        styles.sentence,
        {fontSize: 19 * fontScale, lineHeight: 32 * lineSpacing},
        item.id === current && styles.currentSentence,
      ]}>
      {renderSentence(item)}
    </Text>
  );

  const bookProgress = (book: LibraryBook) =>
    book.sentenceCount > 0
      ? Math.max(0, Math.min(100, Math.round(((book.lastPosition + 1) / book.sentenceCount) * 100)))
      : 0;

  const renderBookItem = ({item}: {item: LibraryBook}) => {
    const selected = selection?.kind === 'book' && selection.book.id === item.id;
    const percent = bookProgress(item);
    return (
      <TouchableRipple
        style={[styles.listRow, selected && styles.listRowSelected]}
        onPress={() => openLibraryBook(item)}
        onLongPress={() => setSelection({kind: 'book', book: item})}
        delayLongPress={350}
        borderless>
        <View style={styles.bookRow}>
          <View style={styles.bookIcon}>
            <Icon source={KIND_ICONS[item.kind] ?? KIND_ICONS.text} size={26} color={theme.colors.onSurfaceVariant} />
          </View>
          <View style={styles.bookInfo}>
            <Text variant="titleMedium" numberOfLines={2}>
              {item.title}
            </Text>
            <Text variant="bodySmall" style={styles.muted} numberOfLines={1}>
              {item.kind.toUpperCase()} · {percent > 0 ? `${percent}% read` : 'Not started'}
            </Text>
            <ProgressBar progress={percent / 100} style={styles.bookProgress} />
          </View>
        </View>
      </TouchableRipple>
    );
  };

  const renderFolderItem = (folder: Folder) => {
    const count = library.filter(b => b.folderId === folder.id).length;
    const selected = selection?.kind === 'folder' && selection.folder.id === folder.id;
    return (
      <List.Item
        key={folder.id}
        title={folder.name}
        titleNumberOfLines={1}
        description={`${count} ${count === 1 ? 'book' : 'books'}`}
        style={[styles.listRow, selected && styles.listRowSelected]}
        left={props => <List.Icon {...props} icon="folder-outline" />}
        right={props => <List.Icon {...props} icon="chevron-right" />}
        onPress={() => {
          setSelection(null);
          setCurrentFolderId(folder.id);
        }}
        onLongPress={() => setSelection({kind: 'folder', folder})}
      />
    );
  };

  const handleScrollToIndexFailed = (info: {
    index: number;
    highestMeasuredFrameIndex: number;
    averageItemLength: number;
  }) => {
    listRef.current?.scrollToOffset({
      offset: Math.max(0, info.averageItemLength * info.index),
      animated: false,
    });
    setTimeout(() => {
      listRef.current?.scrollToIndex({
        index: info.index,
        animated: true,
        viewPosition: 0.2,
      });
    }, 100);
  };

  const voicePicker = (
    <VoicePicker
      visible={showVoices}
      voices={voices}
      selectedIndex={voiceIndex}
      ribbitSelected={engine === 'system' ? null : engine}
      onSelectRibbit={id => void chooseEngine(id)}
      onSelect={index => {
        setVoiceIndex(index);
        void chooseEngine('system');
      }}
      onPreview={previewVoice}
      onClose={() => {
        void SystemTts.stop();
        setShowVoices(false);
      }}
    />
  );

  const statusBar = (
    <StatusBar barStyle={dark ? 'light-content' : 'dark-content'} backgroundColor={theme.colors.background} />
  );

  if (view === 'library') {
    const currentFolder = folders.find(f => f.id === currentFolderId) ?? null;
    const visibleFolders = currentFolderId ? [] : folders;
    const visibleBooks = library.filter(b => (b.folderId ?? null) === currentFolderId);
    return (
      <SafeAreaView style={styles.screen} edges={['top']}>
        {statusBar}
        {selection ? (
          <Appbar.Header statusBarHeight={0} style={styles.selectionBar}>
            <Appbar.Action icon="close" accessibilityLabel="Cancel" onPress={() => setSelection(null)} />
            <Appbar.Content
              title={selection.kind === 'book' ? selection.book.title : selection.folder.name}
              titleStyle={styles.selectionTitle}
            />
            {selection.kind === 'book' ? (
              <Appbar.Action
                icon="folder-move-outline"
                accessibilityLabel="Move to folder"
                onPress={() => setMoveBook(selection.book)}
              />
            ) : null}
            <Appbar.Action
              icon="delete-outline"
              accessibilityLabel="Delete"
              disabled={busy || playing}
              onPress={() =>
                selection.kind === 'book' ? void deleteBook(selection.book) : deleteFolderNow(selection.folder)
              }
            />
          </Appbar.Header>
        ) : (
          <Appbar.Header statusBarHeight={0} style={styles.appbar}>
            {currentFolder ? <Appbar.BackAction onPress={() => setCurrentFolderId(null)} /> : null}
            <Appbar.Content title={currentFolder ? currentFolder.name : 'Audio Read'} titleStyle={styles.appTitle} />
            <Appbar.Action icon="account-voice" accessibilityLabel="Voice" onPress={() => setShowVoices(true)} />
            <Menu
              visible={showMenu}
              onDismiss={() => setShowMenu(false)}
              anchorPosition="bottom"
              anchor={
                <Appbar.Action icon="dots-vertical" accessibilityLabel="More" onPress={() => setShowMenu(true)} />
              }>
              <Menu.Item
                leadingIcon="folder-plus-outline"
                title="New folder"
                onPress={() => {
                  setShowMenu(false);
                  setNewFolderName('');
                  setShowNewFolder(true);
                }}
              />
              <Menu.Item
                leadingIcon="file-document-outline"
                title="Export logs"
                onPress={() => {
                  setShowMenu(false);
                  void exportLogs();
                }}
              />
            </Menu>
          </Appbar.Header>
        )}

        <FlatList
          data={visibleBooks}
          keyExtractor={item => item.id}
          renderItem={renderBookItem}
          contentContainerStyle={[styles.libraryContent, {paddingBottom: 96 + insets.bottom}]}
          ListHeaderComponent={
            visibleFolders.length ? (
              <View>
                {visibleFolders.map(renderFolderItem)}
                {visibleBooks.length ? <Divider style={styles.sectionDivider} /> : null}
              </View>
            ) : null
          }
          ListEmptyComponent={
            visibleFolders.length ? null : (
              <View style={styles.emptyState}>
                <Icon source="bookshelf" size={56} color={theme.colors.onSurfaceVariant} />
                <Text variant="titleLarge" style={styles.emptyTitle}>
                  {currentFolder ? 'This folder is empty' : 'Your library is empty'}
                </Text>
                <Text variant="bodyMedium" style={[styles.muted, styles.emptyText]}>
                  Add a PDF, EPUB or text file and Audio Read will read it aloud.
                </Text>
              </View>
            )
          }
        />

        <FAB
          icon="plus"
          label="Add book"
          style={[styles.fab, {bottom: 16 + insets.bottom}]}
          onPress={openDocument}
          disabled={busy}
        />

        <Portal>
          <Dialog visible={showNewFolder} onDismiss={() => setShowNewFolder(false)}>
            <Dialog.Title>New folder</Dialog.Title>
            <Dialog.Content>
              <TextInput
                mode="outlined"
                label="Name"
                value={newFolderName}
                onChangeText={setNewFolderName}
                autoFocus
                onSubmitEditing={() => void createFolderNow()}
              />
            </Dialog.Content>
            <Dialog.Actions>
              <Button onPress={() => setShowNewFolder(false)}>Cancel</Button>
              <Button onPress={() => void createFolderNow()}>Create</Button>
            </Dialog.Actions>
          </Dialog>

          <Dialog visible={moveBook != null} onDismiss={() => setMoveBook(null)}>
            <Dialog.Title>Move to</Dialog.Title>
            <Dialog.ScrollArea style={styles.moveList}>
              <ScrollView>
                {[{id: null as string | null, name: 'Library'}, ...folders].map(target => (
                  <List.Item
                    key={target.id ?? 'root'}
                    title={target.name}
                    left={props => <List.Icon {...props} icon={target.id ? 'folder-outline' : 'bookshelf'} />}
                    right={() => (
                      <RadioButton.Android
                        value={target.id ?? 'root'}
                        status={(moveBook?.folderId ?? null) === target.id ? 'checked' : 'unchecked'}
                        onPress={() => moveBook && void moveBookTo(moveBook, target.id)}
                      />
                    )}
                    onPress={() => moveBook && void moveBookTo(moveBook, target.id)}
                  />
                ))}
              </ScrollView>
            </Dialog.ScrollArea>
            <Dialog.Actions>
              <Button onPress={() => setMoveBook(null)}>Cancel</Button>
            </Dialog.Actions>
          </Dialog>
        </Portal>

        {voicePicker}
      </SafeAreaView>
    );
  }

  const playedFraction = totalSeconds > 0 ? Math.min(1, elapsedSeconds / totalSeconds) : 0;

  return (
    <SafeAreaView style={styles.screen} edges={['top']}>
      {statusBar}
      <Appbar.Header statusBarHeight={0} style={styles.appbar}>
        <Appbar.BackAction onPress={() => setView('library')} disabled={busy && !playing} />
        <Appbar.Content
          title={
            <View>
              <Text variant="titleMedium" numberOfLines={1}>
                {documentTitle || 'Reader'}
              </Text>
              <Text variant="bodySmall" style={styles.muted} numberOfLines={1}>
                {documentKind.toUpperCase()} · {formatTotalLength(totalSeconds)}
              </Text>
            </View>
          }
        />
        <Appbar.Action icon="account-voice" accessibilityLabel="Voice" onPress={() => setShowVoices(true)} />
        <Appbar.Action icon="tune-variant" accessibilityLabel="Reading settings" onPress={() => setShowMenu(true)} />
      </Appbar.Header>
      <ProgressBar progress={progress / 100} style={styles.readerProgress} />

      <View style={styles.readerBody}>
        {documentKind === 'pdf' && pdfLoading ? (
          <View style={styles.loading}>
            <ActivityIndicator />
            <Text variant="bodyMedium" style={styles.muted}>
              Opening PDF…
            </Text>
          </View>
        ) : documentKind === 'epub' && epubHtml ? (
          <EpubView
            html={epubHtml}
            baseUrl={epubBaseUrl}
            currentIndex={current}
            activeWordStart={activeWordStart >= 0 ? activeWordBase + activeWordStart : -1}
            dark={dark}
            bg={colors.bg}
            fontScale={fontScale}
            lineSpacing={lineSpacing}
            onSentences={handleEpubSentences}
            onSelectWord={playEpubFromWord}
            onError={handleEpubError}
          />
        ) : documentKind === 'pdf' && pageCount > 0 && activeBookId ? (
          <PdfView
            bookId={activeBookId}
            pageCount={pageCount}
            currentPage={pdfCurrentPage}
            crop={pdfCrop ?? undefined}
            activeBox={activePdfBox}
            activeWordStart={activeWordStart}
            activeWordIndex={activeWordCount - 1}
            colors={colors}
            onSeekToPoint={(page, nx, ny) => {
              // Match by vertical row (paragraphs are full-width blocks), so tapping
              // anywhere on a line works — not just on the ragged text rectangle.
              const onPage = pdfBoxes
                .map((b, i) => ({b, i}))
                .filter(o => o.b != null && o.b.page === page);
              let hit = onPage.find(o =>
                o.b!.rects.some(r => ny >= r.y - 0.006 && ny <= r.y + r.h + 0.006),
              );
              // Otherwise snap to the nearest paragraph on the page by vertical center.
              if (!hit && onPage.length) {
                let bestD = Infinity;
                for (const o of onPage) {
                  const rects = o.b!.rects;
                  const cy =
                    rects.reduce((sum, r) => sum + (r.y + r.h / 2), 0) /
                    Math.max(1, rects.length);
                  const d = Math.abs(cy - ny);
                  if (d < bestD) {
                    bestD = d;
                    hit = o;
                  }
                }
              }
              const target =
                hit?.i ??
                Math.floor((page / Math.max(1, pageCount)) * sentences.length);
              recordLog(
                `pdf tap page=${page} nx=${nx.toFixed(3)} ny=${ny.toFixed(3)} -> unit=${target}`,
              );
              skipTo(target);
            }}
            onError={handlePdfError}
          />
        ) : (
          <FlatList
            ref={listRef}
            data={sentences}
            keyExtractor={item => String(item.id)}
            renderItem={renderSentenceItem}
            contentContainerStyle={styles.readerContent}
            initialNumToRender={20}
            maxToRenderPerBatch={14}
            windowSize={9}
            removeClippedSubviews
            onScrollToIndexFailed={handleScrollToIndexFailed}
          />
        )}
      </View>

      <Surface elevation={2} style={[styles.player, {paddingBottom: 8 + insets.bottom}]}>
        <ProgressBar progress={playedFraction} style={styles.playerProgress} />
        <View style={styles.timeRow}>
          <Text variant="labelMedium" style={styles.time}>
            {formatClock(elapsedSeconds)}
          </Text>
          <Text variant="labelMedium" style={[styles.muted, styles.status]} numberOfLines={1}>
            {status}
          </Text>
          <Text variant="labelMedium" style={[styles.time, styles.timeRight]}>
            {formatClock(totalSeconds)}
          </Text>
        </View>
        <View style={styles.controls}>
          <Chip compact style={styles.sideChip} onPress={() => setShowMenu(true)} accessibilityLabel="Speed">
            {`${speed.toFixed(1)}×`}
          </Chip>
          <IconButton
            icon="skip-previous"
            size={30}
            accessibilityLabel="Previous"
            onPress={() => skipTo(current - 1)}
            disabled={(busy && !playing) || current === 0}
          />
          <FAB
            icon={playing ? 'pause' : 'play'}
            accessibilityLabel={playing ? 'Pause' : 'Play'}
            // While a book is opening, Paper's own disabled colours apply; forcing
            // onPrimary there made the icon vanish into the disabled background.
            style={busy && !playing ? undefined : styles.playFab}
            color={busy && !playing ? undefined : theme.colors.onPrimary}
            loading={busy && !playing}
            onPress={playPause}
            disabled={busy && !playing}
          />
          <IconButton
            icon="skip-next"
            size={30}
            accessibilityLabel="Next"
            onPress={() => skipTo(current + 1)}
            disabled={(busy && !playing) || current >= sentences.length - 1}
          />
          <Chip
            compact
            icon={sleepActive ? 'sleep' : 'timer-outline'}
            style={styles.sideChip}
            onPress={() => setShowMenu(true)}
            accessibilityLabel="Sleep timer">
            {sleepActive ? sleepLabel : 'Sleep'}
          </Chip>
        </View>
      </Surface>

      <Portal>
        <Modal
          visible={showMenu}
          onDismiss={() => setShowMenu(false)}
          contentContainerStyle={[styles.sheet, {paddingBottom: 16 + insets.bottom}]}>
          <View style={styles.sheetHandle} />
          <Text variant="titleLarge" style={styles.sheetTitle}>
            Reading settings
          </Text>
          {documentKind === 'pdf' && pdfCrop ? (
            <List.Item
              title="Crop pages"
              description={describeCrop(pdfCrop)}
              left={props => <List.Icon {...props} icon="crop" />}
              right={props => <List.Icon {...props} icon="chevron-right" />}
              style={styles.sheetItem}
              onPress={() => {
                setShowMenu(false);
                setShowCrop(true);
              }}
            />
          ) : null}
          <Stepper
            label="Speed"
            value={`${speed.toFixed(1)}×`}
            note={playing ? 'Pause to change' : undefined}
            onMinus={() => setSpeed(Math.max(0.7, Number((speed - 0.1).toFixed(1))))}
            onPlus={() => setSpeed(Math.min(1.8, Number((speed + 0.1).toFixed(1))))}
            disabled={playing}
          />
          <Stepper
            label="Text size"
            value={`${Math.round(fontScale * 100)}%`}
            onMinus={() => setFontScale(v => Math.max(0.8, Number((v - 0.1).toFixed(1))))}
            onPlus={() => setFontScale(v => Math.min(1.8, Number((v + 0.1).toFixed(1))))}
          />
          <Stepper
            label="Line spacing"
            value={`${Math.round(lineSpacing * 100)}%`}
            onMinus={() => setLineSpacing(v => Math.max(0.8, Number((v - 0.1).toFixed(1))))}
            onPlus={() => setLineSpacing(v => Math.min(2.2, Number((v + 0.1).toFixed(1))))}
          />
          <Divider style={styles.sheetDivider} />
          <View style={styles.sleepHeader}>
            <Text variant="titleSmall">Sleep timer</Text>
            {sleepActive ? (
              <Text variant="labelLarge" style={styles.muted}>
                {sleepLabel}
              </Text>
            ) : null}
          </View>
          <View style={styles.chipRow}>
            {SLEEP_OPTIONS.map(option => {
              const selected =
                option.minutes == null && option.endOfChapter
                  ? sleepEndOfChapter
                  : option.minutes == null
                    ? !sleepActive
                    : sleepMinutes === option.minutes;
              return (
                <Chip
                  key={option.label}
                  selected={selected}
                  showSelectedOverlay
                  onPress={() => armSleepTimer(option.minutes, Boolean(option.endOfChapter))}>
                  {option.label}
                </Chip>
              );
            })}
          </View>
        </Modal>
      </Portal>

      {voicePicker}
      {showCrop && documentKind === 'pdf' && activeBookId && pdfCrop ? (
        <CropEditor
          bookId={activeBookId}
          pageCount={pageCount}
          startPage={pdfCurrentPage}
          crop={pdfCrop}
          onApply={crop => void applyCrop(crop)}
          onDismiss={() => setShowCrop(false)}
        />
      ) : null}
    </SafeAreaView>
  );
}

const KIND_ICONS: Record<string, string> = {
  epub: 'book-open-page-variant-outline',
  pdf: 'file-pdf-box',
  text: 'text-box-outline',
};

/** A labelled − value + row for the settings sheet. */
function Stepper({
  label,
  value,
  note,
  onMinus,
  onPlus,
  disabled,
}: {
  label: string;
  value: string;
  note?: string;
  onMinus: () => void;
  onPlus: () => void;
  disabled?: boolean;
}) {
  const theme = useTheme();
  return (
    <View style={stepperStyles.row}>
      <View style={stepperStyles.label}>
        <Text variant="bodyLarge">{label}</Text>
        {note ? (
          <Text variant="bodySmall" style={{color: theme.colors.onSurfaceVariant}}>
            {note}
          </Text>
        ) : null}
      </View>
      <IconButton icon="minus" mode="outlined" size={18} onPress={onMinus} disabled={disabled} accessibilityLabel={`Less ${label}`} />
      <Text variant="labelLarge" style={stepperStyles.value}>
        {value}
      </Text>
      <IconButton icon="plus" mode="outlined" size={18} onPress={onPlus} disabled={disabled} accessibilityLabel={`More ${label}`} />
    </View>
  );
}

const stepperStyles = StyleSheet.create({
  row: {
    flexDirection: 'row',
    alignItems: 'center',
    paddingHorizontal: 24,
    paddingVertical: 2,
  },
  label: {
    flex: 1,
  },
  value: {
    minWidth: 48,
    textAlign: 'center',
    fontVariant: ['tabular-nums'],
  },
});

function makeStyles(theme: MD3Theme, colors: Palette) {
  const c = theme.colors;
  return StyleSheet.create({
    screen: {
      flex: 1,
      backgroundColor: c.background,
    },
    appbar: {
      backgroundColor: c.background,
    },
    appTitle: {
      fontWeight: '500',
    },
    selectionBar: {
      backgroundColor: c.secondaryContainer,
    },
    selectionTitle: {
      fontSize: 18,
    },
    muted: {
      color: c.onSurfaceVariant,
    },
    libraryContent: {
      paddingHorizontal: 8,
      paddingTop: 4,
      flexGrow: 1,
    },
    listRow: {
      borderRadius: 16,
      marginVertical: 2,
    },
    listRowSelected: {
      backgroundColor: c.secondaryContainer,
    },
    bookRow: {
      flexDirection: 'row',
      alignItems: 'center',
      gap: 16,
      paddingHorizontal: 12,
      paddingVertical: 12,
    },
    bookIcon: {
      width: 48,
      height: 64,
      borderRadius: 8,
      backgroundColor: c.surfaceVariant,
      alignItems: 'center',
      justifyContent: 'center',
    },
    bookInfo: {
      flex: 1,
      minWidth: 0,
      gap: 4,
    },
    bookProgress: {
      height: 3,
      borderRadius: 2,
      marginTop: 6,
      backgroundColor: c.surfaceVariant,
    },
    sectionDivider: {
      marginVertical: 8,
      marginHorizontal: 12,
    },
    emptyState: {
      flex: 1,
      alignItems: 'center',
      justifyContent: 'center',
      paddingHorizontal: 40,
      gap: 12,
    },
    emptyTitle: {
      marginTop: 8,
    },
    emptyText: {
      textAlign: 'center',
    },
    fab: {
      position: 'absolute',
      right: 16,
    },
    moveList: {
      maxHeight: 360,
      paddingHorizontal: 0,
    },
    readerProgress: {
      height: 2,
      backgroundColor: 'transparent',
    },
    readerBody: {
      flex: 1,
    },
    loading: {
      flex: 1,
      alignItems: 'center',
      justifyContent: 'center',
      gap: 12,
    },
    readerContent: {
      paddingHorizontal: 20,
      paddingTop: 16,
      paddingBottom: 48,
      gap: 10,
    },
    sentence: {
      color: c.onSurface,
      borderRadius: 6,
      paddingHorizontal: 4,
      paddingVertical: 2,
    },
    currentSentence: {
      backgroundColor: colors.highlight,
    },
    spokenWord: {
      backgroundColor: colors.highlightWord,
    },
    player: {
      borderTopLeftRadius: 24,
      borderTopRightRadius: 24,
      paddingTop: 12,
      paddingHorizontal: 16,
    },
    playerProgress: {
      height: 4,
      borderRadius: 2,
      backgroundColor: c.surfaceVariant,
    },
    timeRow: {
      flexDirection: 'row',
      alignItems: 'center',
      marginTop: 6,
      gap: 8,
    },
    time: {
      minWidth: 52,
      fontVariant: ['tabular-nums'],
      color: c.onSurfaceVariant,
    },
    timeRight: {
      textAlign: 'right',
    },
    status: {
      flex: 1,
      textAlign: 'center',
    },
    controls: {
      flexDirection: 'row',
      alignItems: 'center',
      justifyContent: 'space-between',
      marginTop: 4,
    },
    sideChip: {
      minWidth: 72,
      justifyContent: 'center',
    },
    playFab: {
      borderRadius: 28,
      backgroundColor: c.primary,
    },
    sheet: {
      position: 'absolute',
      left: 0,
      right: 0,
      bottom: 0,
      backgroundColor: c.elevation.level1,
      borderTopLeftRadius: 28,
      borderTopRightRadius: 28,
      paddingTop: 8,
    },
    sheetHandle: {
      alignSelf: 'center',
      width: 32,
      height: 4,
      borderRadius: 2,
      backgroundColor: c.outlineVariant,
      marginBottom: 8,
    },
    sheetTitle: {
      paddingHorizontal: 24,
      paddingVertical: 8,
    },
    sheetItem: {
      paddingLeft: 12,
    },
    sheetDivider: {
      marginVertical: 12,
    },
    sleepHeader: {
      flexDirection: 'row',
      justifyContent: 'space-between',
      paddingHorizontal: 24,
      marginBottom: 8,
    },
    chipRow: {
      flexDirection: 'row',
      flexWrap: 'wrap',
      gap: 8,
      paddingHorizontal: 24,
    },
  });
}

export default App;
