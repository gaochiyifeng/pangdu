(() => {
  "use strict";
  const duration = 4800, holdMs = 2000, doubleTapMs = 430, drift = 18;

  function mount(el, onEnd, reduce) {
    const listeners = new AbortController(), options = { signal: listeners.signal };
    let active = null, lastTap = null, hold = 0, auto = 0, assetDeadline = 0, closed = false, started = false;
    el.style.setProperty("--film-duration", `${duration}ms`);

    function release() { clearTimeout(hold); hold = 0; active = null; }
    function cleanup() {
      closed = true;
      release();
      clearTimeout(assetDeadline);
      clearTimeout(auto);
      listeners.abort();
    }
    // A finger held through dismissal must not activate whichever control appears underneath.
    function guardRelease(id) {
      const scope = new AbortController(), capture = { capture: true, signal: scope.signal };
      let timer = setTimeout(() => scope.abort(), 15000);
      const end = () => { clearTimeout(timer); scope.abort(); };
      document.addEventListener("pointerdown", end, capture);
      document.addEventListener("pointerup", e => {
        if (e.pointerId === id) {
          e.preventDefault(); e.stopImmediatePropagation();
          clearTimeout(timer); timer = setTimeout(end, 300);
        }
      }, capture);
      document.addEventListener("click", e => { e.preventDefault(); e.stopImmediatePropagation(); end(); }, capture);
      document.addEventListener("pointercancel", end, capture);
    }
    function finish(pointerId) { if (closed) return; if (pointerId != null) guardRelease(pointerId); cleanup(); onEnd(); }

    function start() {
      if (started || closed) return;
      started = true;
      clearTimeout(assetDeadline);
      el.dataset.playing = "true";
      auto = setTimeout(() => finish(active?.id), reduce ? 950 : duration);
    }

    assetDeadline = setTimeout(start, 650);
    Promise.allSettled(Array.from(el.querySelectorAll("img"), im => im.decode?.())).then(start);

    el.addEventListener("pointerdown", e => {
      if (!e.isPrimary || e.button !== 0) { release(); lastTap = null; return; }
      active = { id: e.pointerId, x: e.clientX, y: e.clientY, t: performance.now() };
      try { el.setPointerCapture(e.pointerId); } catch {}
      hold = setTimeout(() => finish(e.pointerId), holdMs);
    }, options);
    el.addEventListener("pointermove", e => {
      if (active?.id === e.pointerId && Math.hypot(e.clientX - active.x, e.clientY - active.y) > drift) {
        release(); lastTap = null;
      }
    }, options);
    el.addEventListener("pointerup", e => {
      if (active?.id !== e.pointerId) return;
      const t = performance.now(), short = t - active.t <= 360;
      release();
      if (!short) { lastTap = null; return; }
      if (lastTap && t - lastTap.t <= doubleTapMs && Math.hypot(e.clientX - lastTap.x, e.clientY - lastTap.y) <= 36) {
        finish(e.pointerId); return;
      }
      lastTap = { x: e.clientX, y: e.clientY, t };
    }, options);
    for (const key of ["pointercancel", "lostpointercapture"]) {
      el.addEventListener(key, e => { if (active?.id === e.pointerId) { release(); lastTap = null; } }, options);
    }
    el.addEventListener("contextmenu", e => e.preventDefault(), options);
    el.addEventListener("dragstart", e => e.preventDefault(), options);
    el.addEventListener("keydown", e => {
      if (["Enter", " ", "Escape"].includes(e.key)) {
        e.preventDefault(); e.stopPropagation(); finish();
      } else if (e.key === "Tab") {
        e.preventDefault();
      }
    }, options);
    return cleanup;
  }
  window.pdIntroPlayer = { mount };
})();
