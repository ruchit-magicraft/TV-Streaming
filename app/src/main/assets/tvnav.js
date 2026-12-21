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
  var ring = null;

  function getRing() {
    if (ring && document.contains(ring)) return ring;
    ring = document.createElement('div');
    ring.id = '__tvnav-ring';
    ring.style.cssText =
      'position:fixed;pointer-events:none;z-index:2147483647;box-sizing:border-box;' +
      'border:4px solid #E50914;box-shadow:0 0 0 8px rgba(229,9,20,.35);' +
      'border-radius:4px;display:none;';
    (document.documentElement || document.body).appendChild(ring);
    return ring;
  }

  function isPlayerElement(el) {
    if (!el) return false;
    if (el.tagName === 'VIDEO' || el.tagName === 'IFRAME') return true;
    return !!(el.querySelector && el.querySelector('video,iframe'));
  }

  // Fixed overlay ring so players inside overflow:hidden wrappers or at viewport edges still show the red highlight.
  function syncRing() {
    if (!current || !document.contains(current) || !isPlayerElement(current)) {
      if (ring) ring.style.display = 'none';
      return;
    }
    var r = current.getBoundingClientRect();
    if (r.width < 4 || r.height < 4 || r.bottom <= 0 || r.right <= 0 || r.top >= innerHeight || r.left >= innerWidth) {
      if (ring) ring.style.display = 'none';
      return;
    }
    var left = Math.max(0, r.left);
    var top = Math.max(0, r.top);
    var right = Math.min(innerWidth, r.right);
    var bottom = Math.min(innerHeight, r.bottom);
    var el = getRing();
    el.style.left = left + 'px';
    el.style.top = top + 'px';
    el.style.width = Math.max(0, right - left) + 'px';
    el.style.height = Math.max(0, bottom - top) + 'px';
    el.style.display = 'block';
  }

  window.addEventListener('scroll', syncRing, { passive: true, capture: true });
  window.addEventListener('resize', syncRing, { passive: true });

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
    if (!el) { syncRing(); return; }
    el.classList.add('__tvnav-focus');
    try { el.focus({ preventScroll: true }); } catch (e) {}
    el.scrollIntoView({ block: 'center', inline: 'center', behavior: 'smooth' });
    syncRing();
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

  function collectVideos(doc, depth, out) {
    if (!doc || depth > 3) return;
    try {
      var vids = doc.querySelectorAll('video');
      for (var i = 0; i < vids.length; i++) out.push(vids[i]);
      var all = doc.querySelectorAll('*');
      for (var j = 0; j < all.length && j < 1500; j++) {
        if (all[j].shadowRoot) collectVideos(all[j].shadowRoot, depth + 1, out);
      }
      if (doc.querySelectorAll) {
        var frames = doc.querySelectorAll('iframe');
        for (var k = 0; k < frames.length; k++) {
          try {
            if (frames[k].contentDocument) collectVideos(frames[k].contentDocument, depth + 1, out);
          } catch (e) {}
        }
      }
    } catch (e) {}
  }

  function bestVideo() {
    var vids = [];
    collectVideos(document, 0, vids);
    if (!vids.length) return null;
    return vids.filter(function (x) { return !x.paused && !x.ended; })[0] ||
      vids.sort(function (a, b) {
        var ra = a.getBoundingClientRect(), rb = b.getBoundingClientRect();
        return rb.width * rb.height - ra.width * ra.height;
      })[0];
  }

  // Controls the most relevant <video> in this document. Returns true if one was found.
  function media(action) {
    var v = bestVideo();
    if (!v) return false;
    switch (action) {
      case 'toggle': v.paused ? v.play() : v.pause(); break;
      case 'play': v.play(); break;
      case 'pause': v.pause(); break;
      case 'ff': v.currentTime = Math.min(v.duration || Infinity, v.currentTime + 10); break;
      case 'rw': v.currentTime = Math.max(0, v.currentTime - 10); break;
    }
    return true;
  }

  function pauseAll() {
    var vids = [];
    collectVideos(document, 0, vids);
    for (var i = 0; i < vids.length; i++) {
      try { vids[i].pause(); } catch (e) {}
    }
    try {
      var auds = document.querySelectorAll('audio');
      for (var j = 0; j < auds.length; j++) auds[j].pause();
    } catch (e) {}
    return true;
  }

  function mediaTitle() {
    try {
      var ms = navigator.mediaSession && navigator.mediaSession.metadata;
      if (ms && ms.title) {
        var sub = [ms.artist, ms.album].filter(Boolean).join(' · ');
        return { title: ms.title, subtitle: sub };
      }
    } catch (e) {}

    var hs = document.querySelectorAll('h1, h2');
    for (var i = 0; i < hs.length; i++) {
      var h = hs[i];
      var r = h.getBoundingClientRect();
      if (r.width < 20 || r.height < 10 || r.top < 0 || r.top > innerHeight * 0.6) continue;
      var t = (h.innerText || '').trim();
      if (!t || t.length > 100) continue;
      var sub = '';
      var next = h.nextElementSibling;
      if (next) {
        var nt = (next.innerText || '').trim();
        if (nt && nt.length <= 120 && nt !== t) sub = nt.replace(/\s*\n\s*/g, ' · ');
      }
      return { title: t, subtitle: sub };
    }

    var dt = (document.title || '').trim();
    if (dt) {
      dt = dt.split(/\s+[|\-–—]\s+/)[0].trim();
      return { title: dt, subtitle: '' };
    }
    return { title: '', subtitle: '' };
  }

  function isTextEl(el) {
    if (!el) return false;
    var tag = el.tagName;
    return (tag === 'INPUT' && !/^(button|submit|reset|checkbox|radio|image|range|color|file)$/i.test(el.type)) ||
      tag === 'TEXTAREA' || !!el.isContentEditable;
  }

  function setText(text) {
    var el = isTextEl(document.activeElement) ? document.activeElement : (isTextEl(current) ? current : null);
    if (!el) return false;
    try { el.focus(); } catch (e) {}
    if (el.isContentEditable) {
      el.textContent = text;
    } else {
      var proto = el.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
      var desc = Object.getOwnPropertyDescriptor(proto, 'value');
      if (desc && desc.set) desc.set.call(el, text);
      else el.value = text;
    }
    el.dispatchEvent(new Event('input', { bubbles: true }));
    el.dispatchEvent(new Event('change', { bubbles: true }));
    return true;
  }

  function videoState() {
    var mt = mediaTitle();
    var inputFocused = isTextEl(document.activeElement);
    var v = bestVideo();
    if (!v) return JSON.stringify({ hasVideo: false, title: mt.title, subtitle: mt.subtitle, inputFocused: inputFocused });
    var d = isFinite(v.duration) ? v.duration : 0;
    var t = isFinite(v.currentTime) ? v.currentTime : 0;
    return JSON.stringify({
      hasVideo: true,
      playing: !v.paused && !v.ended && v.readyState > 0,
      paused: v.paused,
      currentTime: t,
      duration: d,
      fullscreen: !!document.fullscreenElement,
      src: v.currentSrc || '',
      title: mt.title,
      subtitle: mt.subtitle,
      inputFocused: inputFocused
    });
  }

  function seekTo(sec) {
    var v = bestVideo();
    if (!v) return false;
    var d = isFinite(v.duration) ? v.duration : Infinity;
    v.currentTime = Math.max(0, Math.min(d, sec));
    return true;
  }

  function toggleFullscreen() {
    if (document.fullscreenElement) {
      if (document.exitFullscreen) document.exitFullscreen();
      return true;
    }
    var v = bestVideo();
    if (!v) return false;
    if (v.requestFullscreen) {
      Promise.resolve(v.requestFullscreen()).catch(function () {});
      return true;
    }
    return false;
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
        syncRing();
        return 'focus';
      }
    }
    return 'none';
  }

  window.__tvnav = {
    move: move, activate: activate, setText: setText, media: media, pauseAll: pauseAll,
    videoState: videoState, seekTo: seekTo, toggleFullscreen: toggleFullscreen,
    clear: clear, init: init
  };
})();
