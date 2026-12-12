import { createContext, useCallback, useContext, useEffect, useState, type ReactNode } from 'react'

export type ThemePreference = 'dark' | 'light' | 'system'
export type ResolvedTheme = 'dark' | 'light'

interface ThemeContextValue {
  preference: ThemePreference
  resolvedTheme: ResolvedTheme
  setPreference: (pref: ThemePreference) => void
  toggleTheme: () => void
  reducedTransparency: boolean
  setReducedTransparency: (value: boolean) => void
}

const THEME_KEY = 'rcm-ui-theme'
const TRANSPARENCY_KEY = 'rcm-ui-reduced-transparency'

const ThemeContext = createContext<ThemeContextValue | null>(null)

function readInitialPreference(): ThemePreference {
  try {
    const saved = window.localStorage.getItem(THEME_KEY)
    if (saved === 'dark' || saved === 'light' || saved === 'system') return saved
  } catch {
    /* Storage may be unavailable in restricted contexts. */
  }
  return 'dark'
}

function readInitialReducedTransparency(): boolean {
  try {
    return window.localStorage.getItem(TRANSPARENCY_KEY) === 'true'
  } catch {
    return false
  }
}

function getSystemTheme(): ResolvedTheme {
  return window.matchMedia?.('(prefers-color-scheme: light)').matches ? 'light' : 'dark'
}

/** Manages Apple Liquid Glass appearance (Dark/Light/System) & Reduced Transparency AX preference. */
export function ThemeProvider({ children }: { children: ReactNode }) {
  const [preference, setPreferenceState] = useState<ThemePreference>(readInitialPreference)
  const [systemTheme, setSystemTheme] = useState<ResolvedTheme>(getSystemTheme)
  const [reducedTransparency, setReducedTransparencyState] = useState<boolean>(readInitialReducedTransparency)

  useEffect(() => {
    const media = window.matchMedia?.('(prefers-color-scheme: light)')
    if (!media) return
    const update = () => setSystemTheme(media.matches ? 'light' : 'dark')
    media.addEventListener('change', update)
    return () => media.removeEventListener('change', update)
  }, [])

  const resolvedTheme: ResolvedTheme = preference === 'system' ? systemTheme : preference

  useEffect(() => {
    document.documentElement.dataset.theme = resolvedTheme
    document.documentElement.dataset.reducedTransparency = reducedTransparency ? 'true' : 'false'
  }, [resolvedTheme, reducedTransparency])

  const setPreference = useCallback((pref: ThemePreference) => {
    setPreferenceState(pref)
    try {
      window.localStorage.setItem(THEME_KEY, pref)
    } catch {
      /* Ignore storage write failures. */
    }
  }, [])

  const toggleTheme = useCallback(() => {
    setPreference(resolvedTheme === 'dark' ? 'light' : 'dark')
  }, [resolvedTheme, setPreference])

  const setReducedTransparency = useCallback((value: boolean) => {
    setReducedTransparencyState(value)
    try {
      window.localStorage.setItem(TRANSPARENCY_KEY, value ? 'true' : 'false')
    } catch {
      /* Ignore storage write failures. */
    }
  }, [])

  return (
    <ThemeContext.Provider
      value={{
        preference,
        resolvedTheme,
        setPreference,
        toggleTheme,
        reducedTransparency,
        setReducedTransparency,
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
