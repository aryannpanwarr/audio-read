import {MD3DarkTheme, MD3LightTheme, type MD3Theme} from 'react-native-paper';

/**
 * Material 3, in neutral greys: the document is the colourful thing on screen,
 * so the chrome around it stays quiet. The one colour is the reading highlight
 * (a soft blue, in the document views), which is what the eye should find.
 */
export const lightTheme: MD3Theme = {
  ...MD3LightTheme,
  roundness: 3,
  colors: {
    ...MD3LightTheme.colors,
    primary: '#3c4043',
    onPrimary: '#ffffff',
    primaryContainer: '#e3e5e8',
    onPrimaryContainer: '#1f1f1f',
    secondary: '#5f6368',
    onSecondary: '#ffffff',
    secondaryContainer: '#e8eaed',
    onSecondaryContainer: '#1f1f1f',
    tertiary: '#5f6368',
    background: '#f8f9fa',
    onBackground: '#1f1f1f',
    surface: '#f8f9fa',
    onSurface: '#1f1f1f',
    surfaceVariant: '#eceef1',
    onSurfaceVariant: '#5f6368',
    outline: '#80868b',
    outlineVariant: '#dadce0',
    inverseSurface: '#303134',
    inverseOnSurface: '#f1f3f4',
    inversePrimary: '#c4c7c5',
    elevation: {
      level0: 'transparent',
      level1: '#f1f3f4',
      level2: '#eceef1',
      level3: '#e8eaed',
      level4: '#e5e7ea',
      level5: '#e1e3e6',
    },
  },
};

export const darkTheme: MD3Theme = {
  ...MD3DarkTheme,
  roundness: 3,
  colors: {
    ...MD3DarkTheme.colors,
    primary: '#e3e3e3',
    onPrimary: '#1f1f1f',
    primaryContainer: '#3c4043',
    onPrimaryContainer: '#e3e3e3',
    secondary: '#c4c7c5',
    onSecondary: '#1f1f1f',
    secondaryContainer: '#3c4043',
    onSecondaryContainer: '#e3e3e3',
    tertiary: '#c4c7c5',
    background: '#131314',
    onBackground: '#e3e3e3',
    surface: '#131314',
    onSurface: '#e3e3e3',
    surfaceVariant: '#2a2b2e',
    onSurfaceVariant: '#c4c7c5',
    outline: '#8e918f',
    outlineVariant: '#444746',
    inverseSurface: '#e3e3e3',
    inverseOnSurface: '#303134',
    inversePrimary: '#3c4043',
    elevation: {
      level0: 'transparent',
      level1: '#1e1f20',
      level2: '#232426',
      level3: '#28292b',
      level4: '#2a2b2d',
      level5: '#2d2e31',
    },
  },
};

/** Flat palette for the document views, which draw their own surfaces. */
export type Palette = {
  bg: string;
  surface: string;
  surface2: string;
  text: string;
  muted: string;
  border: string;
  accent: string;
  accentText: string;
  /** Soft block behind the sentence being read; the word gets a stronger fill. */
  highlight: string;
  highlightWord: string;
};

export function paletteFor(theme: MD3Theme, dark: boolean): Palette {
  const c = theme.colors;
  return {
    bg: c.background,
    surface: c.elevation.level1,
    surface2: c.surfaceVariant,
    text: c.onSurface,
    muted: c.onSurfaceVariant,
    border: c.outlineVariant,
    accent: c.primary,
    accentText: c.onPrimary,
    highlight: dark ? 'rgba(138,180,248,0.16)' : 'rgba(26,115,232,0.10)',
    highlightWord: dark ? 'rgba(138,180,248,0.42)' : 'rgba(26,115,232,0.28)',
  };
}
