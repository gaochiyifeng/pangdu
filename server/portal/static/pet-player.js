(() => {
  "use strict";
  if (customElements.get("pangdu-pet")) return;
  const tile = 248;
  const root = new URL("assets/", document.currentScript.src);
  const preference = matchMedia("(prefers-reduced-motion: reduce)");
  const cache = new Map();
  const sequence = ["walk", "sniff", "jump", "rest"];
  const clamp = (n, min = 0, max = 1) => Math.max(min, Math.min(max, n));
  const ease = t => t * t * (3 - 2 * t);

  function art(name) {
    if (!cache.has(name)) {
      const image = new Image();
      image.src = new URL(`pangdu-${name}.webp?v=motion2`, root).href;
      cache.set(name, image);
    }
    return cache.get(name);
  }

  function setting(el, attr, fallback, min, max) {
    if (!el.hasAttribute(attr)) return fallback;
    const value = Number(el.getAttribute(attr));
    return Number.isFinite(value) ? clamp(value, min, max) : fallback;
  }

  function clip(sheet, row, ms, from = 0, to = 1) {
    return {sheet, row, ms, from, to};
  }
  const blink = () => [
    clip("blink", 0, 145), clip("blink", 0, 55, 1, 1), clip("blink", 0, 185, 1, 0)
  ];
  function planFor(name, el) {
    if (name === "turn") return [clip("turn", 0, 410), clip("turn", 1, 360), clip("turn", 2, 410)];
    if (name === "idle") return [
      clip("blink", 0, 780, 0, 0), ...blink(), clip("blink", 0, 1580, 0, 0)
    ];
    if (name === "walk") {
      const strides = Math.round(setting(el, "duration", 5, 2, 30) / 1.65);
      const stride = [clip(name, 0, 245), clip(name, 1, 245), clip(name, 2, 235), clip(name, 3, 255)];
      return Array.from({length:Math.max(2, strides)}, () => stride).flat();
    }
    if (name === "sniff") return [
      clip(name, 0, 325), clip(name, 1, 375), clip(name, 2, 440), clip(name, 2, 180, 1, 1),
      clip(name, 2, 200, 1, .57), clip(name, 2, 205, .57, 1), clip(name, 2, 395, 1, 0),
      clip(name, 1, 395, 1, 0), clip(name, 3, 385), clip(name, 4, 380), ...blink()
    ];
    if (name === "jump") return [
      clip(name, 0, 360), clip(name, 0, 85, 1, 1),
      clip(name, 1, 280), clip(name, 2, 290), clip(name, 3, 340), clip(name, 4, 365)
    ];
    const nap = setting(el, "interval", 4, 1, 60) * 650;
    return [
      clip(name, 0, 490), clip(name, 1, 510), clip(name, 2, 565), clip(name, 2, 275, 1, 1),
      clip(name, 3, 360), clip(name, 3, Math.max(nap, 650), 1, 1), clip(name, 3, 335, 1, 0),
      clip(name, 2, 530, 1, 0), clip(name, 1, 530, 1, 0), clip(name, 0, 490, 1, 0)
    ];
  }

  class PangduPet extends HTMLElement {
    static observedAttributes = ["paused", "pose", "speed", "range", "duration", "interval"];
    constructor() {
      super();
      const shadow = this.attachShadow({mode:"open"});
      shadow.innerHTML = `<link rel="stylesheet" href="pet-display.css"><img alt=""><canvas aria-hidden="true"></canvas>`;
      this.poster = shadow.querySelector("img");
      this.poster.src = art("pup").src;
      this.canvas = shadow.querySelector("canvas");
      this.ctx = this.canvas.getContext("2d");
      this.sprite = document.createElement("canvas");
      this.sprite.width = this.sprite.height = tile;
      this.mix = this.sprite.getContext("2d");
      this.position = 0;
      this.direction = -1;
      this.order = 0;
      this.tick = this.tick.bind(this);
      this.refresh = this.refresh.bind(this);
      this.resize = this.resize.bind(this);
    }
    connectedCallback() {
      this.intersection = new IntersectionObserver(([entry]) => {
        this.visible = entry.isIntersecting;
        this.refresh();
      });
      this.intersection.observe(this);
      this.sizes = new ResizeObserver(this.resize);
      this.sizes.observe(this);
      document.addEventListener("visibilitychange", this.refresh);
      preference.addEventListener("change", this.refresh);
      if (!this.plan) this.chooseNext();
      this.resize();
    }
    disconnectedCallback() {
      this.intersection.disconnect();
      this.sizes.disconnect();
      document.removeEventListener("visibilitychange", this.refresh);
      preference.removeEventListener("change", this.refresh);
      this.stop();
    }
    attributeChangedCallback(name, before, after) {
      if (before === after || !this.plan) return;
      if (name === "pose") this.requestExit();
      if (name === "paused") this.refresh();
      // Pace and travel range apply on subsequent frames. Duration changes
      // apply to the next action so a preferences refresh cannot rewind a clip.
    }
    pose() {
      const value = this.getAttribute("pose");
      return sequence.includes(value) || value === "idle" ? value : null;
    }
    playOnce(name) {
      if (name !== "jump" || this.once || this.hasAttribute("paused") || preference.matches) return;
      if (this.dataset.motion === "jump") return;
      this.once = name;
      this.requestExit();
    }
    requestExit() {
      // Only leave at a matching standing pose. A tap during a nap can wake
      // the dog promptly, while a tap in midair must let it land.
      this.exiting = true;
    }
    begin(name) {
      this.dataset.motion = name;
      this.plan = planFor(name, this);
      this.length = this.plan.reduce((sum, step) => sum + step.ms, 0);
      this.index = this.timeInStep = this.elapsed = 0;
      this.exiting = false;
      this.origin = this.position;
      this.destination = this.position;
      if (name === "walk") this.destination = this.direction * .85;
      if (name === "jump") this.destination = clamp(this.position + this.direction * .2, -.85, .85);
    }
    chooseNext() {
      if (this.dataset.motion === "turn") this.direction *= -1;
      const next = this.once || this.pose() || sequence[this.order];
      const movingOut = this.position * this.direction > .62;
      if (next === "walk" && movingOut) { this.begin("turn"); return; }
      if (!this.pose() && next === sequence[this.order]) this.order = (this.order + 1) % sequence.length;
      this.once = null;
      this.begin(next);
    }
    nextStep() {
      const step = this.plan[this.index];
      const neutral = this.dataset.motion === "walk" && step.row === 3 ||
        step.sheet === "blink" && step.to === 0;
      if (++this.index === this.plan.length || (this.exiting && neutral)) {
        this.chooseNext();
      } else {
        this.timeInStep = 0;
      }
    }
    stop() {
      cancelAnimationFrame(this.raf);
      this.raf = 0;
      this.lastTime = undefined;
    }
    refresh() {
      this.stop();
      if (!this.plan || !this.isConnected || !this.ctx || !this.mix) return;
      if (this.hasAttribute("paused") || preference.matches || document.hidden || !this.visible) return;
      this.raf = requestAnimationFrame(this.tick);
    }
    tick(time) {
      const dt = this.lastTime === undefined ? 0 : clamp(time - this.lastTime, 0, 40);
      this.lastTime = time;
      if (!this.preloaded) {
        this.preloaded = true;
        for (const name of ["walk", "sniff", "blink", "jump", "rest", "turn"]) art(name);
      }
      const step = this.plan[this.index], image = art(step.sheet);
      if (image.complete && !image.naturalWidth) { this.stop(); return; }
      if (image.complete) {
        let amount = dt * setting(this, "speed", 1, .5, 2);
        if (this.exiting && step.from === step.to) {
          // A hold has one picture. End it early without changing a visible frame.
          const skipped = step.ms - this.timeInStep;
          this.timeInStep = step.ms;
          this.elapsed += skipped;
        }
        while (amount > 0) {
          const current = this.plan[this.index];
          const available = Math.min(amount, current.ms - this.timeInStep);
          this.timeInStep += available;
          this.elapsed += available;
          amount -= available;
          if (this.timeInStep < current.ms) break;
          this.updatePosition();
          this.nextStep();
          if (!art(this.plan[this.index].sheet).complete) break;
        }
        this.draw();
      }
      this.raf = requestAnimationFrame(this.tick);
    }
    resize() {
      const w = this.clientWidth, h = this.clientHeight;
      if (!w || !h) return;
      const size = Math.min(w * .85, h * .91);
      this.poster.style.width = this.poster.style.height = `${size}px`;
      const density = Math.min(2, devicePixelRatio || 1);
      const width = Math.round(w * density), height = Math.round(h * density);
      if (this.canvas.width !== width || this.canvas.height !== height) {
        this.canvas.width = width;
        this.canvas.height = height;
      }
      if (this.plan) {
        const frame = art(this.plan[this.index].sheet);
        if (!frame.complete && this.waitingFor !== frame) {
          this.waitingFor = frame;
          frame.addEventListener("load", () => {
            if (this.waitingFor === frame) this.waitingFor = null;
            if (this.isConnected && this.plan) this.draw();
          }, {once:true});
        }
        this.draw();
      }
    }
    updatePosition() {
      const jump = this.dataset.motion === "jump";
      const progress = jump ? clamp((this.elapsed - 445) / 910) : clamp(this.elapsed / this.length);
      this.position = this.origin + (this.destination - this.origin) * ease(progress);
      return jump ? 4 * progress * (1 - progress) : 0;
    }
    draw() {
      const step = this.plan[this.index], image = art(step.sheet);
      const {width, height} = this.canvas;
      if (!this.ctx || !this.mix || !image.complete || !image.naturalWidth || !width || !height) return;
      const count = Math.round(image.naturalWidth / tile);
      const t = this.timeInStep / step.ms;
      const column = clamp(step.from + (step.to - step.from) * t) * (count - 1);
      const left = Math.floor(column), fraction = column - left;
      // "lighter" adds two premultiplied pixel samples. Stacking translucent
      // frames with source-over makes solid fur pulse transparent at half phase.
      const mix = this.mix;
      mix.clearRect(0, 0, tile, tile);
      mix.globalCompositeOperation = "source-over";
      mix.globalAlpha = 1 - fraction;
      mix.drawImage(image, left * tile, step.row * tile, tile, tile, 0, 0, tile, tile);
      if (fraction > 0) {
        mix.globalCompositeOperation = "lighter";
        mix.globalAlpha = fraction;
        mix.drawImage(image, (left + 1) * tile, step.row * tile, tile, tile, 0, 0, tile, tile);
      }
      mix.globalAlpha = 1;
      const lift = this.updatePosition();
      const size = Math.min(width * .85, height * .91);
      const room = (width - size) * .47 * setting(this, "range", .85, 0, 1);
      const breathing = this.dataset.motion === "rest" ?
        1 + .004 * Math.sin(this.elapsed / 440) * Math.sin(Math.PI * this.elapsed / this.length) : 1;
      const ctx = this.ctx;
      ctx.clearRect(0, 0, width, height);
      ctx.save();
      ctx.translate(width / 2 + room * this.position, height * .96 - lift * size * .15);
      ctx.scale(-this.direction, breathing);
      ctx.drawImage(this.sprite, -size / 2, -size, size, size);
      ctx.restore();
      this.poster.hidden = true;
    }
  }
  customElements.define("pangdu-pet", PangduPet);
})();
