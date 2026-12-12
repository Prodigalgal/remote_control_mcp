import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from 'react'
import {
  THEMES,
  getThemeDefinition,
  isColorModePreference,
  isThemeId,
  type ColorMode,
  type ColorModePreference,
  type ThemeDefinition,
  type ThemeId,
} from '../themes/registry'

export type { ColorMode, ColorModePreference, ThemeDefinition, ThemeId }

interface ThemeContextValue {
  /** All registered visual themes (each supports both Dark & Light modes). */
  themes: readonly ThemeDefinition[]
  /** Selected visual style theme (`liquid-glass`, `minimal`, `jade`, `titanium`). */
  theme: ThemeId
  activeTheme: ThemeDefinition
  setTheme: (next: ThemeId) => void

  /** Independent color mode axis (`dark`, `light`, `system`). */
  modePreference: ColorModePreference
  resolvedMode: ColorMode
  setModePreference: (next: ColorModePreference) => void
  toggleMode: () => void

  /** Independent high-contrast / reduced-transparency accessibility axis. */
  highContrast: boolean
  setHighContrast: (value: boolean) => void
}

const THEME_STYLE_KEY = 'rcm-ui-theme-style'
const COLOR_MODE_KEY = 'rcm-ui-color-mode'
const HIGH_CONTRAST_KEY = 'rcm-ui-high-contrast'
const LEGACY_THEME_KEY = 'rcm-ui-theme'
const LEGACY_TRANSPARENCY_KEY = 'rcm-ui-reduced-transparency'

const ThemeContext = createContext<ThemeContextValue | null>(null)

function readInitialTheme(): ThemeId {
  try {
    const saved = window.localStorage.getItem(THEME_STYLE_KEY)
    if (isThemeId(saved)) return saved
    // Graceful migration from legacy single-axis theme keys
    const legacy = window.localStorage.getItem(LEGACY_THEME_KEY)
    if (legacy === 'emerald') return 'jade'
    if (legacy === 'sunset') return 'titanium'
  } catch {
    /* Storage may be unavailable in restricted contexts. */
  }
  return 'liquid-glass'
}

function readInitialModePreference(): ColorModePreference {
  try {
    const saved = window.localStorage.getItem(COLOR_MODE_KEY)
    if (isColorModePreference(saved)) return saved
    const legacy = window.localStorage.getItem(LEGACY_THEME_KEY)
    if (isColorModePreference(legacy)) return legacy
    if (legacy === 'sakura') return 'light'
  } catch {
    /* Storage may be unavailable in restricted contexts. */
  }
  return 'dark'
}

function readInitialHighContrast(): boolean {
  try {
    const saved = window.localStorage.getItem(HIGH_CONTRAST_KEY)
    if (saved !== null) return saved === 'true'
    return window.localStorage.getItem(LEGACY_TRANSPARENCY_KEY) === 'true'
  } catch {
    return false
  }
}

function getSystemMode(): ColorMode {
  return window.matchMedia?.('(prefers-color-scheme: light)').matches ? 'light' : 'dark'
}

/**
 * Manages 3 orthogonal appearance axes:
 *   1. Visual Theme (`liquid-glass` | `minimal` | `jade` | `titanium`)
 *   2. Color Mode (`dark` | `light` | `system`)
 *   3. High Contrast / Reduced Transparency (`boolean`)
 */
export function ThemeProvider({ children }: { children: ReactNode }) {
  const [theme, setThemeState] = useState<ThemeId>(readInitialTheme)
  const [modePreference, setModePreferenceState] = useState<ColorModePreference>(readInitialModePreference)
  const [systemMode, setSystemMode] = useState<ColorMode>(getSystemMode)
  const [highContrast, setHighContrastState] = useState<boolean>(readInitialHighContrast)

  useEffect(() => {
    const media = window.matchMedia?.('(prefers-color-scheme: light)')
    if (!media) return
    const update = () => setSystemMode(media.matches ? 'light' : 'dark')
    media.addEventListener('change', update)
    return () => media.removeEventListener('change', update)
  }, [])

  const resolvedMode: ColorMode = modePreference === 'system' ? systemMode : modePreference
  const activeTheme = useMemo(() => getThemeDefinition(theme), [theme])

  useEffect(() => {
    const root = document.documentElement
    root.dataset.theme = activeTheme.id
    root.dataset.mode = resolvedMode
    root.dataset.highContrast = highContrast ? 'true' : 'false'
  }, [activeTheme.id, resolvedMode, highContrast])

  const setTheme = useCallback((next: ThemeId) => {
    setThemeState(next)
    try {
      window.localStorage.setItem(THEME_STYLE_KEY, next)
    } catch {
      /* Ignore storage write failures. */
    }
  }, [])

  const setModePreference = useCallback((next: ColorModePreference) => {
    setModePreferenceState(next)
    try {
      window.localStorage.setItem(COLOR_MODE_KEY, next)
    } catch {
      /* Ignore storage write failures. */
    }
  }, [])

  const toggleMode = useCallback(() => {
    setModePreference(resolvedMode === 'dark' ? 'light' : 'dark')
  }, [resolvedMode, setModePreference])

  const setHighContrast = useCallback((value: boolean) => {
    setHighContrastState(value)
    try {
      window.localStorage.setItem(HIGH_CONTRAST_KEY, value ? 'true' : 'false')
    } catch {
      /* Ignore storage write failures. */
    }
  }, [])

  return (
    <ThemeContext.Provider
      value={{
        themes: THEMES,
        theme,
        activeTheme,
        setTheme,
        modePreference,
        resolvedMode,
        setModePreference,
        toggleMode,
        highContrast,
        setHighContrast,
      }}
    >
      {children}
    </ThemeContext.Provider>
  )
}

export function useTheme(): ThemeContextValue {
  const ctx = useContext(ThemeContext)
  if (!ctx) throw new Error('useTheme requires ThemeProvider')
  return ctx
}
