/**
 * D-pad / arrow-key navigation for Android TV and keyboards.
 *
 * The WebView's own D-pad focus only lands on natively focusable elements, but most of the
 * app's controls are `<div @click>` (settings toggles, option lists, cards, menus...), so a
 * remote could not reach them. This plugin:
 *  - records every element that gets a click listener, so those count as targets too
 *  - moves focus between targets by screen position on arrow keys, scrolling as needed
 *  - clicks the focused target on Enter / OK
 *  - only considers targets that are actually on top (so an open modal or drawer traps focus)
 *  - shows a focus ring only while the D-pad is in use (touch hides it again)
 */

const clickables = new WeakSet()
const ADDED_ATTR = 'data-dpad-tabindex'
const MODE_CLASS = 'dpad-nav'
const NATIVE_SELECTOR = 'a[href], button, input:not([type="hidden"]), select, textarea, [tabindex], [contenteditable="true"]'
const DIRECTIONS = { ArrowUp: 'up', ArrowDown: 'down', ArrowLeft: 'left', ArrowRight: 'right' }

// Must run before Vue mounts so every @click registration is seen.
const originalAddEventListener = EventTarget.prototype.addEventListener
EventTarget.prototype.addEventListener = function (type, listener, options) {
  // A bare call (`const add = addEventListener; add(...)`) has no `this`; the native method then targets window
  const target = this == null ? window : this
  if (type === 'click' && target instanceof Element && target !== document.body && target !== document.documentElement) {
    clickables.add(target)
  }
  return originalAddEventListener.call(target, type, listener, options)
}

let focusHistory = []

function isNative(el) {
  if (el.hasAttribute(ADDED_ATTR)) return false
  return el.matches(NATIVE_SELECTOR)
}

function isTextEditable(el) {
  if (!el || el.readOnly || el.disabled) return false
  if (el.isContentEditable) return true
  if (el.tagName === 'TEXTAREA') return true
  if (el.tagName !== 'INPUT') return false
  return !['button', 'checkbox', 'radio', 'range', 'submit', 'reset', 'file', 'color', 'image'].includes((el.type || '').toLowerCase())
}

function viewportRect() {
  return { left: 0, top: 0, right: window.innerWidth, bottom: window.innerHeight }
}

function intersect(a, b) {
  const left = Math.max(a.left, b.left)
  const top = Math.max(a.top, b.top)
  const right = Math.min(a.right, b.right)
  const bottom = Math.min(a.bottom, b.bottom)
  if (right - left < 1 || bottom - top < 1) return null
  return { left, top, right, bottom }
}

function isScrollable(el, axis) {
  const style = getComputedStyle(el)
  const overflow = axis === 'y' ? style.overflowY : style.overflowX
  if (overflow !== 'auto' && overflow !== 'scroll') return false
  return axis === 'y' ? el.scrollHeight > el.clientHeight + 1 : el.scrollWidth > el.clientWidth + 1
}

// Lookups are cached for one keypress: hundreds of bookshelf cards share a few scroll containers.
let scrollableCache = null

function scrollParent(el) {
  for (let p = el.parentElement; p && p !== document.body; p = p.parentElement) {
    let scrollable = scrollableCache && scrollableCache.get(p)
    if (scrollable === undefined) {
      scrollable = isScrollable(p, 'y') || isScrollable(p, 'x')
      if (scrollableCache) scrollableCache.set(p, scrollable)
    }
    if (scrollable) return p
  }
  return null
}

/** True when the element (or a scroll container that can bring it into view) is on top at its visible centre. */
function isOnTop(el, rect) {
  const visible = intersect(rect, viewportRect())
  if (visible) {
    const hit = document.elementFromPoint((visible.left + visible.right) / 2, (visible.top + visible.bottom) / 2)
    if (hit && (hit === el || el.contains(hit))) return true
  }
  // Off screen or partly covered: fine if its scroll container is reachable (not under a modal).
  const scroller = scrollParent(el)
  if (!scroller) return false
  const scrollerVisible = intersect(scroller.getBoundingClientRect(), viewportRect())
  if (!scrollerVisible) return false
  const hit = document.elementFromPoint((scrollerVisible.left + scrollerVisible.right) / 2, (scrollerVisible.top + scrollerVisible.bottom) / 2)
  return !!hit && scroller.contains(hit)
}

function isUsable(el) {
  if (!el.isConnected || el.disabled) return false
  if (el.getAttribute('tabindex') === '-1' && !el.hasAttribute(ADDED_ATTR)) return false
  if (el.getAttribute('aria-hidden') === 'true') return false
  const rect = el.getBoundingClientRect()
  if (rect.width < 1 || rect.height < 1) return false
  const style = getComputedStyle(el)
  if (style.visibility === 'hidden' || style.pointerEvents === 'none') return false
  return isOnTop(el, rect)
}

function getCandidates() {
  scrollableCache = new Map()
  try {
    return collectCandidates()
  } finally {
    scrollableCache = null
  }
}

function collectCandidates() {
  const elements = new Set(document.querySelectorAll(NATIVE_SELECTOR))
  document.querySelectorAll('body *').forEach((el) => {
    if (clickables.has(el)) elements.add(el)
  })

  const usable = [...elements].filter(isUsable)

  // A click-only wrapper around other targets (a row, a panel, a modal backdrop) is skipped in favour
  // of what it contains, and click-only elements covering most of the screen are backdrops.
  const hasTargetInside = new Set()
  usable.forEach((el) => {
    for (let p = el.parentElement; p; p = p.parentElement) hasTargetInside.add(p)
  })
  const screenArea = window.innerWidth * window.innerHeight
  return usable.filter((el) => {
    if (isNative(el)) return true
    if (hasTargetInside.has(el)) return false
    const rect = el.getBoundingClientRect()
    return rect.width * rect.height < screenArea * 0.6
  })
}

function score(from, to, direction) {
  const fx = (from.left + from.right) / 2
  const fy = (from.top + from.bottom) / 2
  const tx = (to.left + to.right) / 2
  const ty = (to.top + to.bottom) / 2
  let primary, orthogonal, centreOffset
  if (direction === 'down' || direction === 'up') {
    if (direction === 'down' && !(ty > fy + 1 && to.top >= from.top)) return null
    if (direction === 'up' && !(ty < fy - 1 && to.bottom <= from.bottom)) return null
    primary = direction === 'down' ? Math.max(0, to.top - from.bottom) : Math.max(0, from.top - to.bottom)
    orthogonal = Math.max(0, to.left - from.right, from.left - to.right)
    centreOffset = Math.abs(tx - fx)
  } else {
    if (direction === 'right' && !(tx > fx + 1 && to.left >= from.left)) return null
    if (direction === 'left' && !(tx < fx - 1 && to.right <= from.right)) return null
    primary = direction === 'right' ? Math.max(0, to.left - from.right) : Math.max(0, from.left - to.right)
    orthogonal = Math.max(0, to.top - from.bottom, from.top - to.bottom)
    centreOffset = Math.abs(ty - fy)
  }
  return { primary, orthogonal, sideways: orthogonal + centreOffset * 0.1 }
}

/** Nearest row (or column) in that direction first, then the target best lined up with the current one. */
function findNext(current, direction, candidates) {
  const from = current.getBoundingClientRect()
  let scored = []
  candidates.forEach((el) => {
    if (el === current || el.contains(current) || current.contains(el)) return
    const s = score(from, el.getBoundingClientRect(), direction)
    if (s) scored.push({ el, ...s })
  })
  if (!scored.length) return null
  // Left/right stays in the same row when it can (e.g. app bar icons, not the tab bar under them).
  if (direction === 'left' || direction === 'right') {
    const sameRow = scored.filter((s) => s.orthogonal === 0)
    if (sameRow.length) scored = sameRow
  } else {
    // Up/down goes to something fully below/above before something beside it (a tall cover next to a column).
    const clear = scored.filter((s) => (direction === 'down' ? s.el.getBoundingClientRect().top >= from.bottom - 4 : s.el.getBoundingClientRect().bottom <= from.top + 4))
    if (clear.length) scored = clear
  }
  const nearest = Math.min(...scored.map((s) => s.primary))
  const size = direction === 'up' || direction === 'down' ? from.height : from.width
  const tolerance = Math.max(8, Math.min(size, 48) / 2)
  return scored.filter((s) => s.primary <= nearest + tolerance).sort((a, b) => a.sideways - b.sideways)[0].el
}

export function isDpadMode() {
  return document.documentElement.classList.contains(MODE_CLASS)
}

/** Move D-pad focus to an element (used when a screen opens on its own, e.g. the full-screen player). */
export function focusForDpad(el) {
  if (el && isDpadMode()) focusElement(el)
}

function focusElement(el) {
  if (el.tabIndex < 0 && !el.hasAttribute('tabindex')) {
    el.setAttribute('tabindex', '-1')
    el.setAttribute(ADDED_ATTR, '')
  }
  el.focus({ preventScroll: true })
  el.scrollIntoView({ block: 'nearest', inline: 'nearest' })
}

function forgetTabindex(event) {
  const el = event.target
  if (el instanceof Element && el.hasAttribute(ADDED_ATTR)) {
    el.removeAttribute('tabindex')
    el.removeAttribute(ADDED_ATTR)
  }
}

function rememberFocus(event) {
  const el = event.target
  if (!(el instanceof Element)) return
  focusHistory = [el, ...focusHistory.filter((h) => h !== el && h.isConnected)].slice(0, 20)
}

/** Where to start when nothing usable has focus: the last focused element that is usable again (e.g. after a modal closes), else the top-left target on screen. */
function pickStart(candidates) {
  const set = new Set(candidates)
  const previous = focusHistory.find((el) => set.has(el))
  if (previous) return previous
  const onScreen = candidates.filter((el) => intersect(el.getBoundingClientRect(), viewportRect()))
  const pool = onScreen.length ? onScreen : candidates
  return pool.sort((a, b) => {
    const ra = a.getBoundingClientRect()
    const rb = b.getBoundingClientRect()
    return ra.top - rb.top || ra.left - rb.left
  })[0]
}

function scrollToward(current, direction) {
  const axis = direction === 'up' || direction === 'down' ? 'y' : 'x'
  const sign = direction === 'down' || direction === 'right' ? 1 : -1
  let el = current && current !== document.body ? current.parentElement : document.querySelector('#content')
  for (; el && el !== document.body; el = el.parentElement) {
    if (!isScrollable(el, axis)) continue
    const atEnd = axis === 'y' ? (sign > 0 ? el.scrollTop + el.clientHeight >= el.scrollHeight - 1 : el.scrollTop <= 0) : sign > 0 ? el.scrollLeft + el.clientWidth >= el.scrollWidth - 1 : el.scrollLeft <= 0
    if (atEnd) continue
    const amount = (axis === 'y' ? el.clientHeight : el.clientWidth) * 0.8 * sign
    el.scrollBy(axis === 'y' ? { top: amount } : { left: amount })
    return true
  }
  return false
}

function move(direction) {
  let candidates = getCandidates()
  const active = document.activeElement
  if (!active || active === document.body || !candidates.includes(active)) {
    const start = pickStart(candidates)
    if (start) focusElement(start)
    return
  }
  const next = findNext(active, direction, candidates)
  if (next) {
    focusElement(next)
    return
  }
  // Nothing that way yet: scroll, then retry once lazily rendered content (bookshelf rows) has mounted.
  if (scrollToward(active, direction)) {
    setTimeout(() => {
      if (document.activeElement !== active) return
      candidates = getCandidates()
      const later = findNext(active, direction, candidates)
      if (later && intersect(later.getBoundingClientRect(), viewportRect())) focusElement(later)
    }, 150)
  }
}

/** Let the caret move inside text fields; leave the field only from its edge. */
function textFieldWantsKey(el, direction) {
  if (!isTextEditable(el)) return false
  if (el.isContentEditable) return true
  const multiline = el.tagName === 'TEXTAREA'
  if (!multiline && (direction === 'up' || direction === 'down')) return false
  let start, end
  try {
    start = el.selectionStart
    end = el.selectionEnd
  } catch (e) {
    return false
  }
  if (start === null || start === undefined) return direction === 'left' || direction === 'right'
  const length = (el.value || '').length
  if (direction === 'left' || direction === 'up') return !(start === 0 && end === 0)
  return !(start === length && end === length)
}

function onKeydown(event) {
  if (event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey) return
  const active = document.activeElement
  const direction = DIRECTIONS[event.key]

  if (direction) {
    if (textFieldWantsKey(active, direction)) return
    if (active && active.tagName === 'INPUT' && active.type === 'range' && (direction === 'left' || direction === 'right')) return
    if (active && active.tagName === 'SELECT') return
    document.documentElement.classList.add(MODE_CLASS)
    event.preventDefault()
    move(direction)
    return
  }

  if (event.key === 'Enter' || event.keyCode === 13 || event.keyCode === 23) {
    if (!active || active === document.body) return
    if (event.repeat) {
      event.preventDefault()
      return
    }
    if (isTextEditable(active) || active.tagName === 'SELECT') return
    event.preventDefault()
    active.click()
  }
}

export default () => {
  window.addEventListener('keydown', onKeydown, true)
  document.addEventListener('focusin', rememberFocus, true)
  document.addEventListener('focusout', forgetTabindex, true)
  const leaveDpadMode = () => document.documentElement.classList.remove(MODE_CLASS)
  window.addEventListener('pointerdown', leaveDpadMode, true)
  window.addEventListener('touchstart', leaveDpadMode, { capture: true, passive: true })
}
