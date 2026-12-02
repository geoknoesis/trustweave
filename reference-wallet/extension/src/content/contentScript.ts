/**
 * Self-contained activeTab content scanner script for the TrustWeave Chrome Extension.
 *
 * ZERO external imports — compiles to a classic IIFE (`dist/content.js`) safe for
 * `chrome.scripting.executeScript({ target: { tabId }, files: ['content.js'] })`.
 *
 * Extracts:
 *  - Current `pageUrl` and `pageOrigin`
 *  - `openid-credential-offer://`, `openid4vp://`, and `/claim/` links/attributes
 *  - Visible text snippets containing OpenID4VCI / OpenID4VP / claim URIs
 *  - Visible square `<canvas>`, `<img>`, and `<svg>` QR candidates as data URLs
 */
(() => {
  const MAX_QR_IMAGES = 8
  const MAX_TEXT_SNIPPETS = 20

  const linksSet = new Set<string>()
  const textSet = new Set<string>()
  const qrDataUrls: string[] = []

  const isCandidateText = (s: string): boolean => {
    const lower = s.toLowerCase()
    return (
      lower.includes('openid-credential-offer://') ||
      lower.includes('openid4vp://') ||
      /https?:\/\/[^\s"'<>]+\/claim\/[^\s"'<>]+/i.test(s)
    )
  }

  // 1. Scan anchor links & explicit data attributes
  const anchors = document.querySelectorAll('a[href], [data-offer-uri], [data-request-uri], [data-credential-offer]')
  anchors.forEach((el) => {
    const candidates = [
      el.getAttribute('href'),
      el.getAttribute('data-offer-uri'),
      el.getAttribute('data-request-uri'),
      el.getAttribute('data-credential-offer'),
    ]
    for (const raw of candidates) {
      if (!raw) continue
      const trimmed = raw.trim()
      if (!trimmed) continue
      if (isCandidateText(trimmed)) {
        linksSet.add(trimmed)
      } else if (trimmed.startsWith('/claim/')) {
        try {
          linksSet.add(new URL(trimmed, window.location.origin).toString())
        } catch {
          // ignore invalid relative URL
        }
      }
    }
  })

  // 2. Scan visible text nodes / code blocks / inputs for embedded URIs
  const textContainers = document.querySelectorAll('code, pre, textarea, input[type="text"], input[type="url"], p, span, div')
  for (let i = 0; i < textContainers.length && textSet.size < MAX_TEXT_SNIPPETS; i++) {
    const el = textContainers[i]
    const raw =
      el instanceof HTMLInputElement || el instanceof HTMLTextAreaElement
        ? el.value
        : el.childElementCount === 0
          ? el.textContent
          : null
    if (!raw) continue
    const trimmed = raw.trim()
    if (trimmed.length >= 16 && trimmed.length <= 4096 && isCandidateText(trimmed)) {
      textSet.add(trimmed)
    }
  }

  // 3. Helper to detect visible, roughly square QR elements
  const isVisibleSquare = (el: Element): boolean => {
    const rect = el.getBoundingClientRect()
    if (rect.width < 64 || rect.height < 64 || rect.width > 1200 || rect.height > 1200) {
      return false
    }
    const ratio = rect.width / rect.height
    if (ratio < 0.8 || ratio > 1.25) return false
    const style = window.getComputedStyle(el)
    return style.display !== 'none' && style.visibility !== 'hidden' && parseFloat(style.opacity || '1') > 0
  }

  // 3a. <canvas> QR elements
  const canvases = document.querySelectorAll('canvas')
  for (let i = 0; i < canvases.length && qrDataUrls.length < MAX_QR_IMAGES; i++) {
    const canvas = canvases[i]
    if (!isVisibleSquare(canvas)) continue
    try {
      const dataUrl = canvas.toDataURL('image/png')
      if (dataUrl.startsWith('data:image/')) qrDataUrls.push(dataUrl)
    } catch {
      // Tainted canvas — skip safely
    }
  }

  // 3b. <img> QR elements (data URLs or same-origin images)
  const imgs = document.querySelectorAll('img')
  for (let i = 0; i < imgs.length && qrDataUrls.length < MAX_QR_IMAGES; i++) {
    const img = imgs[i]
    if (!img.complete || img.naturalWidth === 0 || !isVisibleSquare(img)) continue
    if (img.src.startsWith('data:image/')) {
      qrDataUrls.push(img.src)
      continue
    }
    try {
      const temp = document.createElement('canvas')
      temp.width = Math.min(512, img.naturalWidth)
      temp.height = Math.min(512, img.naturalHeight)
      const ctx = temp.getContext('2d')
      if (ctx) {
        ctx.fillStyle = '#ffffff'
        ctx.fillRect(0, 0, temp.width, temp.height)
        ctx.drawImage(img, 0, 0, temp.width, temp.height)
        const dataUrl = temp.toDataURL('image/png')
        if (dataUrl.startsWith('data:image/')) qrDataUrls.push(dataUrl)
      }
    } catch {
      // Cross-origin tainted image — skip safely
    }
  }

  // 3c. <svg> QR elements (common with react-qr-code / TrustWeave SaaS!)
  const svgs = document.querySelectorAll('svg')
  for (let i = 0; i < svgs.length && qrDataUrls.length < MAX_QR_IMAGES; i++) {
    const svg = svgs[i]
    if (!isVisibleSquare(svg)) continue
    // QR SVGs typically have many path/rect primitives or explicit qr role/class/aria-label
    const primitiveCount = svg.querySelectorAll('path, rect').length
    const hint = `${svg.getAttribute('aria-label') ?? ''} ${svg.getAttribute('class') ?? ''}`.toLowerCase()
    if (primitiveCount < 2 && !hint.includes('qr')) continue
    try {
      const clone = svg.cloneNode(true) as SVGSVGElement
      if (!clone.getAttribute('xmlns')) {
        clone.setAttribute('xmlns', 'http://www.w3.org/2000/svg')
      }
      const rect = svg.getBoundingClientRect()
      if (!clone.getAttribute('width')) clone.setAttribute('width', String(Math.round(rect.width)))
      if (!clone.getAttribute('height')) clone.setAttribute('height', String(Math.round(rect.height)))
      const serialized = new XMLSerializer().serializeToString(clone)
      const b64 = btoa(unescape(encodeURIComponent(serialized)))
      qrDataUrls.push(`data:image/svg+xml;base64,${b64}`)
    } catch {
      // Skip unserializable SVG
    }
  }

  const scanResult = {
    pageUrl: window.location.href,
    pageOrigin: window.location.origin,
    links: Array.from(linksSet),
    textSnippets: Array.from(textSet),
    qrDataUrls,
  }

  ;(globalThis as unknown as { __trustweaveLastScan?: typeof scanResult }).__trustweaveLastScan = scanResult
  return scanResult
})()
