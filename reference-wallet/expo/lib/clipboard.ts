/**
 * Cross-platform clipboard copy helper (uses expo-clipboard when linked,
 * navigator.clipboard on web, or Share sheet fallback on bare native builds).
 */
import { Platform, Share } from 'react-native'

interface ExpoClipboardModule {
  setStringAsync?: (text: string) => Promise<boolean>
  getStringAsync?: () => Promise<string>
}

function loadOptionalClipboard(): ExpoClipboardModule | null {
  if (Platform.OS === 'web') return null
  try {
    const modName = 'expo-clipboard'
    // eslint-disable-next-line @typescript-eslint/no-require-imports
    return require(modName) as ExpoClipboardModule
  } catch {
    return null
  }
}

export async function copyText(text: string, shareTitle = 'Copy value'): Promise<'copied' | 'shared'> {
  if (Platform.OS === 'web' && typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
    await navigator.clipboard.writeText(text)
    return 'copied'
  }
  const mod = loadOptionalClipboard()
  if (mod?.setStringAsync) {
    await mod.setStringAsync(text)
    return 'copied'
  }
  await Share.share({ title: shareTitle, message: text })
  return 'shared'
}

/** Read text from clipboard when supported (`expo-clipboard` or web `navigator.clipboard`). Returns `null` if unavailable or empty. */
export async function readClipboardText(): Promise<string | null> {
  if (Platform.OS === 'web' && typeof navigator !== 'undefined' && navigator.clipboard?.readText) {
    try {
      const txt = await navigator.clipboard.readText()
      return txt.trim() ? txt : null
    } catch {
      return null
    }
  }
  const mod = loadOptionalClipboard()
  if (mod?.getStringAsync) {
    try {
      const txt = await mod.getStringAsync()
      return txt.trim() ? txt : null
    } catch {
      return null
    }
  }
  return null
}
