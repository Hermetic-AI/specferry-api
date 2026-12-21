import type { ExecRequest, ExecResult } from '@/exec/types'
import { isPlaceholderSecretValue, maskText, SECRET_MASK } from './mask'
import {
  displayUrl, isSensitiveHeaderName, isSensitiveKeyName, isSensitiveParamName,
  isVariableExpressionValue, sanitizeJsonText, sanitizeRequestForShare, SHARE_SECRET_PLACEHOLDER,
} from './sanitize'

/** Reuse the request's credential names, not whichever API happens to be selected at completion. */
function sensitiveHeader(name: string, apiKeyName?: string) {
  return isSensitiveHeaderName(name) || name.toLowerCase() === apiKeyName?.toLowerCase()
}

/** Collect credential echoes for diagnostics, including raw Basic and its encoded form.
 * Structured fields are masked separately, before shell quoting or JSON serialization. */
export function requestPrivacy(req?: ExecRequest, secrets: string[] = [], apiKeyName?: string, response?: ExecResult) {
  const values = new Set<string>()
  const usernames: string[] = []
  function add(value?: string) {
    if (!value || isPlaceholderSecretValue(value) || isVariableExpressionValue(value)) return
    values.add(value)
    const encoded = encodeURIComponent(value.replace(/[\uD800-\uDFFF]/gu, '\uFFFD'))
    values.add(encoded)
    values.add(encoded.replaceAll('%20', '+'))
    values.add(JSON.stringify(value).slice(1, -1))
  }
  secrets.forEach(add)
  add(req?.token)
  for (const [key, value] of [...(req?.headers ?? []), ...(response?.headers ?? [])]) {
    if (!sensitiveHeader(key, apiKeyName)) continue
    add(value)
    if (/authorization$/i.test(key)) add(value.replace(/^\S+\s+/, ''))
    if (/authorization$/i.test(key) && /^Basic\s+/i.test(value)) {
      try {
        const bytes = Uint8Array.from(atob(value.replace(/^Basic\s+/i, '')), c => c.charCodeAt(0))
        const username = new TextDecoder().decode(bytes).split(':')[0]
        if (username) usernames.push(username, encodeURIComponent(username))
      } catch { /* The opaque header is already masked. */ }
    }
    if (/cookie$/i.test(key)) {
      for (const part of value.split(';')) add(part.slice(part.indexOf('=') + 1).trim())
    }
  }
  function addQuery(query: string) {
    new URLSearchParams(query).forEach((v, name) => {
      if (isSensitiveParamName(name) || name === apiKeyName) add(v)
    })
  }
  if (req?.url.includes('?')) addQuery(req.url.slice(req.url.indexOf('?') + 1).split('#')[0]!)
  for (const field of req?.bodyFields ?? [])
    if (isSensitiveParamName(field.name)) add(field.value)

  function addBody(body?: string) {
    if (!body || !/^\s*[[{]/.test(body)) return
    try {
      JSON.parse(body, (key, value: unknown) => {
        if (isSensitiveKeyName(key) && typeof value === 'string') add(value)
        return value
      })
    } catch { /* Incomplete and non-JSON responses are not persisted. */ }
  }
  if (req?.bodyType === 'form-urlencoded') addQuery(req.body ?? '')
  else addBody(req?.body)
  addBody(response?.body)

  const mask = (s: string) => values.has(s) ? SECRET_MASK : maskText(s, values)
  function urlOf(url: string) {
    const clean = displayUrl(url, apiKeyName)
    // Apply value-based masking to individual values. A Basic username like "user"
    // must not rename a public query parameter or JSON key also called "user".
    return clean.split(/(?=[?&#])/).map(part => {
      const eq = part.indexOf('=')
      return eq === -1 ? mask(part) : part.slice(0, eq + 1) + mask(part.slice(eq + 1))
    }).join('')
  }
  const text = (s: string) => {
    if (/^(?:[a-z][a-z0-9+.-]*:\/\/|\/)/i.test(s)) return urlOf(s)
    return displayUrl(maskText(mask(s), usernames), apiKeyName)
  }
  return { url: urlOf(req?.url ?? ''), text, urlOf, mask }
}

function shellQuote(value: string) {
  return "'" + value.replaceAll("'", "'\\''") + "'"
}

function cookieTemplate(value: string) {
  return value.split(';').map(part => {
    const name = part.match(/^\s*([!#$%&'*+.^_\x60|~\w-]+)\s*=/)?.[1]
    return name ? name + '=' + SHARE_SECRET_PLACEHOLDER : SHARE_SECRET_PLACEHOLDER
  }).join('; ')
}

function maskBody(body: string, type: string | undefined, mask: (s: string) => string) {
  if (type === 'form-urlencoded') {
    return body.replace(/=([^&]*)/g, (_, value: string) => '=' + mask(value))
  }
  return sanitizeJsonText(body, 'body', [], 'body', mask)
}

/** Build from the same prepared request as execution. No raw file contents, file paths or signatures. */
export function shareCurl(req: ExecRequest, secrets: string[], apiKeyName?: string, sse = false) {
  const privacy = requestPrivacy(req, secrets, apiKeyName)
  const parts = ['curl', '-X', req.method, shellQuote(privacy.url)]
  if (privacy.url.includes('{')) parts.push('--globoff')
  for (const [key, value] of req.headers) {
    const name = key.toLowerCase()
    if (name === 'content-length' || (sse && name === 'accept') ||
        (req.bodyType === 'multipart' && name === 'content-type')) continue
    let safe = privacy.text(value)
    if (sensitiveHeader(key, apiKeyName) && value && !isVariableExpressionValue(value)) {
      const scheme = /authorization$/i.test(name) ? value.match(/^(?:Basic|Bearer|Digest|Token)\s+/i)?.[0] : ''
      safe = name === 'cookie' ? cookieTemplate(value) : (scheme ?? '') + SHARE_SECRET_PLACEHOLDER
    }
    parts.push('-H', shellQuote(key + ': ' + safe))
  }
  if (sse) parts.push('-H', shellQuote('Accept: text/event-stream'))

  let file = false
  const safe = sanitizeRequestForShare(req)
  if (req.bodyType === 'binary') {
    file = true
    parts.push('--data-binary', "'@{{FILE}}'")
  } else if (req.bodyType === 'multipart') {
    for (const field of safe.bodyFields ?? []) {
      if (field.kind === 'file') {
        file = true
        parts.push('-F', shellQuote(field.name + '=@{{FILE}}'))
      } else {
        // --form-string keeps text beginning with @ or < from opening a local file.
        parts.push('--form-string', shellQuote(field.name + '=' + privacy.mask(field.value ?? '')))
      }
    }
  } else if (safe.body) parts.push('--data-raw', shellQuote(maskBody(safe.body, req.bodyType, privacy.mask)))
  return { command: parts.join(' '), file }
}
