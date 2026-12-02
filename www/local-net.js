// www/local-net.js
(function () {
  "use strict";

  const Cap = window.Capacitor;
  if (!Cap || !Cap.Plugins || !Cap.Plugins.LocalNet) return;
  if (typeof NET === "undefined" || typeof SAVE === "undefined") return;

  const LN = Cap.Plugins.LocalNet;
  const $ = (s, r = document) => r.querySelector(s);

  let active = false;
  let role = null;
  let hostStake = "fingers";
  let hostInfo = null;
  let discovering = false;
  let builtStake = null;
  const rooms = new Map();

  const originalNetSend = window.netSend;
  const originalNetClose = window.netClose;

  function setStatus(text, cls) {
    const el = $("#lnStatus");
    if (!el) return;
    el.className = "nstat " + (cls || "");
    el.innerHTML = '<span class="dot"></span><span>' + text + "</span>";
  }

  function toastSafe(cls, title, body) {
    if (typeof window.toast === "function") window.toast(cls, title, body);
  }

  function buildUI() {
    const sb = document.querySelector("#net .sb");
    if (!sb) return;

    sb.innerHTML = `
      <div class="netwrap">
        <div class="netbox">
          <h3>ЛОКАЛЬНАЯ КОМНАТА · БЕЗ ИНТЕРНЕТА</h3>
          <p>Один телефон раздаёт точку доступа Wi-Fi. Второй подключается к ней. Интернет не нужен.</p>
          <div class="netrow">
            <span class="nstat" id="lnStatus"><span class="dot"></span><span>готово</span></span>
          </div>
        </div>

        <div class="netbox">
          <h3>СОЗДАТЬ КОМНАТУ</h3>
          <div class="netrow">
            <select id="lnStake" style="background:#050a06;border:1px solid rgba(127,180,122,.24);color:var(--phos);font-family:var(--mono);font-size:10px;padding:7px">
              <option value="fingers">НА ПАЛЬЦЫ</option>
              <option value="shock">ПОД ТОКОМ</option>
            </select>
            <button class="nbtn p" id="lnHost">СОЗДАТЬ</button>
            <button class="nbtn" id="lnStopHost">ЗАКРЫТЬ</button>
          </div>
          <div id="lnRoomBox" class="nhidden" style="margin-top:12px;text-align:center">
            <div style="font-family:var(--mono);font-size:9px;letter-spacing:.3em;color:var(--phos-dim)">КОД КОМНАТЫ</div>
            <div id="lnRoomCode" style="font-family:var(--ui);font-weight:700;font-size:56px;letter-spacing:.35em;color:var(--phos-hi);text-shadow:0 0 24px rgba(127,180,122,.5)">----</div>
            <div style="font-family:var(--mono);font-size:9px;color:var(--bone-dark)">друг вводит эти цифры у себя</div>
          </div>
        </div>

        <div class="netbox">
          <h3>ПОДКЛЮЧИТЬСЯ</h3>
          <div class="netrow">
            <input id="lnCode" maxlength="4" inputmode="numeric" placeholder="код"
              style="width:110px;background:#050a06;border:1px solid rgba(127,180,122,.24);color:var(--phos-hi);font-family:var(--ui);font-size:24px;letter-spacing:.3em;text-align:center;padding:6px" />
            <button class="nbtn p" id="lnJoin">ВОЙТИ</button>
            <button class="nbtn" id="lnScan">НАЙТИ КОМНАТЫ</button>
          </div>
          <div id="lnRooms" style="margin-top:12px;display:flex;flex-direction:column;gap:6px"></div>
        </div>
      </div>
    `;

    $("#lnHost").onclick = startHost;
    $("#lnStopHost").onclick = stopHost;
    $("#lnJoin").onclick = () => joinByCode($("#lnCode").value.trim());
    $("#lnScan").onclick = () => ensureDiscovery(true);
    renderRooms();
  }

  function visibleRooms() {
    return [...rooms.values()]
      .filter((r) => !hostInfo || r.ip !== hostInfo.ip)
      .sort((a, b) => b.ts - a.ts);
  }

  function renderRooms() {
    const box = $("#lnRooms");
    if (!box) return;
    const list = visibleRooms();
    if (!list.length) {
      box.innerHTML = '<div class="tb-empty">Комнаты не найдены. Оба телефона должны быть в одной точке доступа.</div>';
      return;
    }
    box.innerHTML = "";
    list.forEach((r) => {
      const b = document.createElement("button");
      b.className = "nbtn";
      b.style.textAlign = "left";
      b.innerHTML = `<b style="color:var(--phos-hi);font-size:18px;letter-spacing:.25em">${r.room}</b>
        <span style="font-family:var(--mono);font-size:9px;color:var(--bone-dark);margin-left:10px">${r.ip}:${r.port}</span>`;
      b.onclick = () => connectRoom(r);
      box.appendChild(b);
    });
  }

  async function startHost() {
    try {
      role = "host";
      hostStake = $("#lnStake").value;
      const room = String(Math.floor(1000 + Math.random() * 9000));
      setStatus("открываем комнату…", "wait");
      hostInfo = await LN.startHost({ room, port: 47631 });
      $("#lnRoomBox").classList.remove("nhidden");
      $("#lnRoomCode").textContent = hostInfo.room;
      setStatus("ждём друга · код " + hostInfo.room, "wait");
      renderRooms();
    } catch (e) {
      setStatus("ошибка: " + (e.message || e), "err");
    }
  }

  async function stopHost() {
    try { await LN.stopAll(); } catch (e) {}
    active = false;
    role = null;
    hostInfo = null;
    const box = $("#lnRoomBox");
    if (box) box.classList.add("nhidden");
    setStatus("комната закрыта", "");
    renderRooms();
  }

  async function ensureDiscovery(forceRender) {
    if (!discovering) {
      discovering = true;
      rooms.clear();
      renderRooms();
      try {
        await LN.startDiscovery();
      } catch (e) {
        discovering = false;
        setStatus("ошибка поиска: " + (e.message || e), "err");
        return;
      }
    }
    if (forceRender) {
      setStatus("ищем комнаты…", "wait");
      renderRooms();
    }
  }

  async function joinByCode(code) {
    if (!/^\d{4}$/.test(code)) {
      toastSafe("r", "КОД", "Введите 4 цифры");
      return;
    }
    await ensureDiscovery(true);
    setStatus("ищем комнату " + code + "…", "wait");

    const deadline = Date.now() + 8000;
    while (Date.now() < deadline) {
      const found = visibleRooms().find((r) => r.room === code);
      if (found) { await connectRoom(found); return; }
      await new Promise((r) => setTimeout(r, 250));
    }
    setStatus("комната " + code + " не найдена", "err");
  }

  async function connectRoom(r) {
    try {
      role = "guest";
      setStatus("подключаемся к " + r.room + "…", "wait");
      await LN.connect({ ip: r.ip, port: r.port });
    } catch (e) {
      setStatus("ошибка: " + (e.message || e), "err");
    }
  }

  LN.addListener("open", () => {
    active = true;
    discovering = false;
    LN.stopDiscovery().catch(() => {});

    NET.open = true;
    NET.role = role;
    NET.local = false;
    NET.dc = null;

    if (role === "host") {
      builtStake = hostStake;
      window.newMatch("online", hostStake, 0, "host");
      window.netPush();
    } else {
      builtStake = "fingers";
      window.newMatch("online", "fingers", 0, "guest");
      window.netSend({ t: "hello", unlocked: SAVE.unlocked });
    }
  });

  LN.addListener("message", (ev) => {
    try {
      const obj = JSON.parse(ev.data);
      if (role === "guest" && obj.t === "state" && obj.s && obj.s.stake !== builtStake) {
        builtStake = obj.s.stake;
        window.netRecv(obj);
        window.rebuildScene();
        window.syncCards();
        window.renderAll();
        return;
      }
      window.netRecv(obj);
    } catch (e) {}
  });

  LN.addListener("room", (ev) => {
    rooms.set(ev.room + "@" + ev.ip, ev);
    renderRooms();
  });

  LN.addListener("close", () => {
    active = false;
    NET.open = false;
    if (typeof S !== "undefined" && S && S.mode === "online" && !S.over) {
      toastSafe("r", "СВЯЗЬ ПОТЕРЯНА", "Друг отключился");
    }
    setStatus("соединение закрыто", "err");
  });

  LN.addListener("error", (ev) => {
    setStatus("ошибка: " + (ev.message || "сеть"), "err");
  });

  window.netSend = function (o) {
    if (active) {
      LN.send({ data: JSON.stringify(o) }).catch(() => {});
    } else if (originalNetSend) {
      originalNetSend(o);
    }
  };

  window.netClose = function () {
    active = false;
    role = null;
    hostInfo = null;
    discovering = false;
    rooms.clear();
    LN.stopAll().catch(() => {});
    if (originalNetClose) originalNetClose();
  };

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", buildUI);
  } else {
    buildUI();
  }
})();