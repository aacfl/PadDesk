(function () {
  "use strict";

  const $ = (id) => document.getElementById(id);
  const config = window.__PADDESK_CONFIG__ || {};
  const token = config.token || "";
  const modulesEl = $("modules");
  const emptyEl = $("empty");
  const moduleView = $("module-view");
  const moduleFrame = $("module-frame");
  const moduleTitle = $("module-title");
  const widgetsSection = $("widgets-section");
  const widgetsEl = $("widgets");
  const widgetCountEl = $("widget-count");
  const modulesNav = $("modules-nav");
  const modulesPrev = $("modules-prev");
  const modulesNext = $("modules-next");
  const GRID_COLS = 16;
  const GRID_ROWS = 8;
  const BUILTIN_WIDGETS = [{ w: 4, h: 2, r: 0, c: 0 }];
  const RESERVED_CELLS = [{ r: 0, c: 15 }];
  const LAYOUT_KEY = "paddesk.widgetLayout.v1";
  const LONG_PRESS_MS = 550;
  const widgetEntries = new Map();
  let editMode = false;
  let dragState = null;
  let longPressTimer = null;
  let longPressStart = null;
  const guidesEl = document.createElement("div");
  guidesEl.className = "widget-guides hidden";
  widgetsEl.appendChild(guidesEl);
  const dragLayerEl = document.createElement("div");
  dragLayerEl.className = "widget-drag-layer hidden";
  widgetsEl.appendChild(dragLayerEl);
  let dropTargetEl = null;
  const toastEl = $("toast");
  let toastTimer = null;
  let currentModule = null;
  let expectedModuleOrigin = "";
  let permResolver = null;
  let pluginResolver = null;
  let linkResolver = null;
  let linkQueue = Promise.resolve();
  let linkGrants = [];
  let pluginPrompted = {};
  let pluginsData = { plugins: [], capabilities: [] };
  let lastModulesJson = "";
  let networkData = null;
  let lastNetworkViewJson = "";
  let netPromptedPairs = {};
  let netPairModalPairId = null;
  let netPinPairId = null;
  let moduleList = [];
  let displaySettings = null;
  let aodActive = false;
  let aodEntering = false;
  let lastIdlePoll = 0;
  let settingsRenderedKey = "";
  const TIMEOUT_OPTIONS = [
    { label: "15 秒", value: 15000 },
    { label: "30 秒", value: 30000 },
    { label: "1 分钟", value: 60000 },
    { label: "2 分钟", value: 120000 },
    { label: "5 分钟", value: 300000 },
    { label: "10 分钟", value: 600000 },
    { label: "30 分钟", value: 1800000 },
    { label: "永不", value: -1 }
  ];

  function bindRowNav(el, nav, prev, next) {
    const step = () => Math.max(200, Math.round(el.clientWidth * 0.72));
    const update = () => {
      const scrollable = el.scrollWidth > el.clientWidth + 2;
      nav.classList.toggle("hidden", !scrollable);
      if (!scrollable) return;
      prev.disabled = el.scrollLeft <= 1;
      next.disabled = el.scrollLeft + el.clientWidth >= el.scrollWidth - 2;
    };
    prev.addEventListener("click", () => el.scrollBy({ left: -step(), behavior: "smooth" }));
    next.addEventListener("click", () => el.scrollBy({ left: step(), behavior: "smooth" }));
    el.addEventListener("scroll", update, { passive: true });
    window.addEventListener("resize", update);
    return update;
  }

  function enableTouchDrag(el) {
    let startX = 0;
    let startLeft = 0;
    let tracking = false;
    let dragged = false;
    el.addEventListener("touchstart", (e) => {
      if (e.touches.length !== 1) return;
      tracking = true;
      dragged = false;
      startX = e.touches[0].clientX;
      startLeft = el.scrollLeft;
    }, { passive: true });
    el.addEventListener("touchmove", (e) => {
      if (!tracking || e.touches.length !== 1) return;
      const dx = e.touches[0].clientX - startX;
      if (!dragged && Math.abs(dx) > 8) dragged = true;
      if (!dragged) return;
      el.scrollLeft = startLeft - dx;
      if (e.cancelable) e.preventDefault();
    }, { passive: false });
    const finish = () => {
      tracking = false;
      if (dragged) {
        el.dataset.dragged = "1";
        setTimeout(() => { delete el.dataset.dragged; }, 80);
      }
    };
    el.addEventListener("touchend", finish);
    el.addEventListener("touchcancel", finish);
    el.addEventListener("click", (e) => {
      if (el.dataset.dragged) {
        e.preventDefault();
        e.stopPropagation();
      }
    }, true);
  }

  enableTouchDrag(modulesEl);
  const updateModulesNav = bindRowNav(modulesEl, modulesNav, modulesPrev, modulesNext);
  const serviceFrames = new Map();
  const serviceRegistered = new Map();
  const serviceWaiters = new Map();
  const servicePending = new Map();
  let serviceCallSeq = 0;

  function pad(n) { return n < 10 ? "0" + n : "" + n; }

  function tickClock() {
    const now = new Date();
    const time = pad(now.getHours()) + ":" + pad(now.getMinutes());
    const week = ["周日", "周一", "周二", "周三", "周四", "周五", "周六"][now.getDay()];
    const date = now.getFullYear() + "-" + pad(now.getMonth() + 1) + "-" + pad(now.getDate()) + " " + week;
    const timeEl = $("top-time");
    const dateEl = $("top-date");
    if (timeEl.textContent !== time) timeEl.textContent = time;
    if (dateEl.textContent !== date) dateEl.textContent = date;
    if (aodActive) {
      const at = $("aod-time");
      const ad = $("aod-date");
      if (at) at.textContent = time;
      if (ad) ad.textContent = date;
    }
  }

  function toast(text) {
    toastEl.textContent = text;
    toastEl.classList.remove("hidden");
    if (toastTimer) clearTimeout(toastTimer);
    toastTimer = setTimeout(() => toastEl.classList.add("hidden"), 2400);
  }

  async function apiGet(path) {
    const res = await fetch(path, {
      cache: "no-store",
      headers: { "X-PadDesk-Token": token }
    });
    return await res.json();
  }

  async function apiPost(path, body) {
    const res = await fetch(path, {
      method: "POST",
      cache: "no-store",
      headers: {
        "X-PadDesk-Token": token,
        "Content-Type": "application/json"
      },
      body: JSON.stringify(body || {})
    });
    return await res.json();
  }

  function errorMessage(res, fallback) {
    if (res && res.error && res.error.message) return res.error.message;
    return fallback || "未知错误";
  }

  function monogram(item) {
    if (item.icon) return item.icon;
    return (item.name || "M").trim().slice(0, 2).toUpperCase();
  }

  function widgetConfig(item) {
    const ui = item.ui || {};
    const w = ui.widget || {};
    const clampInt = (v, min, max, def) => {
      const n = Number(v);
      return Number.isFinite(n) ? Math.min(max, Math.max(min, Math.round(n))) : def;
    };
    return {
      w: clampInt(w.w, 1, GRID_COLS, 4),
      h: clampInt(w.h, 1, GRID_ROWS, 2),
      expandable: w.expandable !== false,
      refresh: clampInt(w.refresh, 0, 86400, 0)
    };
  }

  function isWidgetModule(item) {
    return !!(item && item.type === "web" && item.installed
      && item.compatible !== false && item.runtimeSupported !== false
      && item.ui && item.ui.defaultMode === "widget");
  }

  function scheduleWidgetRetry(entry) {
    if (entry.retryTimer) return;
    entry.retryTimer = setTimeout(() => {
      entry.retryTimer = null;
      if (widgetEntries.get(entry.item.id) === entry && !entry.frame.getAttribute("src")) {
        loadWidgetUrl(entry, false);
      }
    }, 3000);
  }

  async function loadWidgetUrl(entry, reload) {
    try {
      const res = await apiGet("/api/open?id=" + encodeURIComponent(entry.item.id) + "&mode=widget");
      if (!res || res.ok === false || !res.url) {
        toast("小部件加载失败：" + errorMessage(res));
        scheduleWidgetRetry(entry);
        return;
      }
      entry.origin = res.origin || new URL(res.url).origin;
      serviceRegistered.delete(entry.item.id);
      entry.frame.src = reload ? res.url + "&_r=" + Date.now() : res.url;
    } catch (err) {
      toast("小部件加载失败：" + err.message);
      scheduleWidgetRetry(entry);
    }
  }

  function applyWidgetConfig(entry, item, placement) {
    const cfg = widgetConfig(item);
    if (placement) {
      entry.position = { r: placement.r, c: placement.c };
      entry.wrap.style.gridRow = (placement.r + 1) + " / span " + cfg.h;
      entry.wrap.style.gridColumn = (placement.c + 1) + " / span " + cfg.w;
    }
    entry.titleEl.textContent = item.name || item.id;
    if (entry.expandBtn) entry.expandBtn.classList.toggle("hidden", !cfg.expandable);
    if (entry.timer) {
      clearInterval(entry.timer);
      entry.timer = null;
    }
    if (cfg.refresh > 0) {
      const sec = Math.max(10, cfg.refresh);
      entry.timer = setInterval(() => {
        if (!entry.visible || document.hidden) return;
        loadWidgetUrl(entry, true);
      }, sec * 1000);
    }
  }

  function createWidget(item, placement) {
    const wrap = document.createElement("div");
    wrap.className = "widget-card module-widget";
    wrap.dataset.widgetId = item.id;
    const head = document.createElement("div");
    head.className = "widget-head";
    const title = document.createElement("div");
    title.className = "widget-title";
    title.textContent = item.name || item.id;
    head.appendChild(title);
    const body = document.createElement("div");
    body.className = "widget-body";
    const frame = document.createElement("iframe");
    frame.className = "widget-frame";
    frame.title = "widget-" + item.id;
    frame.setAttribute("sandbox", "allow-scripts allow-same-origin allow-forms allow-modals");
    body.appendChild(frame);
    wrap.appendChild(head);
    wrap.appendChild(body);
    const entry = {
      item, origin: "", frame, wrap, titleEl: title, expandBtn: null,
      timer: null, visible: true, visibleSynced: false
    };
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "ghost-btn widget-expand";
    btn.textContent = "展开";
    btn.addEventListener("click", () => openWeb(entry.item));
    head.appendChild(btn);
    entry.expandBtn = btn;
    frame.addEventListener("load", () => {
      if (!entry.origin || !frame.contentWindow) return;
      try {
        frame.contentWindow.postMessage({ type: "paddesk-visibility", visible: entry.visible }, entry.origin);
      } catch (err) {
        // ignore
      }
    });
    applyWidgetConfig(entry, item, placement);
    loadWidgetUrl(entry, false);
    return entry;
  }

  function destroyWidget(id) {
    const entry = widgetEntries.get(id);
    if (!entry) return;
    if (entry.timer) clearInterval(entry.timer);
    entry.timer = null;
    if (entry.retryTimer) clearTimeout(entry.retryTimer);
    entry.retryTimer = null;
    try { entry.frame.src = "about:blank"; } catch (err) {}
    if (entry.wrap && entry.wrap.parentNode) entry.wrap.parentNode.removeChild(entry.wrap);
    widgetEntries.delete(id);
    serviceRegistered.delete(id);
  }

  function loadSavedLayout() {
    try {
      const raw = localStorage.getItem(LAYOUT_KEY);
      if (!raw) return {};
      const data = JSON.parse(raw);
      if (!data || data.version !== 1 || !data.positions || typeof data.positions !== "object") return {};
      return data.positions;
    } catch (err) {
      return {};
    }
  }

  function saveSavedLayout(positions) {
    try {
      localStorage.setItem(LAYOUT_KEY, JSON.stringify({ version: 1, positions }));
    } catch (err) {
      // ignore storage errors
    }
  }

  function markRect(used, r, c, w, h) {
    for (let rr = r; rr < r + h; rr++) {
      for (let cc = c; cc < c + w; cc++) used[rr][cc] = true;
    }
  }

  function rectFree(used, r, c, w, h) {
    if (!Number.isInteger(r) || !Number.isInteger(c)) return false;
    if (r < 0 || c < 0 || r + h > GRID_ROWS || c + w > GRID_COLS) return false;
    for (let rr = r; rr < r + h; rr++) {
      for (let cc = c; cc < c + w; cc++) {
        if (used[rr][cc]) return false;
      }
    }
    return true;
  }

  function baseOccupancy() {
    const used = Array.from({ length: GRID_ROWS }, () => new Array(GRID_COLS).fill(false));
    RESERVED_CELLS.forEach((cell) => {
      if (cell.r >= 0 && cell.r < GRID_ROWS && cell.c >= 0 && cell.c < GRID_COLS) used[cell.r][cell.c] = true;
    });
    BUILTIN_WIDGETS.forEach((b) => {
      for (let r = b.r; r < Math.min(GRID_ROWS, b.r + b.h); r++) {
        for (let c = b.c; c < Math.min(GRID_COLS, b.c + b.w); c++) used[r][c] = true;
      }
    });
    return used;
  }

  function occupancyExcept(excludeId) {
    const used = baseOccupancy();
    widgetEntries.forEach((entry, id) => {
      if (id === excludeId || !entry.position) return;
      const cfg = widgetConfig(entry.item);
      markRect(used, entry.position.r, entry.position.c, cfg.w, cfg.h);
    });
    return used;
  }

  function placeWidgets(candidates) {
    const used = baseOccupancy();
    const builtinBottom = BUILTIN_WIDGETS.reduce((m, b) => Math.max(m, b.r + b.h), 0);
    const saved = loadSavedLayout();
    const placed = [];
    const skipped = [];
    const pending = [];
    candidates.forEach((item) => {
      const cfg = widgetConfig(item);
      const sp = saved[item.id];
      if (sp && rectFree(used, Number(sp.r), Number(sp.c), cfg.w, cfg.h)) {
        markRect(used, sp.r, sp.c, cfg.w, cfg.h);
        placed.push({ item, cfg, r: sp.r, c: sp.c });
      } else {
        pending.push(item);
      }
    });
    pending.forEach((item) => {
      const cfg = widgetConfig(item);
      const startRow = cfg.h > 2 ? Math.min(builtinBottom, GRID_ROWS) : 0;
      let pos = null;
      for (let r = startRow; r <= GRID_ROWS - cfg.h && !pos; r++) {
        for (let c = 0; c <= GRID_COLS - cfg.w; c++) {
          if (rectFree(used, r, c, cfg.w, cfg.h)) { pos = { r, c }; break; }
        }
      }
      if (!pos) {
        skipped.push(item);
        return;
      }
      markRect(used, pos.r, pos.c, cfg.w, cfg.h);
      placed.push({ item, cfg, r: pos.r, c: pos.c });
    });
    return { placed, skipped };
  }

  function buildGuides() {
    if (guidesEl.childElementCount) return;
    for (let r = 0; r < GRID_ROWS; r++) {
      for (let c = 0; c < GRID_COLS; c++) {
        const cell = document.createElement("div");
        const reserved = RESERVED_CELLS.some((x) => x.r === r && x.c === c);
        cell.className = "guide-cell" + (reserved ? " reserved" : "");
        guidesEl.appendChild(cell);
      }
    }
    dropTargetEl = document.createElement("div");
    dropTargetEl.className = "drop-target hidden";
    guidesEl.appendChild(dropTargetEl);
  }

  function cancelLongPress() {
    if (longPressTimer) clearTimeout(longPressTimer);
    longPressTimer = null;
    longPressStart = null;
  }

  function enterEditMode() {
    if (editMode) return;
    editMode = true;
    buildGuides();
    guidesEl.classList.remove("hidden");
    dragLayerEl.classList.remove("hidden");
    widgetsEl.classList.add("editing");
    $("edit-done").classList.remove("hidden");
    toast("拖动小部件调整位置，点击「完成」退出");
  }

  function exitEditMode() {
    if (!editMode) return;
    cancelDrag();
    editMode = false;
    guidesEl.classList.add("hidden");
    dragLayerEl.classList.add("hidden");
    widgetsEl.classList.remove("editing");
    $("edit-done").classList.add("hidden");
  }

  function widgetAtPoint(clientX, clientY) {
    for (const entry of widgetEntries.values()) {
      const rect = entry.wrap.getBoundingClientRect();
      if (clientX >= rect.left && clientX <= rect.right && clientY >= rect.top && clientY <= rect.bottom) {
        return entry;
      }
    }
    return null;
  }

  function gridMetrics() {
    const rect = widgetsEl.getBoundingClientRect();
    const cs = getComputedStyle(widgetsEl);
    const padL = parseFloat(cs.paddingLeft) || 0;
    const padT = parseFloat(cs.paddingTop) || 0;
    const padR = parseFloat(cs.paddingRight) || 0;
    const padB = parseFloat(cs.paddingBottom) || 0;
    const gap = parseFloat(cs.columnGap) || 12;
    const innerW = rect.width - padL - padR;
    const innerH = rect.height - padT - padB;
    const colW = (innerW - gap * (GRID_COLS - 1)) / GRID_COLS;
    const rowH = (innerH - gap * (GRID_ROWS - 1)) / GRID_ROWS;
    return { padL, padT, gap, colW, rowH };
  }

  function updateDropTarget() {
    if (!dragState || !dropTargetEl) return;
    const { r, c, cfg, valid } = dragState;
    dropTargetEl.classList.remove("hidden");
    dropTargetEl.classList.toggle("invalid", !valid);
    dropTargetEl.style.gridRow = (r + 1) + " / span " + cfg.h;
    dropTargetEl.style.gridColumn = (c + 1) + " / span " + cfg.w;
  }

  function startDrag(entry, ev) {
    if (!entry || !entry.position) return;
    const cfg = widgetConfig(entry.item);
    dragState = {
      entry, cfg, pointerId: ev.pointerId,
      startX: ev.clientX, startY: ev.clientY,
      r0: entry.position.r, c0: entry.position.c,
      r: entry.position.r, c: entry.position.c,
      valid: true, moved: false,
      metrics: gridMetrics(),
      used: occupancyExcept(entry.item.id)
    };
    entry.wrap.classList.add("dragging");
    updateDropTarget();
  }

  function dragMoveTo(clientX, clientY) {
    if (!dragState) return;
    const dx = clientX - dragState.startX;
    const dy = clientY - dragState.startY;
    if (Math.abs(dx) > 4 || Math.abs(dy) > 4) dragState.moved = true;
    dragState.entry.wrap.style.transform = "translate3d(" + dx + "px," + dy + "px,0)";
    const m = dragState.metrics;
    const left = m.padL + dragState.c0 * (m.colW + m.gap) + dx;
    const top = m.padT + dragState.r0 * (m.rowH + m.gap) + dy;
    let c = Math.round((left - m.padL) / (m.colW + m.gap));
    let r = Math.round((top - m.padT) / (m.rowH + m.gap));
    c = Math.max(0, Math.min(GRID_COLS - dragState.cfg.w, c));
    r = Math.max(0, Math.min(GRID_ROWS - dragState.cfg.h, r));
    dragState.r = r;
    dragState.c = c;
    dragState.valid = rectFree(dragState.used, r, c, dragState.cfg.w, dragState.cfg.h);
    updateDropTarget();
  }

  function onDragMove(ev) {
    if (!dragState || ev.pointerId !== dragState.pointerId) return;
    if (ev.cancelable) ev.preventDefault();
    dragMoveTo(ev.clientX, ev.clientY);
  }

  function onTouchMove(ev) {
    if (!dragState) return;
    const t = ev.touches && ev.touches[0];
    if (!t) return;
    if (ev.cancelable) ev.preventDefault();
    dragMoveTo(t.clientX, t.clientY);
  }

  function cancelDrag() {
    if (!dragState) return;
    const wrap = dragState.entry.wrap;
    dragState = null;
    wrap.classList.remove("dragging");
    wrap.style.transform = "";
    if (dropTargetEl) dropTargetEl.classList.add("hidden");
  }

  function finishDrag() {
    const ds = dragState;
    if (!ds) return;
    dragState = null;
    const wrap = ds.entry.wrap;
    wrap.classList.remove("dragging");
    wrap.style.transform = "";
    if (dropTargetEl) dropTargetEl.classList.add("hidden");
    if (ds.moved && ds.valid) {
      const saved = loadSavedLayout();
      saved[ds.entry.item.id] = { r: ds.r, c: ds.c };
      saveSavedLayout(saved);
      renderWidgets(moduleList);
      toast("已保存小部件位置");
    }
  }

  function onDragEnd(ev) {
    if (!dragState) return;
    if (ev && ev.pointerId !== undefined && ev.pointerId !== dragState.pointerId) return;
    finishDrag();
  }

  function onTouchEnd() {
    if (!dragState) return;
    finishDrag();
  }

  dragLayerEl.addEventListener("pointerdown", (e) => {
    if (!editMode) return;
    const entry = widgetAtPoint(e.clientX, e.clientY);
    if (!entry) return;
    if (e.cancelable) e.preventDefault();
    cancelLongPress();
    startDrag(entry, e);
  });
  widgetsEl.addEventListener("pointerdown", (e) => {
    if (editMode) return;
    const card = e.target.closest(".widget-card");
    if (card && card.classList.contains("module-widget")) {
      if (!e.target.closest(".widget-head") || e.target.closest(".widget-expand")) return;
    }
    longPressStart = { x: e.clientX, y: e.clientY };
    longPressTimer = setTimeout(() => {
      longPressTimer = null;
      longPressStart = null;
      enterEditMode();
    }, LONG_PRESS_MS);
  });
  widgetsEl.addEventListener("pointermove", (e) => {
    if (!longPressTimer || !longPressStart) return;
    if (Math.hypot(e.clientX - longPressStart.x, e.clientY - longPressStart.y) > 10) cancelLongPress();
  });
  widgetsEl.addEventListener("touchmove", (e) => {
    if (!longPressTimer || !longPressStart) return;
    const t = e.touches && e.touches[0];
    if (t && Math.hypot(t.clientX - longPressStart.x, t.clientY - longPressStart.y) > 10) cancelLongPress();
  }, { passive: true });
  widgetsEl.addEventListener("pointerup", cancelLongPress);
  widgetsEl.addEventListener("pointercancel", cancelLongPress);
  widgetsEl.addEventListener("pointerleave", cancelLongPress);
  window.addEventListener("pointermove", onDragMove, { passive: false });
  window.addEventListener("pointerup", onDragEnd);
  window.addEventListener("pointercancel", onDragEnd);
  window.addEventListener("touchmove", onTouchMove, { passive: false });
  window.addEventListener("touchend", onTouchEnd);
  window.addEventListener("touchcancel", onTouchEnd);

  function renderWidgets(list) {
    const candidates = list.filter(isWidgetModule).slice().sort((a, b) => {
      const oa = Number.isFinite(Number(a.order)) ? Number(a.order) : 0;
      const ob = Number.isFinite(Number(b.order)) ? Number(b.order) : 0;
      if (oa !== ob) return oa - ob;
      return String(a.id).localeCompare(String(b.id));
    });
    const { placed, skipped } = placeWidgets(candidates);
    const activeIds = new Set(placed.map((p) => p.item.id));
    Array.from(widgetEntries.keys()).forEach((id) => {
      if (!activeIds.has(id)) destroyWidget(id);
    });
    widgetsSection.classList.remove("hidden");
    if (skipped.length) {
      widgetCountEl.textContent = "超出 16×8 网格未显示 " + skipped.length + " 个，已保留为卡片";
      widgetCountEl.classList.remove("hidden");
    } else {
      widgetCountEl.textContent = "";
      widgetCountEl.classList.add("hidden");
    }
    placed.forEach(({ item, r, c }) => {
      let entry = widgetEntries.get(item.id);
      if (!entry) {
        entry = createWidget(item, { r, c });
        widgetEntries.set(item.id, entry);
        widgetsEl.appendChild(entry.wrap);
      } else {
        entry.item = item;
        applyWidgetConfig(entry, item, { r, c });
        if (!entry.frame.getAttribute("src")) loadWidgetUrl(entry, false);
      }
    });
  }

  function overlaysOpen() {
    return !moduleView.classList.contains("hidden")
      || !$("network-view").classList.contains("hidden")
      || !$("plugins-view").classList.contains("hidden")
      || !$("links-view").classList.contains("hidden")
      || !$("settings-view").classList.contains("hidden")
      || !$("aod-view").classList.contains("hidden")
      || !$("diag-view").classList.contains("hidden");
  }

  function syncWidgetVisibility() {
    const visible = !overlaysOpen();
    widgetEntries.forEach((entry) => {
      if (entry.visibleSynced && entry.visible === visible) return;
      entry.visible = visible;
      entry.visibleSynced = true;
      const win = entry.frame && entry.frame.contentWindow;
      if (win && entry.origin) {
        try {
          win.postMessage({ type: "paddesk-visibility", visible }, entry.origin);
        } catch (err) {
          // ignore
        }
      }
    });
  }

  function findFrameEntry(source) {
    if (!source) return null;
    if (currentModule && moduleFrame.contentWindow === source) {
      return { item: currentModule, origin: expectedModuleOrigin, frame: moduleFrame, mode: "fullscreen" };
    }
    for (const entry of widgetEntries.values()) {
      if (entry.frame && entry.frame.contentWindow === source) {
        return { item: entry.item, origin: entry.origin, frame: entry.frame, mode: "widget", widget: entry };
      }
    }
    for (const sf of serviceFrames.values()) {
      if (sf.frame && sf.frame.contentWindow === source) {
        return { item: sf.item, origin: sf.origin, frame: sf.frame, mode: "service", service: sf };
      }
    }
    return null;
  }

  function providesCapability(item, cap) {
    const arr = item && Array.isArray(item.provides) ? item.provides : [];
    return arr.some((p) => p && p.id === cap);
  }

  function requiresCapability(item, cap) {
    const arr = item && Array.isArray(item.requires) ? item.requires : [];
    return arr.some((r) => r && r.id === cap);
  }

  function findServiceProvider(cap) {
    return moduleList.find((item) => item && item.type === "web" && item.installed
      && item.compatible !== false && item.runtimeSupported !== false
      && providesCapability(item, cap)) || null;
  }

  function providedCapability(item, cap) {
    const arr = item && Array.isArray(item.provides) ? item.provides : [];
    return arr.find((p) => p && p.id === cap) || null;
  }

  function hasLinkGrant(callerId, providerId) {
    return linkGrants.some((g) => g && g.caller === callerId && g.provider === providerId);
  }

  async function loadLinkGrants() {
    try {
      const res = await apiGet("/api/links");
      if (res && Array.isArray(res.grants)) linkGrants = res.grants;
    } catch (err) {
      // keep last known grants
    }
  }

  function askLink(caller, provider, cap, capability) {
    const next = linkQueue.then(() => new Promise((resolve) => {
      const lines = [];
      lines.push("「" + (caller.name || caller.id) + "」请求使用「" + (provider.name || provider.id) + "」的能力：");
      const capTitle = capability && capability.title ? capability.title : "";
      lines.push(capTitle ? "· " + capTitle + "（" + cap + "）" : "· " + cap);
      if (capability && capability.description) lines.push("  " + capability.description);
      lines.push("首次联动需要你确认，允许后会记住，可在菜单「模块联动」中撤销。");
      $("link-text").textContent = lines.join("\n");
      $("link-modal").classList.remove("hidden");
      linkResolver = resolve;
    }));
    linkQueue = next.catch(() => {});
    return next;
  }

  function resolveLink(allow) {
    $("link-modal").classList.add("hidden");
    const resolver = linkResolver;
    linkResolver = null;
    if (resolver) resolver(allow);
  }

  function renderLinks() {
    const listEl = $("links-list");
    const grants = Array.isArray(linkGrants) ? linkGrants : [];
    $("links-count").textContent = grants.length + " 项授权";
    listEl.innerHTML = "";
    if (!grants.length) {
      const empty = document.createElement("div");
      empty.className = "plugin-empty";
      empty.textContent = "暂无模块联动授权。当模块首次调用其他模块的能力时，会在这里记录你的确认结果。";
      listEl.appendChild(empty);
      return;
    }
    grants.forEach((g) => {
      const caller = moduleList.find((m) => m && m.id === g.caller);
      const provider = moduleList.find((m) => m && m.id === g.provider);
      const card = document.createElement("div");
      card.className = "plugin-card";
      const head = document.createElement("div");
      head.className = "plugin-head";
      const name = document.createElement("div");
      name.className = "plugin-name";
      name.textContent = (caller ? caller.name : g.caller) + " → " + (provider ? provider.name : g.provider);
      const state = document.createElement("span");
      state.className = "plugin-state ok";
      state.textContent = g.method === "voice" ? "语音确认" : "已允许";
      head.appendChild(name);
      head.appendChild(state);

      const meta = document.createElement("div");
      meta.className = "plugin-meta";
      const when = g.grantedAt ? new Date(g.grantedAt).toLocaleString() : "";
      meta.textContent = "调用方：" + (caller ? caller.name + "（" + g.caller + "）" : g.caller)
        + "\n提供方：" + (provider ? provider.name + "（" + g.provider + "）" : g.provider)
        + "\n方式：" + (g.method === "voice" ? "语音确认" : "手动确认") + (when ? "　时间：" + when : "");

      const actions = document.createElement("div");
      actions.className = "plugin-actions";
      const revokeBtn = document.createElement("button");
      revokeBtn.type = "button";
      revokeBtn.className = "ghost-btn";
      revokeBtn.textContent = "撤销授权";
      revokeBtn.addEventListener("click", async () => {
        try {
          const r = await apiPost("/api/links/revoke", { callerId: g.caller, providerId: g.provider });
          if (!r || r.ok === false) {
            toast("撤销失败：" + errorMessage(r));
            return;
          }
          toast("已撤销模块联动授权");
          await loadLinkGrants();
          renderLinks();
        } catch (err) {
          toast("撤销失败：" + err.message);
        }
      });
      actions.appendChild(revokeBtn);
      card.appendChild(head);
      card.appendChild(meta);
      card.appendChild(actions);
      listEl.appendChild(card);
    });
  }

  async function loadLinksView() {
    await loadLinkGrants();
    renderLinks();
    $("links-view").classList.remove("hidden");
    syncWidgetVisibility();
  }

  function markServiceRegistered(moduleId, cap) {
    if (!moduleId || !cap) return;
    let set = serviceRegistered.get(moduleId);
    if (!set) { set = new Set(); serviceRegistered.set(moduleId, set); }
    set.add(cap);
    const ws = serviceWaiters.get(moduleId);
    if (!ws || !ws.length) return;
    for (let i = ws.length - 1; i >= 0; i--) {
      if (set.has(ws[i].cap)) {
        const w = ws.splice(i, 1)[0];
        w.resolve(true);
      }
    }
    if (!ws.length) serviceWaiters.delete(moduleId);
  }

  function waitServiceReady(moduleId, cap, timeoutMs) {
    const set = serviceRegistered.get(moduleId);
    if (set && set.has(cap)) return Promise.resolve(true);
    return new Promise((resolve) => {
      let done = false;
      const entry = { cap, resolve: (v) => { if (done) return; done = true; clearTimeout(timer); resolve(v); } };
      const timer = setTimeout(() => {
        if (done) return;
        done = true;
        const arr = serviceWaiters.get(moduleId) || [];
        const idx = arr.indexOf(entry);
        if (idx >= 0) arr.splice(idx, 1);
        resolve(false);
      }, timeoutMs);
      let arr = serviceWaiters.get(moduleId);
      if (!arr) { arr = []; serviceWaiters.set(moduleId, arr); }
      arr.push(entry);
    });
  }

  function destroyServiceFrame(id) {
    const sf = serviceFrames.get(id);
    if (sf) {
      try { sf.frame.src = "about:blank"; } catch (err) {}
      if (sf.frame.parentNode) sf.frame.parentNode.removeChild(sf.frame);
      serviceFrames.delete(id);
    }
    serviceRegistered.delete(id);
  }

  function ensureServiceFrame(item) {
    let sf = serviceFrames.get(item.id);
    if (sf) return sf;
    const frame = document.createElement("iframe");
    frame.className = "service-frame";
    frame.title = "service-" + item.id;
    frame.setAttribute("sandbox", "allow-scripts allow-same-origin allow-forms allow-modals");
    frame.style.cssText = "position:absolute;width:1px;height:1px;left:-10px;top:-10px;border:0;opacity:0;pointer-events:none";
    sf = { item, frame, origin: "" };
    serviceFrames.set(item.id, sf);
    document.body.appendChild(frame);
    apiGet("/api/open?id=" + encodeURIComponent(item.id) + "&mode=service").then((res) => {
      if (!res || res.ok === false || !res.url) {
        toast("服务模块加载失败：" + errorMessage(res));
        return;
      }
      sf.origin = res.origin || new URL(res.url).origin;
      frame.src = res.url;
    }).catch((err) => {
      toast("服务模块加载失败：" + err.message);
    });
    return sf;
  }

  function findLiveProviderFrame(moduleId) {
    if (currentModule && currentModule.id === moduleId && expectedModuleOrigin && moduleFrame.contentWindow) {
      return { frame: moduleFrame, origin: expectedModuleOrigin };
    }
    for (const entry of widgetEntries.values()) {
      if (entry.item && entry.item.id === moduleId && entry.origin && entry.frame && entry.frame.contentWindow) {
        return { frame: entry.frame, origin: entry.origin };
      }
    }
    const sf = serviceFrames.get(moduleId);
    if (sf && sf.origin && sf.frame && sf.frame.contentWindow) {
      return { frame: sf.frame, origin: sf.origin };
    }
    return null;
  }

  function handleServiceResult(d) {
    const p = servicePending.get(d.id);
    if (!p) return;
    servicePending.delete(d.id);
    clearTimeout(p.timer);
    if (d.ok) p.reply({ ok: true, result: d.result });
    else p.reply({ ok: false, error: d.error || { code: "PAD-RUN-004", message: "service failed", retryable: false } });
  }

  async function handleServiceRequest(ev, entry) {
    const d = ev.data;
    const source = ev.source;
    const id = d.id;
    const cap = String(d.capability || "");
    const fail = (code, message, retryable) => replyRpc(source, entry.origin, id, {
      ok: false, error: { code, message, retryable: !!retryable }
    });
    if (!entry || !entry.item) { fail("PAD-MOD-004", "no active module", false); return; }
    if (!cap) { fail("PAD-CAP-001", "capability missing", false); return; }
    const providerItem = findServiceProvider(cap);
    if (!requiresCapability(entry.item, cap)) {
      const perms = Array.isArray(entry.item.permissions) ? entry.item.permissions : [];
      if (!perms.includes("core.module.link")) {
        fail("PAD-PRM-001", "module does not declare requires: " + cap, false);
        return;
      }
      if (!providerItem) { fail("PAD-CAP-001", "capability provider not found: " + cap, false); return; }
      const providerCap = providedCapability(providerItem, cap);
      if (providerCap && providerCap.linkable === false) {
        fail("PAD-CAP-001", "capability is not linkable: " + cap, false);
        return;
      }
      if (!hasLinkGrant(entry.item.id, providerItem.id)) {
        const allow = await askLink(entry.item, providerItem, cap, providerCap);
        if (!allow) { fail("PAD-PRM-001", "module link denied by user", false); return; }
        try {
          const saved = await apiPost("/api/links/grant", {
            callerId: entry.item.id,
            providerId: providerItem.id,
            method: "manual"
          });
          if (saved && saved.ok) {
            if (!hasLinkGrant(entry.item.id, providerItem.id)) {
              linkGrants.push({ caller: entry.item.id, provider: providerItem.id, method: "manual" });
            }
            toast("已允许模块联动：" + (entry.item.name || entry.item.id) + " → " + (providerItem.name || providerItem.id));
          } else {
            toast("保存联动授权失败：" + errorMessage(saved));
          }
        } catch (err) {
          toast("保存联动授权失败：" + err.message);
        }
      }
    }
    if (!providerItem) { fail("PAD-CAP-001", "capability provider not found: " + cap, false); return; }
    let target = findLiveProviderFrame(providerItem.id);
    if (!target) {
      ensureServiceFrame(providerItem);
      target = await new Promise((resolve) => {
        const started = Date.now();
        const tick = () => {
          const live = findLiveProviderFrame(providerItem.id);
          if (live) { resolve(live); return; }
          if (Date.now() - started > 12000) { resolve(null); return; }
          setTimeout(tick, 120);
        };
        tick();
      });
    }
    if (!target) { fail("PAD-CAP-003", "provider module not running: " + providerItem.id, true); return; }
    const ready = await waitServiceReady(providerItem.id, cap, 10000);
    if (!ready) { fail("PAD-CAP-003", "provider service not registered: " + cap, true); return; }
    const callId = "svc-" + (++serviceCallSeq);
    const timer = setTimeout(() => {
      const p = servicePending.get(callId);
      if (!p) return;
      servicePending.delete(callId);
      replyRpc(source, entry.origin, id, { ok: false, error: { code: "PAD-CAP-004", message: "service call timeout", retryable: true } });
    }, 85000);
    servicePending.set(callId, {
      timer,
      providerId: providerItem.id,
      reply: (payload) => replyRpc(source, entry.origin, id, payload)
    });
    try {
      target.frame.contentWindow.postMessage({
        type: "paddesk-service-call", id: callId, capability: cap, args: d.args || {}
      }, target.origin);
    } catch (err) {
      clearTimeout(timer);
      servicePending.delete(callId);
      fail("PAD-CAP-003", "failed to call provider module", true);
    }
  }

  function renderModules(list) {
    renderWidgets(list);
    modulesEl.innerHTML = "";
    $("module-count").textContent = list.length + " 个模块";
    if (!list.length) {
      emptyEl.classList.remove("hidden");
      requestAnimationFrame(updateModulesNav);
      return;
    }
    emptyEl.classList.add("hidden");
    list.forEach((item) => {
      const unsupported = item.compatible === false || item.runtimeSupported === false;
      const card = document.createElement("button");
      card.type = "button";
      card.className = "card" + (item.installed && !unsupported ? "" : " disabled");
      const accent = /^#[0-9a-fA-F]{3,8}$/.test(item.accent || "") ? item.accent : "#4dd0e1";
      card.style.setProperty("--card-accent", accent);

      const top = document.createElement("div");
      top.className = "card-top";
      const icon = document.createElement("div");
      icon.className = "card-icon";
      icon.textContent = monogram(item);
      const tag = document.createElement("div");
      tag.className = "card-tag";
      tag.textContent = (item.type || "web").toUpperCase();
      top.appendChild(icon);
      top.appendChild(tag);

      const name = document.createElement("div");
      name.className = "card-name";
      name.textContent = item.name;

      const desc = document.createElement("div");
      desc.className = "card-desc";
      desc.textContent = item.description || "独立模块";

      const foot = document.createElement("div");
      foot.className = "card-foot";
      const id = document.createElement("span");
      id.textContent = item.id + (item.version && item.version !== "0.0.0" ? " · v" + item.version : "");
      const status = document.createElement("span");
      let statusText;
      let missing;
      if (item.compatible === false) {
        statusText = "不兼容";
        missing = true;
      } else if (item.runtimeSupported === false) {
        statusText = "类型待支持";
        missing = true;
      } else if (item.installed) {
        statusText = item.type === "app" ? "打开应用" : "进入模块";
        missing = false;
      } else {
        statusText = item.type === "app" ? "未安装应用" : "缺少入口文件";
        missing = true;
      }
      status.className = "card-status" + (missing ? " missing" : "");
      status.textContent = statusText;
      foot.appendChild(id);
      foot.appendChild(status);

      card.appendChild(top);
      card.appendChild(name);
      card.appendChild(desc);
      card.appendChild(foot);

      card.addEventListener("click", () => openModule(item));
      modulesEl.appendChild(card);
    });
    requestAnimationFrame(updateModulesNav);
  }

  async function loadModules() {
    try {
      const list = await apiGet("/api/modules");
      if (!Array.isArray(list)) {
        toast("读取模块失败：" + errorMessage(list, "无效响应"));
        return;
      }
      moduleList = list;
      Array.from(serviceFrames.keys()).forEach((id) => {
        const it = list.find((x) => x && x.id === id);
        if (!it || !it.installed || it.compatible === false || it.runtimeSupported === false) destroyServiceFrame(id);
      });
      const fingerprint = JSON.stringify(list);
      if (fingerprint === lastModulesJson) return;
      lastModulesJson = fingerprint;
      renderModules(list);
    } catch (err) {
      $("module-count").textContent = "模块读取失败";
      toast("读取模块失败：" + err.message);
    }
  }

  async function loadStatus() {
    try {
      const s = await apiGet("/api/status");
      if (s && s.ok === false) throw new Error(errorMessage(s, "状态异常"));
      $("engine-label").textContent = "PadDesk " + s.frameworkVersion;
      $("empty-path").textContent = s.modulesDir;
      $("module-engine").textContent = s.engine;
      $("status-pill").textContent = "在线";
    } catch (err) {
      $("status-pill").textContent = "异常";
    }
  }

  function askPermission(moduleName, permission) {
    return new Promise((resolve) => {
      $("perm-title").textContent = "权限确认";
      $("perm-text").textContent = "模块「" + (moduleName || "") + "」请求使用权限：" + permission + "。是否允许？";
      $("perm-modal").classList.remove("hidden");
      permResolver = resolve;
    });
  }

  function resolvePermission(allow) {
    $("perm-modal").classList.add("hidden");
    const resolver = permResolver;
    permResolver = null;
    if (resolver) resolver(allow);
  }

  async function grantPermission(moduleId, moduleName, permission) {
    const allow = await askPermission(moduleName, permission);
    if (!allow) return false;
    try {
      const res = await apiPost("/api/permissions/grant", { moduleId, permission });
      if (!res || res.ok === false) {
        toast("授权失败：" + errorMessage(res));
        return false;
      }
      toast("已授权：" + permission);
      return true;
    } catch (err) {
      toast("授权失败：" + err.message);
      return false;
    }
  }

  async function launchApp(item) {
    const url = "/api/launch?pkg=" + encodeURIComponent(item.package) + "&moduleId=" + encodeURIComponent(item.id);
    try {
      let res = await apiGet(url);
      if (res && res.ok === false && res.error && res.error.code === "PAD-PRM-002" && res.error.details) {
        const d = res.error.details;
        const allowed = await grantPermission(d.moduleId || item.id, d.moduleName || item.name, d.permission);
        if (!allowed) return;
        res = await apiGet(url);
      }
      if (!res || res.ok === false) {
        toast("打开失败：" + errorMessage(res));
      }
    } catch (err) {
      toast("打开失败：" + err.message);
    }
  }

  async function openWeb(item) {
    try {
      const res = await apiGet("/api/open?id=" + encodeURIComponent(item.id));
      if (!res || res.ok === false || !res.url) {
        toast("打开失败：" + errorMessage(res));
        return;
      }
      currentModule = item;
      expectedModuleOrigin = res.origin || new URL(res.url).origin;
      serviceRegistered.delete(item.id);
      moduleTitle.textContent = item.name;
      moduleFrame.src = res.url;
      moduleView.classList.remove("hidden");
      syncWidgetVisibility();
    } catch (err) {
      toast("打开失败：" + err.message);
    }
  }

  function openModule(item) {
    if (item.compatible === false || item.runtimeSupported === false) {
      toast(item.reason || "该模块暂不支持");
      return;
    }
    if (!item.installed) {
      if (item.type === "app") {
        toast("应用未安装：" + item.package);
      } else {
        toast("模块入口文件缺失");
      }
      return;
    }
    if (item.type === "app") {
      launchApp(item);
      return;
    }
    openWeb(item);
  }

  function closeModule() {
    const closing = currentModule;
    moduleView.classList.add("hidden");
    moduleFrame.src = "about:blank";
    currentModule = null;
    expectedModuleOrigin = "";
    if (closing && !widgetEntries.has(closing.id)) {
      apiPost("/api/module/close", { moduleId: closing.id }).catch(() => {});
    }
    loadModules();
    syncWidgetVisibility();
  }

  function replyRpc(source, origin, id, payload) {
    if (!source) return;
    try {
      source.postMessage(Object.assign({ type: "paddesk-rpc-result", id }, payload), origin || "*");
    } catch (err) {
      // ignore reply failure
    }
  }

  async function requestBridge(request) {
    try {
      return await apiPost("/api/bridge", request);
    } catch (err) {
      return { ok: false, error: { code: "PAD-RUN-004", message: err.message, retryable: true } };
    }
  }

  async function handleRpc(ev, entry) {
    const d = ev.data;
    const source = ev.source;
    if (!entry || !entry.item) {
      replyRpc(source, entry && entry.origin, d.id, { ok: false, error: { code: "PAD-MOD-004", message: "no active module", retryable: false } });
      return;
    }
    const moduleItem = entry.item;
    const moduleOrigin = entry.origin;
    const request = { moduleId: moduleItem.id, method: d.method, params: d.params || {} };
    let res = await requestBridge(request);
    if (res && res.ok === false && res.error && res.error.code === "PAD-PRM-002" && res.error.details) {
      const details = res.error.details;
      const allowed = await grantPermission(
        details.moduleId || moduleItem.id,
        details.moduleName || moduleItem.name,
        details.permission
      );
      if (allowed) {
        res = await requestBridge(request);
      } else {
        res = { ok: false, error: { code: "PAD-PRM-001", message: "permission denied by user", retryable: false } };
      }
    }
    if (res && res.ok === false && res.error && res.error.code === "PAD-PRM-001"
        && res.error.details && res.error.details.plugin) {
      const pkg = res.error.details.plugin;
      let plugin = (pluginsData.plugins || []).find((p) => p.package === pkg);
      if (!plugin) {
        await loadPlugins(false);
        plugin = (pluginsData.plugins || []).find((p) => p.package === pkg);
      }
      if (plugin) {
        const allow = await askPlugin(plugin);
        try {
          await apiPost("/api/plugins/ack", { package: pkg, allow });
        } catch (err) {
          // ignore ack transport error; bridge will report denial
        }
        if (allow) {
          res = await requestBridge(request);
        } else {
          res = { ok: false, error: { code: "PAD-PRM-001", message: "plugin denied by user", retryable: false } };
        }
      }
    }
    if (res && res.ok === false && res.error
        && (res.error.code === "PAD-MED-001" || res.error.code === "PAD-SYS-001")
        && request.method === "capability.invoke") {
      const cap = (request.params && request.params.capability) || "";
      let need = [];
      if (cap.indexOf("media.camera.") === 0) need = ["camera"];
      else if (cap.indexOf("media.microphone.") === 0 || cap.indexOf("media.record.") === 0) need = ["microphone"];
      else if (cap.indexOf("system.location.") === 0) need = ["location"];
      if (need.length) {
        toast("正在请求系统权限…");
        try {
          const pr = await apiPost("/api/system/permissions", { permissions: need });
          if (pr && pr.ok && pr.granted && need.every((k) => pr.granted[k])) {
            res = await requestBridge(request);
          }
        } catch (err) {
          // keep original error
        }
      }
    }
    if (res && res.ok === true) {
      replyRpc(source, moduleOrigin, d.id, { ok: true, result: res.result });
    } else {
      replyRpc(source, moduleOrigin, d.id, { ok: false, error: (res && res.error) || { code: "PAD-RUN-004", message: "RPC failed", retryable: false } });
    }
  }

  function askPlugin(plugin) {
    return new Promise((resolve) => {
      const lines = [];
      lines.push("插件「" + (plugin.name || plugin.package) + "」v" + (plugin.version || "") + " 请求接入框架。");
      lines.push("包名：" + plugin.package);
      const perms = (plugin.permissions || []).join("、") || "无";
      const sys = (plugin.systemPermissions || []).join("、") || "无";
      const caps = (plugin.capabilities || []).map((c) => c.id).join("、") || "无";
      lines.push("框架权限：" + perms);
      lines.push("系统权限：" + sys);
      lines.push("提供能力：" + caps);
      lines.push("允许后框架才可绑定并调用该插件；可随时在「插件」管理中撤销。");
      $("plugin-title").textContent = "插件授权确认";
      $("plugin-text").textContent = lines.join("\n");
      $("plugin-modal").classList.remove("hidden");
      pluginResolver = resolve;
    });
  }

  function resolvePlugin(allow) {
    $("plugin-modal").classList.add("hidden");
    const resolver = pluginResolver;
    pluginResolver = null;
    if (resolver) resolver(allow);
  }

  function renderPlugins() {
    const listEl = $("plugins-list");
    const list = pluginsData.plugins || [];
    $("plugins-count").textContent = list.length + " 个插件";
    listEl.innerHTML = "";
    if (!list.length) {
      const empty = document.createElement("div");
      empty.className = "plugin-empty";
      empty.textContent = "未发现插件。将插件 APK 安装到平板后会自动出现在这里。";
      listEl.appendChild(empty);
      return;
    }
    list.forEach((p) => {
      const card = document.createElement("div");
      card.className = "plugin-card";
      const head = document.createElement("div");
      head.className = "plugin-head";
      const name = document.createElement("div");
      name.className = "plugin-name";
      name.textContent = (p.name || p.package) + " · v" + (p.version || "0");
      const state = document.createElement("span");
      state.className = "plugin-state" + (p.acknowledged ? " ok" : p.denied ? " denied" : "");
      state.textContent = !p.valid ? "无效" : p.acknowledged ? "已授权" : p.denied ? "已拒绝" : "待确认";
      head.appendChild(name);
      head.appendChild(state);

      const desc = document.createElement("div");
      desc.className = "plugin-desc";
      desc.textContent = p.description || "";

      const meta = document.createElement("div");
      meta.className = "plugin-meta";
      const caps = (p.capabilities || []).map((c) => c.id).join("、") || "无";
      const perms = (p.permissions || []).join("、") || "无";
      const sys = (p.systemPermissions || []).join("、") || "无";
      meta.textContent = "包名：" + p.package + "\n能力：" + caps + "\n框架权限：" + perms
        + "\n系统权限：" + sys + (p.valid ? "" : "\n原因：" + (p.reason || "无效"));

      const actions = document.createElement("div");
      actions.className = "plugin-actions";
      if (p.valid) {
        const ackBtn = document.createElement("button");
        ackBtn.type = "button";
        ackBtn.className = "ghost-btn";
        ackBtn.textContent = p.acknowledged ? "撤销授权" : "允许";
        ackBtn.addEventListener("click", async () => {
          try {
            const r = await apiPost("/api/plugins/ack", { package: p.package, allow: !p.acknowledged });
            if (!r || r.ok === false) {
              toast("操作失败：" + errorMessage(r));
            } else {
              toast(r.acknowledged ? "已授权插件" : "已撤销插件授权");
              loadPlugins(true);
            }
          } catch (err) {
            toast("操作失败：" + err.message);
          }
        });
        const sysBtn = document.createElement("button");
        sysBtn.type = "button";
        sysBtn.className = "ghost-btn";
        sysBtn.textContent = "系统权限设置";
        sysBtn.addEventListener("click", async () => {
          try {
            const r = await apiPost("/api/plugins/permissions", { package: p.package });
            if (!r || r.ok === false) toast("无法打开：" + errorMessage(r));
          } catch (err) {
            toast("无法打开：" + err.message);
          }
        });
        actions.appendChild(ackBtn);
        actions.appendChild(sysBtn);
      }
      card.appendChild(head);
      card.appendChild(desc);
      card.appendChild(meta);
      card.appendChild(actions);
      listEl.appendChild(card);
    });
  }

  function maybePromptPlugins() {
    const pending = (pluginsData.plugins || []).filter(
      (p) => p.valid && !p.acknowledged && !p.denied && !pluginPrompted[p.package]
    );
    if (!pending.length) return;
    pending.forEach((p) => { pluginPrompted[p.package] = true; });
    (async () => {
      for (const p of pending) {
        const allow = await askPlugin(p);
        try {
          const r = await apiPost("/api/plugins/ack", { package: p.package, allow });
          if (!r || r.ok === false) toast("插件授权失败：" + errorMessage(r));
          else toast(allow ? "已授权插件：" + (p.name || p.package) : "已拒绝插件：" + (p.name || p.package));
        } catch (err) {
          toast("插件授权失败：" + err.message);
        }
      }
      loadPlugins(false);
    })();
  }

  async function loadPlugins(showView) {
    try {
      const res = await apiGet("/api/plugins");
      if (!res || res.ok === false) {
        if (showView) toast("读取插件失败：" + errorMessage(res));
        return;
      }
      pluginsData = res;
      if (showView) renderPlugins();
      if (!showView) maybePromptPlugins();
    } catch (err) {
      if (showView) toast("读取插件失败：" + err.message);
    }
  }

  // ---- LAN (P3) ----

  function netEl(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined && text !== null) node.textContent = text;
    return node;
  }

  function netCapNames(arr) {
    if (!Array.isArray(arr)) return "无";
    const labels = {
      "module.deploy": "无线模块部署",
      "module.inspect": "模块检查（列表/日志）"
    };
    return arr.map((c) => {
      const id = typeof c === "string" ? c : (c && c.id) || "";
      if (!id) return "";
      return labels[id] ? labels[id] + "（" + id + "）" : id;
    }).filter(Boolean).join("、") || "无";
  }

  function networkFingerprint(data) {
    const copy = Object.assign({}, data);
    copy.pairingRemainingSec = data.pairingActive ? Math.ceil((data.pairingRemainingMs || 0) / 1000) : 0;
    delete copy.pairingRemainingMs;
    if (Array.isArray(copy.sessions)) {
      copy.sessions = copy.sessions.map((s) => ({
        sessionId: s.sessionId, peerId: s.peerId, client: s.client, tls: s.tls
      }));
    }
    return JSON.stringify(copy);
  }

  function maybePromptNetPair(data) {
    if (!$("net-pair-modal").classList.contains("hidden")) return;
    if (!$("net-pin-modal").classList.contains("hidden")) return;
    const list = data.pairingRequests || [];
    const req = list.find((r) => !netPromptedPairs[r.pairId] && r.expiresInMs > 0);
    if (!req) return;
    netPromptedPairs[req.pairId] = true;
    netPairModalPairId = req.pairId;
    const lines = [
      "设备「" + (req.name || req.deviceId) + "」请求与 PadDesk 配对。",
      "设备 ID：" + req.deviceId,
      "公钥指纹：" + req.fingerprint,
      "PIN 码：" + req.pin,
      "请求能力：" + netCapNames(req.capabilities),
      "有效期：" + Math.ceil(req.expiresInMs / 1000) + " 秒",
      "请在对方设备上输入上面的 PIN 码；确认名称与指纹无误后再允许。"
    ];
    $("net-pair-text").textContent = lines.join("\n");
    $("net-pair-modal").classList.remove("hidden");
  }

  async function resolveNetPair(allow) {
    $("net-pair-modal").classList.add("hidden");
    const pairId = netPairModalPairId;
    netPairModalPairId = null;
    if (!pairId) return;
    try {
      const r = await apiPost("/api/network/pair/confirm", { pairId, allow });
      if (!r || r.ok === false) toast("配对操作失败：" + errorMessage(r));
      else toast(allow ? "已允许配对" : "已拒绝配对");
    } catch (err) {
      toast("配对操作失败：" + err.message);
    }
    loadNetwork(true);
  }

  async function loadNetwork(forceRender) {
    try {
      const data = await apiGet("/api/network");
      if (!data || data.ok === false) return;
      networkData = data;
      if (!$("network-view").classList.contains("hidden")) {
        const fp = networkFingerprint(data);
        if (forceRender || fp !== lastNetworkViewJson) {
          lastNetworkViewJson = fp;
          renderNetwork();
        }
      }
      maybePromptNetPair(data);
    } catch (err) {
      // polling error is non-fatal
    }
  }

  async function netAction(path, body, okText) {
    try {
      const r = await apiPost(path, body || {});
      if (!r || r.ok === false) {
        toast("操作失败：" + errorMessage(r));
        return null;
      }
      if (okText) toast(okText);
      await loadNetwork(true);
      return r;
    } catch (err) {
      toast("操作失败：" + err.message);
      return null;
    }
  }

  function netButton(text, primary, onClick) {
    const b = netEl("button", primary ? "primary-btn" : "ghost-btn", text);
    b.type = "button";
    b.addEventListener("click", onClick);
    return b;
  }

  async function startPairWithHost(host, port) {
    const r = await apiPost("/api/network/pair/start", { host, port });
    if (!r || r.ok === false) {
      toast("发起配对失败：" + errorMessage(r));
      return;
    }
    const info = r.result || {};
    netPinPairId = info.pairId;
    $("net-pin-text").textContent =
      "对方设备：" + (info.hostName || "") + "（" + (info.hostDeviceId || "") + "）\n" +
      "公钥指纹：" + (info.hostFingerprint || "") + "\n" +
      "请查看对方设备屏幕显示的 6 位 PIN 并输入。";
    $("net-pin-input").value = "";
    $("net-pin-modal").classList.remove("hidden");
    try { $("net-pin-input").focus(); } catch (e) {}
  }

  async function submitNetPin() {
    const pin = ($("net-pin-input").value || "").trim();
    if (!/^\d{6}$/.test(pin)) {
      toast("请输入 6 位数字 PIN");
      return;
    }
    const pairId = netPinPairId;
    if (!pairId) return;
    const btn = $("net-pin-ok");
    btn.disabled = true;
    btn.textContent = "等待对方确认…";
    toast("已提交 PIN，正在等待对方确认…");
    let r = null;
    try {
      r = await apiPost("/api/network/pair/prove", { pairId, pin });
    } catch (err) {
      toast("配对失败：" + err.message);
    }
    btn.disabled = false;
    btn.textContent = "提交";
    if (!r) return;
    if (r.ok === false) {
      toast("配对失败：" + errorMessage(r));
      return;
    }
    netPinPairId = null;
    $("net-pin-modal").classList.add("hidden");
    toast("配对成功：" + ((r.result && (r.result.name || r.result.peerId)) || ""));
    loadNetwork(true);
  }

  async function testPeerRpc(peerId) {
    try {
      const r = await apiPost("/api/network/rpc", {
        peerId,
        method: "net.echo",
        params: { from: "PadDesk", ts: Date.now() }
      });
      if (!r || r.ok === false) {
        toast("RPC 失败：" + errorMessage(r));
        return;
      }
      toast("RPC 成功：" + JSON.stringify(r.result));
    } catch (err) {
      toast("RPC 失败：" + err.message);
    }
  }

  function renderNetwork() {
    const d = networkData;
    if (!d) return;
    const box = $("network-content");
    box.innerHTML = "";
    $("network-state").textContent = !d.enabled ? "未开启"
      : (d.running ? "运行中 · 端口 " + d.controlPort : "启动失败");

    if (d.compatPlaintext) {
      box.appendChild(netEl("div", "net-warn",
        "明文兼容模式已开启：局域网内控制消息未加密，仅建议临时调试使用。请尽量关闭并保持 TLS 1.2 加密模式。"));
    }

    const main = netEl("div", "plugin-card");
    const head = netEl("div", "plugin-head");
    head.appendChild(netEl("div", "plugin-name", "本机 · " + (d.name || "PadDesk")));
    const badges = netEl("div", "plugin-actions");
    badges.style.marginTop = "0";
    badges.appendChild(netEl("span", "net-badge " + (d.enabled ? "ok" : ""), d.enabled ? "局域网已开启" : "局域网未开启"));
    badges.appendChild(netEl("span", "net-badge " + (d.compatPlaintext ? "danger" : "ok"), d.compatPlaintext ? "明文兼容" : "TLS 1.2"));
    if (d.pairingActive) badges.appendChild(netEl("span", "net-badge warn", "配对窗口 " + Math.ceil((d.pairingRemainingMs || 0) / 1000) + "s"));
    head.appendChild(badges);
    main.appendChild(head);
    const meta = netEl("div", "plugin-meta",
      "设备 ID：" + d.deviceId + "\n" +
      "公钥指纹：" + d.fingerprint + "\n" +
      "控制端口：" + (d.controlPort || "未监听") + "（" + (d.tls ? "TLS 1.2" : "明文兼容") + "）\n" +
      "局域网地址：" + ((d.addresses && d.addresses.length) ? d.addresses.join("、") : "无") + "\n" +
      "发现：" + d.discoveryPort + "/UDP · mDNS/NSD " + "_paddesk._tcp" +
      (d.lastError ? "\n最近错误：" + d.lastError : ""));
    main.appendChild(meta);
    const actions = netEl("div", "net-actions");
    actions.appendChild(netButton(d.enabled ? "关闭局域网" : "开启局域网", !d.enabled, async () => {
      await netAction("/api/network/enable", { enabled: !d.enabled }, d.enabled ? "局域网已关闭" : "局域网已开启");
    }));
    actions.appendChild(netButton(d.pairingActive ? "关闭配对窗口" : "允许配对窗口（120秒）", d.pairingActive, async () => {
      await netAction("/api/network/pair/window", { action: d.pairingActive ? "close" : "open", ms: 120000 },
        d.pairingActive ? "配对窗口已关闭" : "配对窗口已开启，持续 120 秒");
    }));
    actions.appendChild(netButton("配对新设备", false, () => {
      $("net-host-input").value = "";
      $("net-connect-modal").classList.remove("hidden");
    }));
    actions.appendChild(netButton("刷新发现", false, async () => {
      await netAction("/api/network/discover", {}, "已发送发现广播");
    }));
    actions.appendChild(netButton("修改名称", false, () => {
      $("net-rename-input").value = d.name || "";
      $("net-rename-modal").classList.remove("hidden");
    }));
    actions.appendChild(netButton(d.compatPlaintext ? "关闭明文兼容" : "开启明文兼容（不推荐）", false, async () => {
      await netAction("/api/network/settings", { compatPlaintext: !d.compatPlaintext },
        d.compatPlaintext ? "已关闭明文兼容" : "已开启明文兼容（请尽快关闭）");
    }));
    main.appendChild(actions);
    box.appendChild(main);

    const disc = d.discovered || [];
    box.appendChild(netEl("div", "net-section-title", "发现到的设备（" + disc.length + "）"));
    if (!disc.length) {
      box.appendChild(netEl("div", "plugin-empty", "未发现设备。请确保对方也开启了 PadDesk 局域网并在同一 Wi-Fi 下。"));
    }
    disc.forEach((dp) => {
      const card = netEl("div", "plugin-card");
      const h = netEl("div", "plugin-head");
      h.appendChild(netEl("div", "plugin-name", dp.name || dp.peerId));
      const bs = netEl("div", "plugin-actions");
      bs.style.marginTop = "0";
      bs.appendChild(netEl("span", "net-badge " + (dp.online ? "ok" : ""), dp.online ? "在线" : "离线"));
      bs.appendChild(netEl("span", "net-badge " + (dp.pairing ? "warn" : ""), dp.pairing ? "可配对" : "未开配对窗口"));
      if (dp.trusted) bs.appendChild(netEl("span", "net-badge ok", "已信任"));
      h.appendChild(bs);
      card.appendChild(h);
      card.appendChild(netEl("div", "plugin-meta",
        "设备 ID：" + dp.peerId + "\n地址：" + dp.host + ":" + dp.port + "\n能力：" + netCapNames(dp.capabilities)));
      const acts = netEl("div", "net-actions");
      if (!dp.trusted) {
        acts.appendChild(netButton("发起配对", true, () => startPairWithHost(dp.host, dp.port)));
      }
      if (dp.trusted) {
        acts.appendChild(netButton("连接", true, async () => {
          await netAction("/api/network/peer/connect", { peerId: dp.peerId }, "正在连接…");
        }));
      }
      card.appendChild(acts);
      box.appendChild(card);
    });

    const peers = d.peers || [];
    box.appendChild(netEl("div", "net-section-title", "已配对设备（" + peers.length + "）"));
    if (!peers.length) {
      box.appendChild(netEl("div", "plugin-empty", "还没有已配对设备。开启配对窗口后，在另一台设备上输入本机地址和 PIN 即可配对。"));
    }
    peers.forEach((p) => {
      const card = netEl("div", "plugin-card");
      const h = netEl("div", "plugin-head");
      h.appendChild(netEl("div", "plugin-name", (p.name || p.peerId)));
      const bs = netEl("div", "plugin-actions");
      bs.style.marginTop = "0";
      if (p.revoked) bs.appendChild(netEl("span", "net-badge danger", "已撤销"));
      else if (p.connected) bs.appendChild(netEl("span", "net-badge ok", "已连接"));
      else bs.appendChild(netEl("span", "net-badge", "未连接"));
      h.appendChild(bs);
      card.appendChild(h);
      card.appendChild(netEl("div", "plugin-meta",
        "设备 ID：" + p.peerId + "\n" +
        "公钥指纹：" + (p.fingerprint || "") + "\n" +
        "地址：" + ((p.host || "") ? p.host + (p.port > 0 ? ":" + p.port : "") : "未知") + "\n" +
        "能力：" + netCapNames(p.capabilities)));
      const acts = netEl("div", "net-actions");
      if (!p.revoked) {
        if (p.connected) {
          acts.appendChild(netButton("断开", false, async () => {
            await netAction("/api/network/peer/disconnect", { peerId: p.peerId }, "已断开");
          }));
        } else {
          acts.appendChild(netButton("连接", true, async () => {
            await netAction("/api/network/peer/connect", { peerId: p.peerId }, "正在连接…");
          }));
        }
        acts.appendChild(netButton("RPC 测试", false, () => testPeerRpc(p.peerId)));
        acts.appendChild(netButton("撤销信任", false, async () => {
          await netAction("/api/network/peer/revoke", { peerId: p.peerId }, "已撤销信任并断开连接");
        }));
      }
      card.appendChild(acts);
      box.appendChild(card);
    });

    const sessions = d.sessions || [];
    if (sessions.length) {
      box.appendChild(netEl("div", "net-section-title", "活动会话（" + sessions.length + "）"));
      sessions.forEach((s) => {
        const card = netEl("div", "plugin-card");
        card.appendChild(netEl("div", "plugin-name", s.sessionId + " · " + s.peerId));
        card.appendChild(netEl("div", "plugin-meta",
          "方向：" + (s.client ? "本机发起" : "对端接入") + " · " + (s.tls ? "TLS 1.2" : "明文兼容") +
          "\n地址：" + (s.host || "") + ":" + s.port));
        box.appendChild(card);
      });
    }

    const streams = d.streams || [];
    if (streams.length) {
      box.appendChild(netEl("div", "net-section-title", "流通道（" + streams.length + "）"));
      streams.forEach((st) => {
        const card = netEl("div", "plugin-card");
        card.appendChild(netEl("div", "plugin-name", "流 " + st.streamId + " · " + (st.kind || "")));
        card.appendChild(netEl("div", "plugin-meta",
          "对端：" + (st.peerId || "") + "\n" +
          "已收帧：" + st.receivedFrames + " · 丢弃：" + st.droppedFrames + " · 队列：" + st.queuedFrames + "\n" +
          "暂停：" + (st.paused ? "是" : "否") + " · 拥塞：" + (st.congested ? "是" : "否")));
        const acts = netEl("div", "net-actions");
        acts.appendChild(netButton("关闭流", false, async () => {
          await netAction("/api/network/stream/close", { streamId: st.streamId }, "流已关闭");
        }));
        card.appendChild(acts);
        box.appendChild(card);
      });
    }
  }

  // ---- Display settings (0.10.0) ----

  function settingsRow(title, desc, control) {
    const row = netEl("div", "settings-row");
    const info = netEl("div", "settings-info");
    info.appendChild(netEl("div", "settings-label", title));
    if (desc) info.appendChild(netEl("div", "settings-desc", desc));
    row.appendChild(info);
    if (control) row.appendChild(control);
    return row;
  }

  function settingsToggle(checked, disabled, onChange) {
    const input = document.createElement("input");
    input.type = "checkbox";
    input.className = "settings-toggle";
    input.checked = !!checked;
    input.disabled = !!disabled;
    input.addEventListener("change", () => onChange(input.checked));
    return input;
  }

  function settingsSelect(options, value, onChange) {
    const select = document.createElement("select");
    select.className = "settings-select";
    let matched = false;
    options.forEach((opt) => {
      const o = document.createElement("option");
      o.value = String(opt.value);
      o.textContent = opt.label;
      if (Number(opt.value) === Number(value)) matched = true;
      select.appendChild(o);
    });
    if (!matched) {
      const o = document.createElement("option");
      o.value = String(value);
      o.textContent = Math.round(Number(value) / 1000) + " 秒";
      select.appendChild(o);
    }
    select.value = String(value);
    select.addEventListener("change", () => onChange(Number(select.value)));
    return select;
  }

  function renderSettings() {
    const box = $("settings-content");
    if (!box) return;
    const d = displaySettings;
    if (!d) {
      box.innerHTML = "";
      box.appendChild(netEl("div", "plugin-empty", "正在读取屏幕设置…"));
      return;
    }
    const b = d.brightness || {};
    settingsRenderedKey = [d.sleepActive, d.aodActive].join("|");
    box.innerHTML = "";

    const card = netEl("div", "plugin-card settings-card");
    const head = netEl("div", "plugin-head");
    head.appendChild(netEl("div", "plugin-name", "屏幕亮度"));
    const badges = netEl("div", "plugin-actions");
    badges.style.marginTop = "0";
    if (d.sleepActive) badges.appendChild(netEl("span", "net-badge warn", "睡眠时段中"));
    if (d.aodActive) badges.appendChild(netEl("span", "net-badge ok", "息屏显示中"));
    if (!b.canWriteSystem) badges.appendChild(netEl("span", "net-badge warn", "未授予修改系统设置"));
    head.appendChild(badges);
    card.appendChild(head);

    // 1. Manual brightness
    const brightControl = netEl("div", "settings-slider-wrap");
    const slider = document.createElement("input");
    slider.type = "range";
    slider.className = "settings-slider";
    slider.min = "0";
    slider.max = "255";
    slider.step = "1";
    slider.value = String(Number(b.level) || 0);
    const valueLabel = netEl("span", "settings-value", Math.round((Number(b.level) || 0) / 255 * 100) + "%");
    slider.addEventListener("input", () => {
      valueLabel.textContent = Math.round(Number(slider.value) / 255 * 100) + "%";
    });
    slider.addEventListener("change", () => {
      saveDisplaySettings({ brightness: Number(slider.value) });
    });
    brightControl.appendChild(slider);
    brightControl.appendChild(valueLabel);
    card.appendChild(settingsRow("手动调节", "拖动滑块调整屏幕亮度，拖动后会切换为手动模式", brightControl));

    // 2. Auto brightness
    const autoControl = netEl("div", "settings-inline");
    if (!b.hasLightSensor) {
      autoControl.appendChild(netEl("span", "settings-hint", "本机没有环境光传感器"));
    } else if (!b.canWriteSystem) {
      autoControl.appendChild(netEl("span", "settings-hint", "需要系统设置写入权限"));
      const grantBtn = netEl("button", "ghost-btn", "去授权");
      grantBtn.type = "button";
      grantBtn.addEventListener("click", async () => {
        try {
          const r = await apiPost("/api/display/write-settings", {});
          if (!r || r.ok === false) toast("无法打开授权页：" + errorMessage(r));
        } catch (err) {
          toast("无法打开授权页：" + err.message);
        }
      });
      autoControl.appendChild(grantBtn);
    }
    const autoToggle = settingsToggle(b.mode === "auto", !b.autoSupported, (checked) => {
      saveDisplaySettings({ autoBrightness: checked }, checked ? "已开启自动亮度" : "已切换为手动亮度");
    });
    autoControl.appendChild(autoToggle);
    card.appendChild(settingsRow("自动亮度", "根据环境光传感器自动调整系统亮度", autoControl));

    // 3. Screen timeout
    const timeoutValue = d.keepAwake ? -1 : Number(d.timeoutMs || 60000);
    const timeoutSelect = settingsSelect(TIMEOUT_OPTIONS, timeoutValue, (value) => {
      saveDisplaySettings({ timeoutMs: value });
    });
    card.appendChild(settingsRow("息屏时间", "无操作后自动关闭屏幕的时间；选择“永不”则保持常亮", timeoutSelect));

    // 4. Sleep mode
    const sleepControl = netEl("div", "settings-inline");
    const sleepToggle = settingsToggle(d.sleepMode, false, (checked) => {
      saveDisplaySettings({ sleepMode: checked }, checked ? "已开启睡眠模式" : "已关闭睡眠模式");
    });
    sleepControl.appendChild(sleepToggle);
    card.appendChild(settingsRow("睡眠模式", "在设定时段内自动降到最低亮度，息屏时间仍按上方设置生效", sleepControl));

    if (d.sleepMode) {
      const sleepTimes = netEl("div", "settings-inline settings-times");
      const startLabel = netEl("span", "settings-hint", "开始");
      const startInput = document.createElement("input");
      startInput.type = "time";
      startInput.className = "settings-time";
      startInput.value = d.sleepStart || "22:00";
      startInput.addEventListener("change", () => {
        if (startInput.value) saveDisplaySettings({ sleepStart: startInput.value });
      });
      const endLabel = netEl("span", "settings-hint", "结束");
      const endInput = document.createElement("input");
      endInput.type = "time";
      endInput.className = "settings-time";
      endInput.value = d.sleepEnd || "07:00";
      endInput.addEventListener("change", () => {
        if (endInput.value) saveDisplaySettings({ sleepEnd: endInput.value });
      });
      sleepTimes.appendChild(startLabel);
      sleepTimes.appendChild(startInput);
      sleepTimes.appendChild(endLabel);
      sleepTimes.appendChild(endInput);
      card.appendChild(sleepTimes);
    }

    // 5. Always-on display (simulated)
    const aodControl = netEl("div", "settings-inline");
    if (d.aod) {
      const nowBtn = netEl("button", "ghost-btn", "立即进入");
      nowBtn.type = "button";
      nowBtn.addEventListener("click", () => enterAod());
      aodControl.appendChild(nowBtn);
    }
    const aodToggle = settingsToggle(d.aod, false, (checked) => {
      saveDisplaySettings({ aod: checked }, checked ? "已开启息屏显示" : "已关闭息屏显示");
    });
    aodControl.appendChild(aodToggle);
    card.appendChild(settingsRow("息屏显示",
      "静置达到息屏时间后，以最低亮度显示黑底时钟；轻触唤醒。本机非硬件级 AOD，屏幕仍保持点亮", aodControl));

    box.appendChild(card);
    box.appendChild(netEl("div", "settings-note",
      "说明：修改系统亮度、自动亮度和息屏时间需要“修改系统设置”权限；睡眠模式与息屏显示由框架自身控制。"));
  }

  async function loadDisplaySettings(forceRender) {
    try {
      const res = await apiGet("/api/display/settings");
      if (!res || res.ok === false) return;
      displaySettings = res.result;
      if (!$("settings-view").classList.contains("hidden")) renderSettings();
    } catch (err) {
      if (forceRender && !$("settings-view").classList.contains("hidden")) {
        const box = $("settings-content");
        if (box) {
          box.innerHTML = "";
          box.appendChild(netEl("div", "plugin-empty", "读取屏幕设置失败：" + err.message));
        }
      }
    }
  }

  async function saveDisplaySettings(patch, okText) {
    try {
      const r = await apiPost("/api/display/settings", patch);
      if (!r || r.ok === false) {
        toast("设置失败：" + errorMessage(r));
        await loadDisplaySettings(true);
        return null;
      }
      displaySettings = r.result;
      if (!$("settings-view").classList.contains("hidden")) renderSettings();
      if (okText) toast(okText);
      return r.result;
    } catch (err) {
      toast("设置失败：" + err.message);
      return null;
    }
  }

  async function enterAod() {
    if (aodActive || aodEntering) return;
    if (!displaySettings || !displaySettings.aod) {
      toast("请先开启息屏显示");
      return;
    }
    aodEntering = true;
    try {
      const r = await apiPost("/api/display/settings", { aodActive: true });
      if (!r || r.ok === false) {
        toast("进入息屏显示失败：" + errorMessage(r));
        return;
      }
      displaySettings = r.result;
      aodActive = true;
      $("aod-view").classList.remove("hidden");
      tickClock();
      syncWidgetVisibility();
    } catch (err) {
      toast("进入息屏显示失败：" + err.message);
    } finally {
      aodEntering = false;
    }
  }

  async function exitAod() {
    if (!aodActive) return;
    aodActive = false;
    $("aod-view").classList.add("hidden");
    syncWidgetVisibility();
    try {
      const r = await apiPost("/api/display/settings", { aodActive: false });
      if (r && r.ok !== false) displaySettings = r.result;
      if (!$("settings-view").classList.contains("hidden")) renderSettings();
    } catch (err) {
      // ignore
    }
  }

  async function pollDisplayIdle() {
    const now = Date.now();
    if (now - lastIdlePoll < 900) return;
    lastIdlePoll = now;
    try {
      if (!displaySettings) {
        await loadDisplaySettings(false);
        return;
      }
      const r = await apiGet("/api/display/idle");
      if (!r || r.ok === false) return;
      const d = r.result;
      displaySettings.sleepActive = d.sleepActive;
      displaySettings.aod = d.aod;
      displaySettings.aodActive = d.aodActive;
      displaySettings.idleMs = d.idleMs;
      if (aodActive && !d.aodActive) {
        aodActive = false;
        $("aod-view").classList.add("hidden");
        syncWidgetVisibility();
      }
      if (d.aod && !d.aodActive && !aodActive && !aodEntering
        && !d.keepAwake && d.timeoutMs > 0 && d.idleMs >= d.timeoutMs) {
        enterAod();
      }
      if (!$("settings-view").classList.contains("hidden")) {
        const key = [d.sleepActive, d.aodActive].join("|");
        if (key !== settingsRenderedKey) {
          settingsRenderedKey = key;
          renderSettings();
        }
      }
    } catch (err) {
      // polling error is non-fatal
    }
  }

  async function openDiagnostics() {
    $("diag-view").classList.remove("hidden");
    $("diag-content").textContent = "正在读取诊断信息…";
    try {
      const d = await apiGet("/api/diagnostics");
      if (d && d.ok === false) throw new Error(errorMessage(d, "诊断失败"));
      $("diag-version").textContent = "v" + d.frameworkVersion + " · API " + d.apiLevel;
      $("diag-content").textContent = JSON.stringify(d, null, 2);
    } catch (err) {
      $("diag-content").textContent = "诊断读取失败：" + err.message;
    }
  }

  const menuBtn = $("menu-btn");
  const topMenu = $("top-menu");
  $("edit-done").addEventListener("click", exitEditMode);
  $("reset-widgets").addEventListener("click", () => {
    try { localStorage.removeItem(LAYOUT_KEY); } catch (err) {}
    renderWidgets(moduleList);
    toast("已重置小部件布局");
  });
  function closeMenu() {
    topMenu.classList.add("hidden");
  }
  menuBtn.addEventListener("click", (e) => {
    e.stopPropagation();
    topMenu.classList.toggle("hidden");
  });
  topMenu.addEventListener("click", (e) => {
    e.stopPropagation();
    if (e.target && e.target.closest && e.target.closest("button")) closeMenu();
  });
  document.addEventListener("click", () => closeMenu());

  $("back").addEventListener("click", closeModule);
  $("refresh").addEventListener("click", () => {
    loadStatus();
    loadModules();
    loadPlugins(false);
    loadNetwork(false);
    loadDisplaySettings(false);
    toast("已刷新模块列表");
  });
  $("settings-btn").addEventListener("click", () => {
    $("settings-view").classList.remove("hidden");
    renderSettings();
    loadDisplaySettings(true);
    syncWidgetVisibility();
  });
  $("settings-close").addEventListener("click", () => {
    $("settings-view").classList.add("hidden");
    syncWidgetVisibility();
  });
  $("aod-view").addEventListener("pointerdown", (e) => {
    e.preventDefault();
    exitAod();
  });
  $("network-btn").addEventListener("click", () => {
    $("network-view").classList.remove("hidden");
    lastNetworkViewJson = "";
    loadNetwork(true);
    syncWidgetVisibility();
  });
  $("network-close").addEventListener("click", () => {
    $("network-view").classList.add("hidden");
    syncWidgetVisibility();
  });
  $("net-pair-allow").addEventListener("click", () => resolveNetPair(true));
  $("net-pair-deny").addEventListener("click", () => resolveNetPair(false));
  $("net-pin-cancel").addEventListener("click", () => {
    $("net-pin-modal").classList.add("hidden");
    netPinPairId = null;
  });
  $("net-pin-ok").addEventListener("click", submitNetPin);
  $("net-connect-cancel").addEventListener("click", () => $("net-connect-modal").classList.add("hidden"));
  $("net-connect-ok").addEventListener("click", async () => {
    const raw = ($("net-host-input").value || "").trim();
    const idx = raw.lastIndexOf(":");
    if (idx <= 0) { toast("请输入 主机:端口，例如 192.168.1.20:45893"); return; }
    const host = raw.slice(0, idx).trim();
    const port = parseInt(raw.slice(idx + 1), 10);
    if (!host || !port || port < 1 || port > 65535) { toast("地址或端口无效"); return; }
    $("net-connect-modal").classList.add("hidden");
    await startPairWithHost(host, port);
  });
  $("net-rename-cancel").addEventListener("click", () => $("net-rename-modal").classList.add("hidden"));
  $("net-rename-ok").addEventListener("click", async () => {
    const name = ($("net-rename-input").value || "").trim();
    if (!name) { toast("请输入设备名称"); return; }
    $("net-rename-modal").classList.add("hidden");
    await netAction("/api/network/settings", { name }, "设备名称已更新");
  });
  $("plugins-btn").addEventListener("click", () => {
    $("plugins-view").classList.remove("hidden");
    loadPlugins(true);
    syncWidgetVisibility();
  });
  $("plugins-close").addEventListener("click", () => {
    $("plugins-view").classList.add("hidden");
    syncWidgetVisibility();
  });
  $("links-btn").addEventListener("click", () => { loadLinksView(); });
  $("links-close").addEventListener("click", () => {
    $("links-view").classList.add("hidden");
    syncWidgetVisibility();
  });
  $("link-allow").addEventListener("click", () => resolveLink(true));
  $("link-deny").addEventListener("click", () => resolveLink(false));
  $("plugin-allow").addEventListener("click", () => resolvePlugin(true));
  $("plugin-deny").addEventListener("click", () => resolvePlugin(false));
  $("diag").addEventListener("click", () => { openDiagnostics(); syncWidgetVisibility(); });
  $("diag-close").addEventListener("click", () => {
    $("diag-view").classList.add("hidden");
    syncWidgetVisibility();
  });
  $("perm-allow").addEventListener("click", () => resolvePermission(true));
  $("perm-deny").addEventListener("click", () => resolvePermission(false));

  window.addEventListener("message", (ev) => {
    const entry = findFrameEntry(ev.source);
    if (!entry) return;
    if (!entry.origin || ev.origin !== entry.origin) return;
    const d = ev.data;
    if (!d || typeof d !== "object") return;
    if (d.type === "paddesk-home") {
      if (entry.mode === "widget") openWeb(entry.item);
      else if (entry.mode === "fullscreen") closeModule();
      return;
    }
    if (d.type === "paddesk-service-register") {
      markServiceRegistered(entry.item.id, d.capability);
      return;
    }
    if (d.type === "paddesk-service-result") {
      handleServiceResult(d);
      return;
    }
    if (d.type === "paddesk-service-request") {
      handleServiceRequest(ev, entry);
      return;
    }
    if (d.type === "paddesk-rpc") {
      handleRpc(ev, entry);
    }
  });

  document.addEventListener("visibilitychange", () => {
    if (!document.hidden) {
      loadModules();
      loadDisplaySettings(true);
    }
  });

  tickClock();
  setInterval(tickClock, 1000);
  loadStatus();
  loadModules();
  loadLinkGrants();
  loadPlugins(false);
  loadNetwork(false);
  loadDisplaySettings(false);
  setInterval(loadModules, 15000);
  setInterval(() => { if (!document.hidden) loadNetwork(false); }, 2000);
  setInterval(pollDisplayIdle, 1000);
})();
