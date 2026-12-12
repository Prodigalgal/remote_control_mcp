export type ColorMode = 'dark' | 'light'

export type ColorModePreference = ColorMode | 'system'

export type ThemeId = 'liquid-glass' | 'minimal' | 'jade' | 'titanium'

export interface ThemeModePreview {
  backdrop: string
  accent: string
  surface: string
  border: string
  dot: string
}

export interface ThemeDefinition {
  id: ThemeId
  name: string
  englishName: string
  materialBadge: string
  tagline: string
  preview: Record<ColorMode, ThemeModePreview>
}

/**
 * Orthogonal Theme Registry — Single source of truth for all visual themes.
 * Every theme automatically supports BOTH Dark & Light color modes plus High-Contrast AX.
 *
 * How to add a new theme:
 *   1. Add `web/src/styles/themes/<id>.css` with `[data-theme="<id>"][data-mode="dark"]`
 *      and `[data-theme="<id>"][data-mode="light"]`, and import it in `themes/index.css`.
 *   2. Add `<id>` to `ThemeId` and append one metadata entry to `THEMES` below.
 */
export const THEMES: readonly ThemeDefinition[] = [
  {
    id: 'liquid-glass',
    name: '液态玻璃',
    englishName: 'Liquid Glass',
    materialBadge: '光学折射',
    tagline: '流动极光 · 高光棱边 · 苹果/澎湃质感',
    preview: {
      dark: {
        backdrop: 'linear-gradient(135deg, #071026 0%, #102454 55%, #1c174a 100%)',
        accent: '#2d9cff',
        surface: 'rgba(20, 34, 66, 0.62)',
        border: 'rgba(255, 255, 255, 0.34)',
        dot: 'linear-gradient(135deg, #5ce1ff 0%, #2d9cff 55%, #8b5cf6 100%)',
      },
      light: {
        backdrop: 'linear-gradient(135deg, #d7e7fb 0%, #eaf0fc 52%, #e4defa 100%)',
        accent: '#0071e3',
        surface: 'rgba(255, 255, 255, 0.72)',
        border: 'rgba(255, 255, 255, 0.92)',
        dot: 'linear-gradient(135deg, #38bdf8 0%, #0071e3 100%)',
      },
    },
  },
  {
    id: 'minimal',
    name: '极简瑞士',
    englishName: 'Swiss Minimal',
    materialBadge: '纯净哑光',
    tagline: '零模糊干扰 · 精细线框 · 极客专注',
    preview: {
      dark: {
        backdrop: '#0b0c10',
        accent: '#6e7bf2',
        surface: '#161922',
        border: '#2e3444',
        dot: 'linear-gradient(135deg, #838ff7 0%, #4f46e5 100%)',
      },
      light: {
        backdrop: '#f3f4f6',
        accent: '#4f46e5',
        surface: '#ffffff',
        border: '#d6dce6',
        dot: 'linear-gradient(135deg, #6366f1 0%, #3730a3 100%)',
      },
    },
  },
  {
    id: 'jade',
    name: '森屿青瓷',
    englishName: 'Jade Ceramic',
    materialBadge: '温润瓷釉',
    tagline: '深林翡翠 / 青瓷玉露 · 自然柔和',
    preview: {
      dark: {
        backdrop: 'linear-gradient(135deg, #061311 0%, #0d2420 100%)',
        accent: '#14c98f',
        surface: '#112a26',
        border: 'rgba(130, 210, 186, 0.28)',
        dot: 'linear-gradient(135deg, #3adcd0 0%, #14c98f 100%)',
      },
      light: {
        backdrop: 'linear-gradient(135deg, #ebf4f0 0%, #e9f2f2 100%)',
        accent: '#0b8a62',
        surface: '#ffffff',
        border: '#c3dcd1',
        dot: 'linear-gradient(135deg, #2dd4bf 0%, #0b8a62 100%)',
      },
    },
  },
  {
    id: 'titanium',
    name: '钛金暖暮',
    englishName: 'Warm Titanium',
    materialBadge: '暖感纸韵',
    tagline: '沙漠钛金 / 羊皮暖杏 · 温润护眼',
    preview: {
      dark: {
        backdrop: 'linear-gradient(135deg, #140f0d 0%, #241918 100%)',
        accent: '#f08336',
        surface: '#261d1b',
        border: 'rgba(232, 198, 174, 0.24)',
        dot: 'linear-gradient(135deg, #f7be6d 0%, #f08336 100%)',
      },
      light: {
        backdrop: 'linear-gradient(135deg, #f5efe7 0%, #f4ebe6 100%)',
        accent: '#c95a16',
        surface: '#fffdf9',
        border: '#decbb7',
        dot: 'linear-gradient(135deg, #f59e0b 0%, #c95a16 100%)',
      },
    },
  },
] as const

const THEME_MAP = new Map<ThemeId, ThemeDefinition>(THEMES.map((item) => [item.id, item]))

export function isThemeId(value: string | null | undefined): value is ThemeId {
  return Boolean(value && THEME_MAP.has(value as ThemeId))
}

export function isColorModePreference(value: string | null | undefined): value is ColorModePreference {
  return value === 'dark' || value === 'light' || value === 'system'
}

export function getThemeDefinition(id: ThemeId): ThemeDefinition {
  return THEME_MAP.get(id) ?? THEMES[0]
}
