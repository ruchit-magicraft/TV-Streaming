// Spatial (D-pad) navigation injected into the page for "Focus" mode.
// Exposes window.__tvnav with move(dir), activate(), media(action).
(function () {
  if (window.__tvnav) return;

  var SELECTOR = [
    'a[href]', 'button', 'input:not([type=hidden])', 'select', 'textarea',
    '[tabindex]:not([tabindex="-1"])', '[role=button]', '[role=link]',
    '[role=menuitem]', '[role=tab]', '[onclick]', 'summary', 'video', 'label[for]', 'iframe'
  ].join(',');

  var style = document.createElement('style');
  style.textContent =
    '.__tvnav-focus{outline:4px solid #E50914 !important;outline-offset:2px !important;' +
    'box-shadow:0 0 0 8px rgba(229,9,20,.35) !important;border-radius:4px;}';
  (document.head || document.documentElement).appendChild(style);

  var current = null;

  function visible(el) {
    var r = el.getBoundingClientRect();
    if (r.width < 4 || r.height < 4) return false;
    // Only real embedded content (players), not tiny tracking/ad frames.
    if (el.tagName === 'IFRAME' && (r.width < 160 || r.height < 90)) return false;
    var cs = getComputedStyle(el);
    if (cs.visibility === 'hidden' || cs.display === 'none' || parseFloat(cs.opacity) === 0) return false;
    if (el.disabled) return false;
    return true;
  }

  // Cards/tiles that are clickable via JS listeners (no <a>/<button>) usually
  // have cursor:pointer. Include the outermost such element.
  var POINTER_SCAN = 'div,li,span,img,article,section,figure,picture,svg,p,h1,h2,h3,h4';

  function pointerElements(seen) {
    var out = [];
    var list = document.querySelectorAll(POINTER_SCAN);
    if (list.length > 4000) return out; // keep key presses fast on huge pages
    for (var i = 0; i < list.length; i++) {
      var el = list[i];
      if (getComputedStyle(el).cursor !== 'pointer') continue;
      var p = el.parentElement;
      if (p && getComputedStyle(p).cursor === 'pointer') continue; // only the outermost
      if (el.closest(SELECTOR) || seen.has(el)) continue;           // already covered by a link/button
      out.push(el);
    }
    return out;
  }

  function candidates() {
    var list = document.querySelectorAll(SELECTOR);
    var out = [];
    var seen = new Set();
    for (var i = 0; i < list.length; i++) if (visible(list[i])) { out.push(list[i]); seen.add(list[i]); }
    var extra = pointerElements(seen);
    for (var j = 0; j < extra.length; j++) if (visible(extra[j])) out.push(extra[j]);
    return out;
  }

  function center(r) { return { x: r.left + r.width / 2, y: r.top + r.height / 2 }; }

  function setFocus(el) {
    if (current) current.classList.remove('__tvnav-focus');
    // Blurring an iframe makes some pages jump to the top, so leave player focus alone.
    if (current && !el && current.tagName !== 'IFRAME') { try { current.blur(); } catch (e) {} }
    current = el;
    if (!el) return;
    el.classList.add('__tvnav-focus');
    try { el.focus({ preventScroll: true }); } catch (e) {}
    el.scrollIntoView({ block: 'center', inline: 'center', behavior: 'smooth' });
  }

  function inViewport(r) {
    return r.bottom > 0 && r.right > 0 && r.top < innerHeight && r.left < innerWidth;
  }

  function move(dir) {
    var els = candidates();
    if (!els.length) { scroll(dir); return 'scroll'; }

    if (!current || !document.contains(current) || !visible(current)) {
      // Start from the first element in the viewport.
      for (var i = 0; i < els.length; i++) {
        if (inViewport(els[i].getBoundingClientRect())) { setFocus(els[i]); return 'focus'; }
      }
      setFocus(els[0]);
      return 'focus';
    }

    var from = current.getBoundingClientRect();
    var c = center(from);
    var best = null, bestScore = Infinity;

    for (var j = 0; j < els.length; j++) {
      var el = els[j];
      if (el === current || current.contains(el) || el.contains(current)) continue;
      var r = el.getBoundingClientRect();
      // Edge-to-edge distances, so large items (players, banners) next to small ones are not skipped.
      var gapX = Math.max(0, r.left - from.right, from.left - r.right);
      var gapY = Math.max(0, r.top - from.bottom, from.top - r.bottom);
      var primary, ortho;
      switch (dir) {
        case 'left':  if (r.right > from.left + 1) continue;  primary = from.left - r.right; ortho = gapY; break;
        case 'right': if (r.left < from.right - 1) continue;  primary = r.left - from.right; ortho = gapY; break;
        case 'up':    if (r.bottom > from.top + 1) continue;  primary = from.top - r.bottom; ortho = gapX; break;
        case 'down':  if (r.top < from.bottom - 1) continue;  primary = r.top - from.bottom; ortho = gapX; break;
      }
      var t = center(r);
      var centerDist = Math.abs(t.x - c.x) + Math.abs(t.y - c.y);
      var score = Math.max(0, primary) + ortho * 2.5 + centerDist * 0.05;
      if (score < bestScore) { bestScore = score; best = el; }
    }

    // Prefer scrolling the page if the best target is far off-screen.
    if (!best) { scroll(dir); return 'scroll'; }
    var br = best.getBoundingClientRect();
    if ((dir === 'down' && br.top > innerHeight * 1.6) || (dir === 'up' && br.bottom < -innerHeight * 0.6)) {
      scroll(dir); return 'scroll';
    }
    setFocus(best);
    return 'focus';
  }

  function scroll(dir) {
    var dy = innerHeight * 0.6, dx = innerWidth * 0.6;
    var map = { up: [0, -dy], down: [0, dy], left: [-dx, 0], right: [dx, 0] };
    window.scrollBy({ left: map[dir][0], top: map[dir][1], behavior: 'smooth' });
  }

  // Centre of an element as fractions of the visible viewport.
  function viewportPoint(el, type) {
    var r = el.getBoundingClientRect();
    var vv = window.visualViewport || { offsetLeft: 0, offsetTop: 0, width: innerWidth, height: innerHeight };
    return {
      type: type,
      x: (r.left + r.width / 2 - vv.offsetLeft) / vv.width,
      y: (r.top + r.height / 2 - vv.offsetTop) / vv.height
    };
  }

  // Returns JSON. For text inputs we return native-tap coordinates so the
  // shell can send a real touch (which reliably opens the on-screen keyboard).
  function activate() {
    if (!current || !document.contains(current)) return JSON.stringify({ type: 'none' });
    var tag = current.tagName;
    if (tag === 'IFRAME') return JSON.stringify(viewportPoint(current, 'player'));
    var isText = (tag === 'INPUT' && !/^(button|submit|reset|checkbox|radio|image|range|color|file)$/i.test(current.type)) ||
      tag === 'TEXTAREA' || tag === 'SELECT' || current.isContentEditable;
    if (isText) return JSON.stringify(viewportPoint(current, 'tap'));
    if (tag === 'VIDEO') { current.paused ? current.play() : current.pause(); return JSON.stringify({ type: 'done' }); }
    current.click();
    return JSON.stringify({ type: 'done' });
  }

  // Controls the most relevant <video> in this document. Returns true if one was found.
  function media(action) {
    var vids = Array.prototype.slice.call(document.querySelectorAll('video'));
    if (!vids.length) return false;
    var v = vids.filter(function (x) { return !x.paused; })[0] ||
      vids.sort(function (a, b) {
        var ra = a.getBoundingClientRect(), rb = b.getBoundingClientRect();
        return rb.width * rb.height - ra.width * ra.height;
      })[0];
    switch (action) {
      case 'toggle': v.paused ? v.play() : v.pause(); break;
      case 'play': v.play(); break;
      case 'pause': v.pause(); break;
      case 'ff': v.currentTime = Math.min(v.duration || Infinity, v.currentTime + 10); break;
      case 'rw': v.currentTime = Math.max(0, v.currentTime - 10); break;
    }
    return true;
  }

  function clear() { setFocus(null); }

  // Highlight the first visible item without scrolling (called after page load).
  function init() {
    if (current && document.contains(current) && visible(current)) return 'kept';
    var els = candidates();
    for (var i = 0; i < els.length; i++) {
      var r = els[i].getBoundingClientRect();
      if (r.top >= 0 && r.left >= 0 && r.bottom <= innerHeight && r.right <= innerWidth) {
        if (current) current.classList.remove('__tvnav-focus');
        current = els[i];
        current.classList.add('__tvnav-focus');
        try { current.focus({ preventScroll: true }); } catch (e) {}
        return 'focus';
      }
    }
    return 'none';
  }

  window.__tvnav = { move: move, activate: activate, media: media, clear: clear, init: init };
})();
