/**
 * Graceful biometric / device confirmation helper for the Expo mobile wallet.
 *
 * Uses `expo-local-authentication` automatically when installed in a native build,
 * and falls back cleanly to an explicit in-app confirmation dialog when running
 * without that native module (e.g., web preview or minimal Expo Go builds).
 */
import { Alert, Platform } from 'react-native'

interface LocalAuthModule {
  hasHardwareAsync?: () => Promise<boolean>
  isEnrolledAsync?: () => Promise<boolean>
  getEnrolledLevelAsync?: () => Promise<number>
  SecurityLevel?: {
    NONE?: number
    SECRET?: number
    BIOMETRIC_WEAK?: number
    BIOMETRIC_STRONG?: number
  }
  authenticateAsync?: (opts: {
    promptMessage: string
    cancelLabel?: string
    fallbackLabel?: string
    disableDeviceFallback?: boolean
  }) => Promise<{ success: boolean; error?: string }>
}

let activeAuthPrompts = 0

/**
 * True while a native OS biometric/passcode prompt is actively presented.
 * Used on iOS so transient `AppState === 'inactive'` during Face ID / Touch ID /
 * passcode prompts does not flash the app-switcher privacy curtain over the prompt.
 */
export function isBiometricPromptActive(): boolean {
  return activeAuthPrompts > 0
}

function loadOptionalLocalAuth(): LocalAuthModule | null {
  if (Platform.OS === 'web') return null
  try {
    // Static require ensures Metro bundles expo-local-authentication on native iOS/Android builds.
    // eslint-disable-next-line @typescript-eslint/no-require-imports
    return require('expo-local-authentication') as LocalAuthModule
  } catch {
    return null
  }
}

async function detectNativeAuth(mod: LocalAuthModule | null): Promise<{
  biometrics: boolean
  devicePasscode: boolean
}> {
  if (!mod) return { biometrics: false, devicePasscode: false }
  try {
    const [hw, enrolled, enrolledLevel] = await Promise.all([
      mod.hasHardwareAsync ? mod.hasHardwareAsync() : Promise.resolve(false),
      mod.isEnrolledAsync ? mod.isEnrolledAsync() : Promise.resolve(false),
      mod.getEnrolledLevelAsync ? mod.getEnrolledLevelAsync() : Promise.resolve(0),
    ])
    const secretLevel = mod.SecurityLevel?.SECRET ?? 1
    const biometrics = Boolean(hw && enrolled)
    const devicePasscode = !biometrics && enrolledLevel >= secretLevel
    return { biometrics, devicePasscode }
  } catch {
    return { biometrics: false, devicePasscode: false }
  }
}

export async function getBiometricAvailability(): Promise<{
  nativeBiometricsAvailable: boolean
  label: string
}> {
  const mod = loadOptionalLocalAuth()
  const { biometrics, devicePasscode } = await detectNativeAuth(mod)
  if (biometrics) {
    return {
      nativeBiometricsAvailable: true,
      label: Platform.OS === 'ios' ? 'Face ID / Touch ID' : 'Fingerprint / Biometrics',
    }
  }
  if (devicePasscode) {
    return {
      nativeBiometricsAvailable: true,
      label: Platform.OS === 'ios' ? 'Device passcode' : 'Screen lock',
    }
  }
  return {
    nativeBiometricsAvailable: false,
    label: 'Device confirmation',
  }
}

/**
 * Request explicit biometric, OS device passcode, or confirmation approval
 * before sensitive actions (unlocking, sharing a credential, toggling lock off,
 * or resetting the wallet).
 */
export async function confirmSensitiveAction(reason: string): Promise<boolean> {
  const mod = loadOptionalLocalAuth()
  if (mod?.authenticateAsync) {
    const { biometrics, devicePasscode } = await detectNativeAuth(mod)
    if (biometrics || devicePasscode) {
      activeAuthPrompts += 1
      try {
        const res = await mod.authenticateAsync({
          promptMessage: reason,
          cancelLabel: 'Cancel',
          fallbackLabel: 'Use passcode',
          disableDeviceFallback: false,
        })
        return Boolean(res.success)
      } catch {
        return false
      } finally {
        activeAuthPrompts = Math.max(0, activeAuthPrompts - 1)
      }
    }
  }

  // Fallback confirmation dialog when native LocalAuthentication isn't linked.
  return new Promise<boolean>((resolve) => {
    let settled = false
    const done = (val: boolean) => {
      if (settled) return
      settled = true
      resolve(val)
    }
    Alert.alert(
      'Confirm action',
      reason,
      [
        { text: 'Cancel', style: 'cancel', onPress: () => done(false) },
        { text: 'Confirm', onPress: () => done(true) },
      ],
      { cancelable: true, onDismiss: () => done(false) },
    )
  })
}
