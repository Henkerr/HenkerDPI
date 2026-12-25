/* Shared HenkerDPI web bridge + settings panel.
   Every theme page includes this. Live data comes from the engine via
   window.pywebview.api (real) or a localStorage-backed mock (browser preview).
   The real api is chosen PER CALL, so it works even though pywebview injects
   window.pywebview.api slightly after this script loads. */
(function () {
  "use strict";

  // ---- mock engine for plain-browser preview (persists across navigation) ----
  const mock = (function () {
    const load = () => { try { return JSON.parse(localStorage.getItem("hdpi_mock")) || {}; } catch (e) { return {}; } };
    const save = () => { try { localStorage.setItem("hdpi_mock", JSON.stringify(s)); } catch (e) {} };
    const s = Object.assign({
      running: false, bypassed: 0, passed: 0, started: 0, mode: "all",
      dns: "cloudflare", dns_name: "Cloudflare", dns_ip: "1.1.1.1", dns_enabled: true, autostart: false, theme: "mevcut",
      version: "önizleme", look: "dark", methods: ["tlsrec", "tlsrec+split", "split:sni", "split:record", "disorder"],
      method: "", method_now: "tlsrec", measuring: false, groups: ["discord", "social", "video", "ai", "wiki", "media", "dev", "vpn"], own_sites: [],
    }, load());
    const NAME = { cloudflare: "Cloudflare", google: "Google", quad9: "Quad9" };
    const IP = { cloudflare: "1.1.1.1", google: "8.8.8.8", quad9: "9.9.9.9" };
    let timer = null, events = [];
    const DOMAINS = ["discord.com", "gateway.discord.gg", "cdn.discordapp.com", "media.discordapp.net",
      "youtube.com", "i.ytimg.com", "googlevideo.com", "x.com", "twimg.com", "instagram.com",
      "cdninstagram.com", "whatsapp.net", "open.spotify.com", "reddit.com"];
    // Server IPs for mock "engel" (QUIC refused) events — the real engine logs
    // the destination address of each refused QUIC Initial.
    const IPS = ["162.159.135.234", "142.250.187.14", "31.13.72.36", "104.16.248.249", "35.186.224.25"];
    const stamp = () => { const d = new Date(), p = n => String(n).padStart(2, "0"); return p(d.getHours()) + ":" + p(d.getMinutes()) + ":" + p(d.getSeconds()); };
    const tick = () => {
      s.bypassed += 3 + Math.floor(Math.random() * 11);
      const r = Math.random();
      if (r < 0.28) events.push({ t: stamp(), host: IPS[Math.floor(Math.random() * IPS.length)], act: "block" });
      else events.push({ t: stamp(), host: DOMAINS[Math.floor(Math.random() * DOMAINS.length)], act: r < 0.84 ? "bypass" : r < 0.94 ? "pass" : "fail" });
      if (events.length > 80) events.shift();
      save();
    };
    if (s.running) timer = setInterval(tick, 850);
    return {
      get_state() { const up = s.running ? Math.floor((Date.now() - s.started) / 1000) : 0; return Promise.resolve(Object.assign({}, s, { uptime: up })); },
      toggle() { s.running = !s.running; if (s.running) { s.started = Date.now(); s.bypassed = 0; events = [{ t: stamp(), host: s.method_now, act: "method" }]; timer = setInterval(tick, 850); } else { clearInterval(timer); } save(); return Promise.resolve(); },
      set_mode(m) { s.mode = m; save(); return Promise.resolve(); },
      set_dns(d) { s.dns = d; s.dns_name = NAME[d] || "Cloudflare"; s.dns_ip = IP[d] || "1.1.1.1"; save(); return Promise.resolve(); },
      set_dns_enabled(b) { s.dns_enabled = !!b; save(); return Promise.resolve(); },
      set_autostart(b) { s.autostart = !!b; save(); return Promise.resolve(); },
      set_autostart_engine(b) { s.autostart_engine = !!b; save(); return Promise.resolve(); },
      set_theme(t) { s.theme = t; save(); return Promise.resolve(); },
      get_log(n) { return Promise.resolve(s.running ? events.slice(-(n || 20)).reverse() : []); },
      clear_log() { events = []; return Promise.resolve(); },
      set_look(l) { s.look = l; save(); return Promise.resolve(); },
      set_method(m) { s.method = m; s.method_now = m || "tlsrec"; save(); return Promise.resolve(); },
      measure() { s.measuring = true; setTimeout(() => { s.measuring = false; }, 2500); return Promise.resolve(); },
      set_groups(g) { s.groups = g; save(); return Promise.resolve(); },
      set_own_sites(t) { s.own_sites = t.split(/[\s,;]+/).filter(x => x.includes(".")); save(); return Promise.resolve(s.own_sites); },
      get_update() { return Promise.resolve(null); },   // no update in browser preview
      apply_update() { return Promise.resolve(true); },
      check_update() { return Promise.resolve({ status: "none", version: s.version }); },
    };
  })();

  // real engine bridge if present, else the mock — resolved at call time
  const T = () => (window.pywebview && window.pywebview.api) ? window.pywebview.api : mock;
  const inWebview = () => typeof window.pywebview !== "undefined";
  function whenReady(cb) {
    if (window.pywebview && window.pywebview.api) return cb();
    if (inWebview()) return window.addEventListener("pywebviewready", cb, { once: true });
    cb(); // plain browser: mock is ready now
  }

  const DNS = [["cloudflare", "Cloudflare"], ["google", "Google"], ["quad9", "Quad9"]];

  const getState = () => Promise.resolve(T().get_state());

  // ---- visibility-aware polling (pauses in tray to save CPU) ----
  function poll(render) {
    let timer = null;
    async function tick() { if (document.hidden) return; try { const s = await getState(); dress(s.look); render(s); } catch (e) {} }
    const start = () => { if (timer) return; whenReady(() => { tick(); timer = setInterval(tick, 1000); }); };
    const stop = () => { clearInterval(timer); timer = null; };
    document.addEventListener("visibilitychange", () => (document.hidden ? stop() : start()));
    start();
    return { start, stop, tick };
  }

  // ---- look: dark unless chosen otherwise. Pages keep their own light colours
  // under :root[data-look=light]; the shared parts use the --h- ones below. ----
  const systemLight = window.matchMedia("(prefers-color-scheme: light)");
  let look = "dark";
  function dress(l) {
    look = l || "dark";
    document.documentElement.dataset.look = look === "system" ? (systemLight.matches ? "light" : "dark") : look;
  }
  systemLight.addEventListener("change", () => dress(look));
  function ensureCss() {
    if (document.getElementById("hdpiCss")) return;
    const st = document.createElement("style"); st.id = "hdpiCss";
    st.textContent = `
    :root{--h-bg:#14161b;--h-in:#0e1014;--h-line:#24262b;--h-off:#4a4f5b;--h-fg:#eceef2;--h-fg2:#9499a6;--h-fg3:#7d8290;
      --h-ctl:#1d2027;--h-ctl2:#282c35;--h-edge:#363a45;
      --h-acc:#4d8bff;--h-acc2:#74a5ff;--h-on:#04102a;--h-ok:#3ecf8e;--h-bad:#f4739a;color-scheme:dark}
    :root[data-look=light]{--h-bg:#fff;--h-in:#f4f5f7;--h-line:#dce0e6;--h-off:#868d9b;--h-fg:#14161a;--h-fg2:#5b6170;--h-fg3:#656b7a;
      --h-ctl:#fff;--h-ctl2:#eceff3;--h-edge:#c6ccd6;
      --h-acc:#1f5fd6;--h-acc2:#184fb8;--h-on:#fff;--h-ok:#0b7f43;--h-bad:#c2255c;color-scheme:light}
    /* Controls, shared by the pages and the sheets: 32 px, radius 8, one quiet surface.
       No colour transitions: WebKit can leave the old look's colour on a control after a switch.
       :focus-visible stands alone: Safari before 15.4 drops any rule that lists it. */
    :focus-visible{outline:2px solid var(--h-acc);outline-offset:2px}
    .hdpi-btn,.hdpi-ico,.hdpi-sel,.hdpi-in{-webkit-appearance:none;appearance:none;box-sizing:border-box;height:32px;margin:0;
      border:1px solid var(--h-edge);border-radius:8px;background-color:var(--h-ctl);color:var(--h-fg);
      font:500 13px/1.3 "Segoe UI",-apple-system,system-ui,sans-serif}
    .hdpi-btn,.hdpi-ico,.hdpi-sel{cursor:pointer}
    .hdpi-btn{padding:0 14px;white-space:nowrap;flex:none}
    .hdpi-btn:hover,.hdpi-ico:hover,.hdpi-sel:hover{background-color:var(--h-ctl2)}
    .hdpi-btn.go{background-color:var(--h-acc);border-color:var(--h-acc);color:var(--h-on);font-weight:600}
    .hdpi-btn.go:hover{background-color:var(--h-acc2);border-color:var(--h-acc2)}
    .hdpi-btn:disabled,.hdpi-btn.go:disabled,.hdpi-sel:disabled{background-color:transparent;border-color:var(--h-line);color:var(--h-fg3);cursor:default}
    .hdpi-ico{width:32px;padding:0;display:grid;place-items:center;flex:none;color:var(--h-fg2)}
    .hdpi-ico:hover{color:var(--h-fg)}.hdpi-ico svg{width:17px;height:17px}
    .hdpi-ico.x{border-color:transparent;background-color:transparent;font-size:14px}.hdpi-ico.x:hover{background-color:var(--h-ctl2)}
    .hdpi-sel{max-width:180px;padding:0 30px 0 12px;text-overflow:ellipsis;background-repeat:no-repeat;background-size:5px 5px;
      background-position:right 15px top 13px,right 10px top 13px;
      background-image:linear-gradient(45deg,transparent 42%,var(--h-fg2) 42%,var(--h-fg2) 68%,transparent 68%),linear-gradient(-45deg,transparent 42%,var(--h-fg2) 42%,var(--h-fg2) 68%,transparent 68%)}
    .hdpi-sel option{background:var(--h-bg);color:var(--h-fg)}
    .hdpi-in{background-color:var(--h-in);padding:0 11px;font-weight:400;user-select:text;-webkit-user-select:text}
    .hdpi-in::placeholder{color:var(--h-fg3);opacity:1}
    .hdpi-in:hover{border-color:var(--h-fg3)}.hdpi-in:focus{border-color:var(--h-acc);box-shadow:0 0 0 1px var(--h-acc);outline:none}
    .hdpi-seg{box-sizing:border-box;display:flex;gap:2px;height:32px;padding:2px;border:1px solid var(--h-edge);border-radius:8px;background:var(--h-in)}
    .hdpi-seg button{flex:1 1 auto;min-width:0;margin:0;padding:0 8px;border:none;border-radius:6px;background:transparent;color:var(--h-fg2);
      font:500 13px/1 "Segoe UI",-apple-system,system-ui,sans-serif;cursor:pointer}
    .hdpi-seg button:hover{background:var(--h-ctl2);color:var(--h-fg)}
    .hdpi-seg button.on{background:var(--h-acc);color:var(--h-on);font-weight:600}
    .hdpi-sw{width:40px;height:24px;padding:0;border:none;border-radius:99px;background:var(--h-off);position:relative;cursor:pointer;flex:none}
    .hdpi-sw.on{background:var(--h-acc)}.hdpi-sw::after{content:"";position:absolute;top:3px;left:3px;width:18px;height:18px;border-radius:50%;background:#fff;box-shadow:0 1px 2px rgba(0,0,0,.3);transition:transform .15s}
    .hdpi-sw.on::after{transform:translateX(16px)}
    .hdpi-ov{position:fixed;inset:0;z-index:9999;background:rgba(0,0,0,.55);display:none;
      font:14px/1.4 "Segoe UI",-apple-system,system-ui,sans-serif;color:var(--h-fg)}
    .hdpi-ov.open{display:block}
    .hdpi-ov *{box-sizing:border-box}
    .hdpi-sheet{position:absolute;right:0;top:34px;bottom:0;width:min(330px,92vw);background:var(--h-bg);box-shadow:0 -34px 0 var(--h-bg);
      border-left:1px solid var(--h-line);padding:6px 16px 16px;overflow:auto}
    .hdpi-sheet h3{font-size:15px;font-weight:700;display:flex;justify-content:space-between;align-items:center;margin:0 0 6px}
    .hdpi-grp{font-size:12px;font-weight:600;color:var(--h-fg3);margin:16px 0 8px}
    .hdpi-row{display:flex;align-items:center;justify-content:space-between;gap:10px;padding:10px 0;border-top:1px solid var(--h-line)}
    .hdpi-row .t{font-size:13px;font-weight:600}.hdpi-row small{display:block;font-size:11px;color:var(--h-fg3);font-weight:400}
    .hdpi-sites label{display:flex;align-items:center;gap:9px;padding:6px 0;font-size:13px;cursor:pointer}
    .hdpi-sites input{-webkit-appearance:none;appearance:none;position:relative;flex:none;width:18px;height:18px;margin:0;border:1px solid var(--h-fg3);border-radius:5px;background:var(--h-in);cursor:pointer}
    .hdpi-sites label:hover input{border-color:var(--h-acc)}.hdpi-sites input:checked{background:var(--h-acc);border-color:var(--h-acc)}
    .hdpi-sites input:checked::after{content:"";position:absolute;left:5px;top:1px;width:4px;height:9px;border:solid var(--h-on);border-width:0 2px 2px 0;transform:rotate(45deg)}
    .hdpi-sites textarea{display:block;width:100%;height:58px;resize:none;padding:7px 11px;margin:6px 0}
    .hdpi-sites small,.hdpi-note{font-size:11px;color:var(--h-fg3)}
    .hdpi-full{width:100%;border:none;padding:6px 14px 12px;display:flex;flex-direction:column;overflow:hidden}
    .hdpi-bar{display:flex;gap:6px;margin:4px 0 8px}
    .hdpi-bar .hdpi-in{flex:1;min-width:0}
    .hdpi-seg.filters{flex:none;margin:0 0 8px}
    .hdpi-lines{flex:1;overflow:auto;border:1px solid var(--h-line);border-radius:10px;background:var(--h-in);margin:0;padding:4px 0;list-style:none}
    .hdpi-lines li{display:flex;gap:8px;padding:5px 10px;font-size:12px;align-items:baseline}
    .hdpi-lines time{color:var(--h-fg3);font-variant-numeric:tabular-nums;flex:none}
    .hdpi-lines span{flex:1;min-width:0;overflow-wrap:anywhere;user-select:text;-webkit-user-select:text}
    .hdpi-lines b{flex:none;font-weight:600;font-size:11px;color:var(--h-fg2)}
    .hdpi-lines .bypass b{color:var(--h-ok)}.hdpi-lines .fail b{color:var(--h-bad)}
    .hdpi-lines .none{color:var(--h-fg2);justify-content:center;text-align:center;padding:28px 18px}
    .hdpi-note{margin:8px 2px 0}
    .hdpi-updmsg{font-size:12.5px;color:var(--h-fg2);padding:2px 0;display:none}.hdpi-updmsg .hdpi-btn{margin-top:9px}
    .hdpi-updmsg.show{display:block}.hdpi-updmsg.ok{color:var(--h-ok)}.hdpi-updmsg.err{color:var(--h-bad)}.hdpi-updmsg.new{color:inherit}`;
    document.head.appendChild(st);
  }

  // The window has room for few words, so the methods carry the phones' names on a
  // Mac; Windows' are pairs of what is faked and where the packet is cut.
  const METHOD = { "tlsrec": "Kaydı böl", "tlsrec+split": "Kaydı ve paketi böl", "split:sni": "Site adından böl",
    "split:record": "İlk bayttan böl", "disorder": "Sırayı değiştir", "none": "Gerek yok" };
  const methodName = (m) => METHOD[m] || m || "Otomatik";
  const GROUPS = [["discord", "Discord"], ["social", "Sosyal medya"], ["video", "Video ve yayın"], ["ai", "Yapay zekâ"],
    ["wiki", "Bilgi ve forum"], ["media", "Haber"], ["dev", "Geliştirici"], ["vpn", "VPN ve proxy"]];

  // ---- the log: every connection as it happens ----
  const ACT = { bypass: "Bypass", pass: "Doğrudan", fail: "Açılamadı", block: "QUIC reddedildi", method: "Yöntem" };
  let logView = null, logTimer = null, logFilter = "";
  function buildLog() {
    ensureCss();
    const ov = document.createElement("div"); ov.className = "hdpi-ov";
    ov.innerHTML = '<div class="hdpi-sheet hdpi-full" role="dialog" aria-label="Kayıtlar"><h3>Kayıtlar <button class="hdpi-ico x" aria-label="Kapat">✕</button></h3>'
      + '<div class="hdpi-bar"><input class="hdpi-in" type="search" placeholder="Site ara" aria-label="Site ara"><button class="hdpi-btn clear">Temizle</button></div>'
      + '<div class="hdpi-seg filters"><button class="on" data-act="">Tümü</button><button data-act="bypass">Bypass</button>'
      + '<button data-act="pass">Doğrudan</button><button data-act="fail">Açılamadı</button></div>'
      + '<ul class="hdpi-lines"></ul><p class="hdpi-note">Yalnızca bellekte tutulur, koruma kapanınca silinir.</p></div>';
    document.body.appendChild(ov);
    ov.addEventListener("click", (e) => {
      if (e.target.classList.contains("x")) return closeLog();
      const f = e.target.closest("[data-act]"); if (!f) return;
      logFilter = f.dataset.act;
      ov.querySelectorAll("[data-act]").forEach((b) => b.classList.toggle("on", b === f)); showLog();
    });
    ov.querySelector("input").addEventListener("input", showLog);
    ov.querySelector(".clear").addEventListener("click", async () => { await T().clear_log(); showLog(); });
    return ov;
  }
  async function showLog() {
    if (document.hidden) return;
    let lines, on;
    try { on = (await getState()).running; lines = await T().get_log(500); } catch (e) { return; }
    const find = logView.querySelector("input").value.trim().toLowerCase(), list = logView.querySelector(".hdpi-lines");
    lines = lines.filter((l) => (!logFilter || l.act === logFilter) && (!find || l.host.toLowerCase().includes(find)));
    const sel = window.getSelection();
    if (sel && !sel.isCollapsed && list.contains(sel.anchorNode)) return;      // a name is being copied
    list.replaceChildren(...lines.map((l) => {
      const li = document.createElement("li"); li.className = l.act;
      const put = (tag, text) => { const el = document.createElement(tag); el.textContent = text; li.appendChild(el); };
      put("time", l.t); put("span", (l.act === "method" ? methodName(l.host) : l.host) + (l.n > 1 ? "  ×" + l.n : "")); put("b", ACT[l.act] || l.act);
      return li;
    }));
    if (!lines.length) {
      const li = document.createElement("li"); li.className = "none";
      li.textContent = !on ? "Koruma kapalı. Açınca bağlantılar burada görünür." : find || logFilter ? "Eşleşen kayıt yok." : "Henüz bağlantı yok. Bir site aç.";
      list.appendChild(li);
    }
  }
  function openLog() { if (!logView) logView = buildLog(); logView.classList.add("open"); showLog(); clearInterval(logTimer); logTimer = setInterval(showLog, 1000); }
  function closeLog() { clearInterval(logTimer); logView.classList.remove("open"); }

  // ---- shared settings panel (injected once; the page's gear opens it) ----
  let panel = null;
  function buildPanel() {
    ensureCss();
    const ov = document.createElement("div"); ov.className = "hdpi-ov";
    const sw = (id) => '<button class="hdpi-sw" role="switch" id="' + id + '"></button>';
    const row = (id, title, sub, right) => '<div class="hdpi-row" id="' + id + '"><div class="t">' + title + (sub ? "<small>" + sub + "</small>" : "") + "</div>" + right + "</div>";
    const pick = (id, label, from) => '<select class="hdpi-sel" id="' + id + '" aria-label="' + label + '">' + from.map((o) => '<option value="' + o[0] + '">' + o[1] + "</option>").join("") + "</select>";
    ov.innerHTML = '<div class="hdpi-sheet" role="dialog" aria-label="Ayarlar"><h3>Ayarlar <button class="hdpi-ico x" aria-label="Kapat">✕</button></h3>'
      + '<div class="hdpi-grp">Görünüm</div>'
      + row("hdpiLookRow", "Tema", "", pick("hdpiLook", "Tema", [["dark", "Koyu"], ["light", "Açık"], ["system", "Bilgisayarla aynı"]]))
      + '<div class="hdpi-grp">Bağlantı</div>'
      + row("hdpiMethodRow", "Yöntem", '<span id="hdpiNow"></span>', '<select class="hdpi-sel" id="hdpiMethod" aria-label="Yöntem"></select>')
      + row("hdpiMeasureRow", "Hattı yeniden ölç", "Ağların ölçümlerini unutur", '<button class="hdpi-btn" id="hdpiMeasure">Ölç</button>')
      + row("hdpiDnsRow", "DNS", "Güvenli çözümleyici", pick("hdpiDns", "DNS", DNS))
      + row("hdpiDohRow", "Güvenli DNS", "Şifreli DNS", sw("hdpiSwDns"))
      + '<div class="hdpi-grp">Siteler</div>'
      + row("hdpiModeRow", "Bypass Modu", "", pick("hdpiMode", "Bypass Modu", [["all", "Tüm siteler"], ["selective", "Seçili siteler"]]))
      + '<div class="hdpi-sites" id="hdpiSites">' + GROUPS.map((g) => '<label><input type="checkbox" value="' + g[0] + '">' + g[1] + "</label>").join("")
      + '<textarea class="hdpi-in" id="hdpiOwn" spellcheck="false" placeholder="roblox.com, wattpad.com" aria-label="Kendi sitelerin"></textarea>'
      + '<small>Kendi sitelerin: virgülle ayır, alt adresleri de kapsar.</small></div>'
      + '<div class="hdpi-grp">Sistem</div>'
      + row("hdpiLogRow", "Kayıtlar", "Bağlantıları canlı gör", '<button class="hdpi-btn" id="hdpiLog">Aç</button>')
      + row("hdpiAutoRow", "Açılışta başlat", '<span id="hdpiAutoSub"></span>', sw("hdpiSwAuto"))
      + row("hdpiEngRow", "Korumayı da aç", "Girişte parola sorar", sw("hdpiSwEng"))
      + '<div class="hdpi-grp" id="hdpiUpdGrp">Güncelleme</div>'
      + row("hdpiUpdRow", "Sürüm", '<span id="hdpiVer">—</span>', '<button class="hdpi-btn" id="hdpiChk">Denetle</button>')
      + '<div class="hdpi-updmsg" id="hdpiUpdMsg"></div></div>';
    document.body.appendChild(ov);
    const $ = (id) => ov.querySelector("#" + id);
    const close = () => { clearInterval(panelTimer); ov.classList.remove("open"); };
    ov.addEventListener("click", (e) => { if (e.target === ov || e.target.classList.contains("x")) close(); });
    const act = (id, on, fn) => $(id).addEventListener(on, async (e) => { try { await fn(e.currentTarget); } catch (x) {} syncPanel(); });
    const flip = (id, fn) => act(id, "click", (el) => { el.classList.toggle("on"); return fn(el.classList.contains("on")); });
    act("hdpiLook", "change", (el) => { dress(el.value); return T().set_look(el.value); });
    act("hdpiMethod", "change", (el) => T().set_method(el.value));
    act("hdpiMeasure", "click", (el) => { el.disabled = true; return T().measure(); });
    act("hdpiMode", "change", (el) => T().set_mode(el.value));
    act("hdpiDns", "change", (el) => T().set_dns(el.value));
    act("hdpiSites", "change", () => T().set_groups([...ov.querySelectorAll("#hdpiSites input:checked")].map((i) => i.value)));
    act("hdpiOwn", "change", (el) => T().set_own_sites(el.value));
    flip("hdpiSwDns", (on) => T().set_dns_enabled(on));
    flip("hdpiSwAuto", (on) => T().set_autostart(on));
    flip("hdpiSwEng", (on) => T().set_autostart_engine(on));
    $("hdpiLog").addEventListener("click", () => { close(); openLog(); });
    $("hdpiChk").addEventListener("click", (e) => runUpdateCheck(e.currentTarget, $("hdpiUpdMsg")));
    return ov;
  }
  // Manual "check for updates": forces a fresh GitHub check and shows the result
  // right in the settings panel — a new version offers an install button, an
  // up-to-date line says so, a failed reach says to check the connection.
  async function runUpdateCheck(btn, msg) {
    if (btn.dataset.busy) return;
    btn.dataset.busy = "1"; btn.textContent = "Denetleniyor…";
    msg.className = "hdpi-updmsg"; msg.textContent = "";
    let r = null;
    try { r = await Promise.resolve(T().check_update ? T().check_update() : null); } catch (e) {}
    btn.textContent = "Denetle"; delete btn.dataset.busy;
    if (!r || r.status === "error") { msg.className = "hdpi-updmsg show err"; msg.textContent = "Denetlenemedi — internet bağlantını kontrol et."; return; }
    if (r.status === "none") { msg.className = "hdpi-updmsg show ok"; msg.textContent = "En son sürümü kullanıyorsun ✓"; return; }
    // available
    msg.className = "hdpi-updmsg show new";
    msg.innerHTML = "Yeni sürüm <b>" + (r.version || "") + "</b> hazır.";
    if (r.can_apply === false) {                 // source/macOS: can't swap in place
      const open = document.createElement("button"); open.className = "hdpi-btn go"; open.textContent = "Sürüm sayfasını aç";
      open.addEventListener("click", () => { try { window.open(r.notes_url || "https://github.com/Henkerr/HenkerDPI/releases/latest", "_blank"); } catch (e) {} });
      msg.appendChild(document.createElement("br")); msg.appendChild(open); return;
    }
    const go = document.createElement("button"); go.className = "hdpi-btn go"; go.textContent = "Güncelle";
    go.addEventListener("click", async () => { if (go.disabled) return; go.disabled = true; go.textContent = "İndiriliyor…"; try { await (T().apply_update ? T().apply_update() : null); } catch (e) {} });
    msg.appendChild(document.createElement("br")); msg.appendChild(go);
  }
  async function syncPanel() {
    if (!panel) return; const s = await getState();
    const $ = (id) => panel.querySelector("#" + id), show = (id, yes) => { $(id).style.display = yes ? "" : "none"; };
    const flag = (id, on) => { $(id).classList.toggle("on", !!on); $(id).setAttribute("aria-checked", on ? "true" : "false"); };
    // Not under the user's hands: an open list or a half-typed name stays as it is.
    const set = (id, v) => { if (document.activeElement !== $(id)) $(id).value = v; };
    const m = $("hdpiMethod");
    if (!m.options.length) ["", ...(s.methods || [])].forEach((x) => m.add(new Option(methodName(x), x)));
    set("hdpiLook", s.look || "dark"); set("hdpiMethod", s.method || ""); set("hdpiMode", s.mode); set("hdpiDns", s.dns);
    $("hdpiNow").textContent = s.method ? "Her ağda bu kullanılır" : s.measuring ? "Ölçülüyor…"
      : s.running ? "Kullanılan: " + methodName(s.method_now) : "Her ağda işe yarayanı bulur";
    show("hdpiMeasureRow", !s.method); $("hdpiMeasure").disabled = !s.running || !!s.measuring;
    show("hdpiSites", s.mode !== "all");
    panel.querySelectorAll("#hdpiSites input").forEach((i) => { i.checked = (s.groups || []).includes(i.value); });
    set("hdpiOwn", (s.own_sites || []).join(", "));
    flag("hdpiSwDns", s.dns_enabled); flag("hdpiSwAuto", s.autostart); flag("hdpiSwEng", s.autostart_engine);
    // The Mac engine resolves over encrypted DNS itself and never touches the
    // system's, so the two DNS rows would be switches that do nothing there.
    const mac = s.platform === "mac";
    show("hdpiDnsRow", !mac); show("hdpiDohRow", !mac);
    $("hdpiAutoSub").textContent = mac ? "Mac açılınca" : "Windows ile";
    show("hdpiEngRow", mac && s.autostart);
    // Lite has no updater, so the update section goes.
    const lite = s.edition === "lite";
    show("hdpiUpdGrp", !lite); show("hdpiUpdRow", !lite); if (lite) show("hdpiUpdMsg", false);
    $("hdpiVer").textContent = s.version || "—";
  }
  let panelTimer = null;
  function openSettings() {
    if (!panel) panel = buildPanel();
    syncPanel(); panel.classList.add("open");
    clearInterval(panelTimer); panelTimer = setInterval(() => { if (!document.hidden) syncPanel().catch(() => {}); }, 1000);
  }

  // ---- frameless window chrome: custom min/close + drag strip (no OS titlebar) ----
  // Window size per page (frameless: content == window, no black surround).
  // Full edition = mevcut, Lite edition = lite. Keep in sync with ui.SIZES.
  const THEME_SIZE = { mevcut: [408, 688], lite: [380, 560] };
  // ---- live traffic graph, driven by REAL throughput (not a synthetic wave) ----
  // sample(rate) is fed the packets/sec measured each poll; idle => flat, busy => tall.
  function makeGraph(cvs, lineHex, rgb) {
    if (!cvs) return { sample() {} };
    const gx = cvs.getContext("2d"), N = 60, PUSH = 1000;
    let samples = new Array(N + 1).fill(0), peak = 1, lastT = 0;   // one extra point slides in from the right
    const fit = () => { const r = cvs.getBoundingClientRect(); cvs.width = Math.max(120, r.width | 0); cvs.height = Math.max(30, r.height | 0); };
    fit(); window.addEventListener("resize", fit);
    function draw(now) {
      const W = cvs.width, H = cvs.height, st = W / (N - 1), Y = v => H - 4 - v * (H - 9);
      let frac = lastT ? (now - lastT) / PUSH : 1; if (frac > 1) frac = 1; if (frac < 0) frac = 0;
      gx.clearRect(0, 0, W, H);
      const path = () => { for (let i = 0; i <= N; i++) { const x = (i - frac) * st, y = Y(samples[i]); i ? gx.lineTo(x, y) : gx.moveTo(x, y); } };
      gx.beginPath(); path(); gx.lineTo((N - frac) * st, H); gx.lineTo(-frac * st, H); gx.closePath();
      const g = gx.createLinearGradient(0, 0, 0, H); g.addColorStop(0, "rgba(" + rgb + ",.42)"); g.addColorStop(1, "rgba(" + rgb + ",0)");
      gx.fillStyle = g; gx.fill();
      gx.beginPath(); path(); gx.strokeStyle = lineHex; gx.lineWidth = 2; gx.stroke();
      gx.fillStyle = lineHex; gx.beginPath(); gx.arc(Math.min(W - 1, (N - frac) * st), Y(samples[N]), 2.5, 0, 7); gx.fill();
      requestAnimationFrame(draw);
    }
    requestAnimationFrame(draw);
    // one real sample per ~second (auto-scaled to a decaying peak); the draw loop glides between them
    return { sample(rate) { const now = performance.now(); if (now - lastT < PUSH - 80) return; lastT = now;
      rate = Math.max(0, rate || 0); peak = Math.max(rate, peak * 0.9, 1);
      samples.push(Math.min(1, rate / peak)); samples.shift(); } };
  }

  const api = () => (window.pywebview && window.pywebview.api) || null;
  const winMin = () => { const a = api(); if (a && a.win_minimize) a.win_minimize(); };
  const winClose = () => { const a = api(); if (a && a.win_close) a.win_close(); else if (!inWebview()) window.close(); };
  const resizeTo = (w, h) => { const a = api(); if (a && a.win_resize) a.win_resize(w, h); };

  function injectTitlebar() {
    if (document.getElementById("hdpi-tb")) return;
    ensureCss();
    const css =
      "#hdpi-tb{position:fixed;top:0;left:0;right:0;height:34px;z-index:99990;display:flex;"
      + "align-items:center;justify-content:flex-end;pointer-events:none}"
      + "#hdpi-tb .drag{position:absolute;inset:0;pointer-events:auto}"
      + "#hdpi-tb .btns{position:relative;display:flex;gap:2px;padding-right:7px;pointer-events:auto}"
      + "#hdpi-tb button{width:32px;height:24px;border:none;background:transparent;color:var(--h-fg3);"
      + "cursor:pointer;border-radius:7px;display:grid;place-items:center;transition:background .12s,color .12s}"
      + "#hdpi-tb button:hover{background:var(--h-line);color:var(--h-fg)}"
      + "#hdpi-tb button.close:hover{background:#e11d48;color:#fff}"
      + "#hdpi-tb svg{width:13px;height:13px;pointer-events:none}"
      + "#hdpi-tb .logo{position:absolute;left:9px;top:6px;width:20px;height:20px;border-radius:6px;pointer-events:none}";
    const st = document.createElement("style"); st.textContent = css; document.head.appendChild(st);
    const tb = document.createElement("div"); tb.id = "hdpi-tb";
    tb.innerHTML =
      '<div class="drag pywebview-drag-region"></div><img class="logo" src="logo.png" alt=""><div class="btns">'
      + '<button class="min" title="Küçült" aria-label="Küçült"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M5 12h14"/></svg></button>'
      + '<button class="close" title="Kapat" aria-label="Kapat"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M6 6l12 12M18 6L6 18"/></svg></button>'
      + '</div>';
    document.body.appendChild(tb);
    tb.querySelector(".min").addEventListener("click", winMin);
    tb.querySelector(".close").addEventListener("click", winClose);
  }
  // Scale a fixed-size card theme (any <figure>) DOWN to fit the window — never overflows,
  // stays pixel-faithful, and is immune to the OS display-scaling (DPI) that shrinks the viewport.
  function fitCard() {
    const fig = document.querySelector("figure");
    if (!fig) return;                       // fill/canvas themes (mevcut, arcade) handle their own size
    fig.style.transform = "none";
    const dw = fig.offsetWidth, dh = fig.offsetHeight;
    if (!dw || !dh) return;
    const availW = Math.max(220, window.innerWidth - 18);
    const availH = Math.max(220, window.innerHeight - 34 - 14);   // 34 = titlebar
    const sc = Math.min(1, availW / dw, availH / dh);
    fig.style.transformOrigin = "center center";
    fig.style.transform = sc < 0.999 ? "scale(" + sc.toFixed(4) + ")" : "none";
  }

  // ---- update banner: shown on ANY theme whenever the core reports a pending
  // release. This makes the update visible (and installable) just by opening the
  // window, independent of the unreliable Win10/11 toast-click. ----
  const getUpdate = () => Promise.resolve(T().get_update ? T().get_update() : null);
  const applyUpdate = () => Promise.resolve(T().apply_update ? T().apply_update() : false);
  function injectUpdateBanner() {
    if (document.getElementById("hdpi-upd")) return;
    const css =
      '#hdpi-upd{position:fixed;left:0;right:0;bottom:0;z-index:99995;display:none;'
      + 'align-items:center;gap:10px;padding:9px 12px;background:var(--h-bg);'
      + 'border-top:2px solid #4d8bff;font:13px/1.3 "Segoe UI",-apple-system,system-ui,sans-serif;'
      + 'color:var(--h-fg);box-shadow:0 -6px 20px rgba(0,0,0,.45)}'
      + '#hdpi-upd.show{display:flex}'
      + '#hdpi-upd .ico{width:26px;height:26px;border-radius:8px;background:rgba(77,139,255,.16);'
      + 'display:grid;place-items:center;color:#4d8bff;flex:none}#hdpi-upd .ico svg{width:15px;height:15px}'
      + '#hdpi-upd .txt{flex:1;min-width:0}#hdpi-upd .txt b{display:block;font-weight:700}'
      + '#hdpi-upd .txt small{color:var(--h-fg2)}';

    const st = document.createElement("style"); st.textContent = css; document.head.appendChild(st);
    const el = document.createElement("div"); el.id = "hdpi-upd";
    el.innerHTML = '<div class="ico"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 19V5M5 12l7-7 7 7"/></svg></div>'
      + '<div class="txt"></div><button class="hdpi-btn go">Yükle</button><button class="hdpi-ico x dismiss" title="Kapat">✕</button>';
    document.body.appendChild(el);
    const txt = el.querySelector(".txt"), go = el.querySelector(".go"), dis = el.querySelector(".dismiss");
    let dismissed = null, busy = false, curVer = null;
    dis.addEventListener("click", () => { el.classList.remove("show"); dismissed = curVer; });
    go.addEventListener("click", async () => { if (busy) return; busy = true; go.disabled = true; go.textContent = "İndiriliyor…"; try { await applyUpdate(); } catch (e) {} });
    async function check() {
      let u = null; try { u = await getUpdate(); } catch (e) { return; }
      if (!u || !u.version) { el.classList.remove("show"); return; }
      curVer = u.version;
      if (u.status === "downloading") { txt.innerHTML = "<b>Güncelleme indiriliyor…</b><small>Bittiğinde uygulama yeniden başlar</small>"; go.style.display = "none"; dis.style.display = "none"; el.classList.add("show"); return; }
      go.style.display = ""; dis.style.display = "";
      if (u.status === "failed") { txt.innerHTML = "<b>Güncelleme başarısız</b><small>Tekrar denemek için Yükle</small>"; go.textContent = "Tekrar"; go.disabled = false; busy = false; el.classList.add("show"); return; }
      if (dismissed === u.version) return;
      txt.innerHTML = "<b>Yeni sürüm " + u.version + " hazır</b><small>Yüklemek için Yükle’ye bas</small>"; go.textContent = "Yükle"; go.disabled = false; busy = false; el.classList.add("show");
    }
    whenReady(() => { check(); setInterval(() => { if (!document.hidden) check(); }, 8000); });
  }

  if (document.body) { injectTitlebar(); injectUpdateBanner(); }
  else document.addEventListener("DOMContentLoaded", () => { injectTitlebar(); injectUpdateBanner(); });
  if (document.querySelector("figure")) {
    fitCard(); window.addEventListener("resize", fitCard);
    window.addEventListener("load", fitCard); setTimeout(fitCard, 250);
  }
  // size the frameless window to this theme (real webview only; no-op in a browser)
  whenReady(function () { getState().then(function (s) { const z = THEME_SIZE[s && s.theme]; if (z) resizeTo(z[0], z[1]); }).catch(function () {}); });

  window.HDPI = {
    DNS, THEME_SIZE, getState, poll, openSettings, openLog, whenReady, makeGraph,
    winMin, winClose, resizeTo,
    getLog: (n) => Promise.resolve(T().get_log ? T().get_log(n) : []),
    toggle: () => T().toggle(), setMode: (m) => T().set_mode(m), setDns: (d) => T().set_dns(d),
    setDnsEnabled: (b) => T().set_dns_enabled(b), setAutostart: (b) => T().set_autostart(b),
    getUpdate, applyUpdate,
    checkUpdate: () => Promise.resolve(T().check_update ? T().check_update() : null),
  };
})();
