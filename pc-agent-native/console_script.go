package main

// solConsoleScript binds the Sol Atomic Console interactions (tabs, keyboard nav,
// Ctrl+K command palette, solHold long-press confirmations, live state polling,
// USB/Agent Bridge/Diagnostics/Audit rendering, and theme preferences).
const solConsoleScript = `
(function () {
  const keyMeta = document.querySelector('meta[name="sol-key"]');
  const uiKey = keyMeta ? keyMeta.getAttribute('content') || '' : '';
  const isLive = location.protocol === 'http:' || location.protocol === 'https:';
  const root = document.documentElement;
  let state = null;
  let activeTab = 'pair';
  let holdCleanups = [];
  let confirmCallback = null;
  let lastPairJson = '';
  let lastCodexUrl = '';
  const openSshQr = {};

  const $ = id => document.getElementById(id);

  function toast(msg, tone) {
    const stack = $('toasts');
    if (!stack || !msg) return;
    const el = document.createElement('div');
    el.className = 'sol-toast';
    if (tone) el.dataset.tone = tone;
    el.textContent = msg;
    stack.appendChild(el);
    while (stack.children.length > 3) stack.firstElementChild.remove();
    setTimeout(() => el.remove(), 3200);
  }

  function setPrefTheme(v) {
    if (!v) root.removeAttribute('data-theme');
    else root.setAttribute('data-theme', v);
    try { localStorage.setItem('sol-desktop-theme', v || ''); } catch {}
    const sel = $('prefTheme');
    if (sel && sel.value !== (v || '')) sel.value = v || '';
  }

  function applyStoredPrefs() {
    try {
      const t = localStorage.getItem('sol-desktop-theme') || '';
      if (t) setPrefTheme(t);
      const touch = localStorage.getItem('sol-desktop-touch') === '1';
      if (touch) root.setAttribute('data-touch', '');
      const swTouch = $('swTouch');
      if (swTouch) swTouch.setAttribute('aria-checked', String(touch));
      const red = localStorage.getItem('sol-desktop-reduce') === '1';
      if (red) root.setAttribute('data-reduce', '');
      const swRed = $('swReduce');
      if (swRed) swRed.setAttribute('aria-checked', String(red));
    } catch {}
  }

  function selectTab(name, focusTab) {
    activeTab = name;
    document.querySelectorAll('[role="tab"][data-tab]').forEach(btn => {
      const on = btn.dataset.tab === name;
      btn.setAttribute('aria-selected', String(on));
      btn.tabIndex = on ? 0 : -1;
      if (on && focusTab) btn.focus();
    });
    document.querySelectorAll('[role="tabpanel"][data-panel]').forEach(panel => {
      panel.hidden = panel.dataset.panel !== name;
    });
  }

  function openConfirm(title, body, confirmLabel, onConfirm) {
    const dlg = $('confirmDlg');
    if (!dlg) return;
    $('confirmTitle').textContent = title;
    $('confirmBody').textContent = body;
    $('confirmOk').textContent = confirmLabel || '确认执行';
    confirmCallback = onConfirm;
    if (typeof dlg.showModal === 'function') dlg.showModal();
    $('confirmCancel').focus();
  }

  async function apiState(forceRefresh) {
    if (!isLive || !uiKey) return;
    const url = forceRefresh ? '/pair-ui/api/state?refresh=1' : '/pair-ui/api/state';
    const res = await fetch(url, {
      headers: { 'X-Sol-Ui-Key': uiKey },
      cache: 'no-store',
    });
    if (!res.ok) return;
    const data = await res.json();
    if (data && data.ok) {
      state = data;
      renderState(data);
    }
  }

  async function apiAction(payload) {
    if (!isLive || !uiKey) {
      toast('当前为离线预览模式', 'danger');
      return;
    }
    try {
      const res = await fetch('/pair-ui/api/action', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'X-Sol-Ui-Key': uiKey,
        },
        body: JSON.stringify(payload),
      });
      const data = await res.json().catch(() => ({ ok: false, error: '操作失败' }));
      if (!res.ok || !data.ok) {
        toast(data.error || ('操作失败 · HTTP ' + res.status), 'danger');
        return;
      }
      state = data;
      renderState(data);
      if (data.notice) toast(data.notice);
    } catch (e) {
      toast('与本机代理通信失败，请检查服务是否运行', 'danger');
    }
  }

  function makeBadge(text, cls) {
    const s = document.createElement('span');
    s.className = 'sol-badge' + (cls ? ' ' + cls : '');
    s.textContent = text;
    return s;
  }

  function renderUsb(devices) {
    const box = $('usbList');
    if (!box) return;
    box.replaceChildren();
    if (!devices || !devices.length) {
      const empty = document.createElement('div');
      empty.className = 'sol-empty';
      empty.textContent = '暂未检测到 USB 手机。请用数据线连接已开启 USB 调试的手机，系统将自动建立反向通道并自动填入配对令牌。';
      box.appendChild(empty);
      return;
    }
    for (const d of devices) {
      const row = document.createElement('div');
      row.className = 'sol-list-row';
      const left = document.createElement('div');
      left.className = 'sol-setting-copy';
      const title = document.createElement('span');
      title.className = 'sol-setting-title';
      title.textContent = d.model || d.serial;
      const sub = document.createElement('span');
      sub.className = 'sol-caption sol-mono';
      sub.textContent = d.serial;
      left.append(title, sub);
      let label = d.state || '已连接';
      let cls = '';
      if (d.galiaisRunning && d.reversed) { label = 'PurrCat 运行中 · USB 直连就绪'; cls = 'ok'; }
      else if (d.galiaisInstalled && d.reversed) { label = '已安装 PurrCat · 通道就绪'; cls = 'ok'; }
      else if (d.reversed) { label = 'USB 通道已建立'; cls = 'ok'; }
      row.append(left, makeBadge(label, cls));
      box.appendChild(row);
    }
  }

  function renderBridge(bridge) {
    if (!bridge) return;
    const cb = bridge.codexBridge || {};
    const status = $('codexBridgeStatus');
    const detail = $('codexBridgeDetail');
    const qrBox = $('codexQrWrap');
    const urlPre = $('codexConnectUrl');
    const stopBtn = $('btnStopCodex');
    if (status) {
      status.className = 'sol-badge ' + (cb.running ? 'ok' : '');
      status.textContent = cb.running ? ('运行中 · ' + (cb.mode === 'usb' ? 'USB' : '局域网') + ' :' + cb.port) : '未启动';
    }
    if (stopBtn) stopBtn.hidden = !cb.running;
    if (detail) {
      if (cb.running) {
        detail.textContent = 'PID ' + cb.pid + ' · ' + (cb.listenUrl || '') + (cb.usbReversed ? ' · adb reverse 已建立' : '');
      } else if (cb.error) {
        detail.textContent = cb.error;
      } else {
        detail.textContent = '启动后直接生成 PurrCat 可扫码的 Codex WebSocket 直连二维码，绕开网页配对限制。';
      }
    }
    if (qrBox && urlPre) {
      if (cb.running && cb.connectUrl) {
        qrBox.hidden = false;
        urlPre.textContent = cb.connectUrl;
        if (cb.connectUrl !== lastCodexUrl) {
          lastCodexUrl = cb.connectUrl;
          const svgHost = $('codexQrSvg');
          if (svgHost) svgHost.innerHTML = cb.qrSvg || '';
        }
      } else {
        qrBox.hidden = true;
        lastCodexUrl = '';
      }
    }
    const logsWrap = $('codexLogsWrap');
    const logsPre = $('codexLogs');
    if (logsWrap && logsPre) {
      if (cb.logs && cb.logs.length) {
        logsWrap.hidden = false;
        logsPre.textContent = cb.logs.join('\n');
      } else {
        logsWrap.hidden = true;
      }
    }

    const list = $('agentCliList');
    if (!list) return;
    list.replaceChildren();
    for (const ag of (bridge.agents || [])) {
      const card = document.createElement('div');
      card.className = 'sol-inset';
      card.style.display = 'flex';
      card.style.flexDirection = 'column';
      card.style.gap = '8px';

      const head = document.createElement('div');
      head.className = 'sol-row';
      const titleWrap = document.createElement('div');
      titleWrap.className = 'sol-setting-copy';
      const t = document.createElement('span');
      t.className = 'sol-setting-title';
      t.textContent = ag.name;
      const sub = document.createElement('span');
      sub.className = 'sol-caption sol-mono';
      sub.textContent = ag.installed ? (ag.version || ag.binary) : '未检测到本机可执行文件';
      titleWrap.append(t, sub);
      head.append(titleWrap, makeBadge(ag.installed ? '已安装' : '未安装', ag.installed ? 'ok' : ''));
      card.appendChild(head);

      if (ag.installed && ag.sshUri) {
        const uriId = 'ssh-uri-' + ag.id;
        const msgId = 'ssh-msg-' + ag.id;
        const pre = document.createElement('pre');
        pre.className = 'sol-code';
        pre.tabIndex = 0;
        pre.id = uriId;
        pre.textContent = ag.sshUri;
        const act = document.createElement('div');
        act.className = 'sol-row';
        const copyBtn = document.createElement('button');
        copyBtn.type = 'button';
        copyBtn.className = 'sol-btn sm';
        copyBtn.dataset.copy = uriId;
        copyBtn.setAttribute('aria-describedby', msgId);
        copyBtn.textContent = '复制 SSH 扫码链接';
        act.append(copyBtn);
        let qrWrap = null;
        if (ag.sshQrSvg) {
          const qrBtn = document.createElement('button');
          qrBtn.type = 'button';
          qrBtn.className = 'sol-btn sm tonal';
          const isOpen = !!openSshQr[ag.id];
          qrBtn.textContent = isOpen ? '收起二维码' : '显示 SSH 二维码';
          qrWrap = document.createElement('div');
          qrWrap.className = 'sol-qr-box';
          qrWrap.style.maxWidth = '210px';
          qrWrap.hidden = !isOpen;
          qrWrap.innerHTML = ag.sshQrSvg;
          qrBtn.onclick = () => {
            openSshQr[ag.id] = !openSshQr[ag.id];
            qrWrap.hidden = !openSshQr[ag.id];
            qrBtn.textContent = openSshQr[ag.id] ? '收起二维码' : '显示 SSH 二维码';
          };
          act.append(qrBtn);
        }
        const live = document.createElement('span');
        live.className = 'sol-live';
        live.id = msgId;
        live.setAttribute('aria-live', 'polite');
        act.append(live);
        card.append(pre, act);
        if (qrWrap) card.append(qrWrap);
      }
      list.appendChild(card);
    }
    bindSolClipboard(document, () => navigator.clipboard, list);
  }

  function renderLegacy(leg) {
    const badge = $('legacyBadge');
    const summary = $('legacySummary');
    const list = $('legacyList');
    const actions = $('legacyActions');
    const sysBox = $('legacySysBox');
    const sysCmd = $('legacySysCmd');
    if (!badge || !summary || !list) return;
    if (!leg || leg.clean) {
      badge.className = 'sol-badge ok';
      badge.textContent = '已清理干净';
      summary.textContent = '未检测到旧版 Solbraid / Galiais 软件包、自启服务或残留目录。';
      list.replaceChildren();
      if (actions) actions.hidden = true;
      if (sysBox) sysBox.hidden = true;
      return;
    }
    const userItems = leg.userItems || [];
    const sysItems = leg.systemItems || [];
    const pkgs = leg.legacyPackages || [];
    badge.className = 'sol-badge accent';
    badge.textContent = '发现 ' + (userItems.length + pkgs.length + (pkgs.length ? 0 : sysItems.length)) + ' 项残留';
    summary.textContent = pkgs.length
      ? '检测到旧版系统软件包仍安装在系统中；用户级残留可直接一键清理，旧版软件包建议通过下方命令或安装新版 .deb 自动卸载。'
      : '检测到旧版用户级配置文件或自启项，可一键安全清理（不影响当前 PurrCat 配对与证书）。';
    list.replaceChildren();
    for (const p of pkgs) {
      const row = document.createElement('div');
      row.className = 'sol-list-row';
      const l = document.createElement('span');
      l.className = 'sol-setting-title sol-mono';
      l.textContent = p;
      row.append(l, makeBadge('旧版 DEB 软件包', 'danger'));
      list.appendChild(row);
    }
    for (const u of userItems) {
      const row = document.createElement('div');
      row.className = 'sol-list-row';
      const l = document.createElement('span');
      l.className = 'sol-caption sol-mono';
      l.textContent = u;
      row.append(l, makeBadge('用户级可清理', 'accent'));
      list.appendChild(row);
    }
    if (!pkgs.length) {
      for (const s of sysItems) {
        const row = document.createElement('div');
        row.className = 'sol-list-row';
        const l = document.createElement('span');
        l.className = 'sol-caption sol-mono';
        l.textContent = s;
        row.append(l, makeBadge('系统级残留', 'danger'));
        list.appendChild(row);
      }
    }
    if (actions) actions.hidden = userItems.length === 0;
    if (sysBox && sysCmd) {
      if (leg.systemCleanCommand) {
        sysBox.hidden = false;
        sysCmd.textContent = leg.systemCleanCommand;
      } else {
        sysBox.hidden = true;
      }
    }
  }

  function renderDiagnostics(diag) {
    if (!diag) return;
    const summary = $('diagSummary');
    if (summary) {
      summary.textContent = '会话：' + (diag.sessionType || 'linux').toUpperCase() + (diag.desktopEnv ? ' · ' + diag.desktopEnv : '');
    }
    const list = $('diagList');
    if (list) {
      list.replaceChildren();
      for (const item of (diag.items || [])) {
        const row = document.createElement('div');
        row.className = 'sol-list-row';
        const left = document.createElement('div');
        left.className = 'sol-setting-copy';
        const title = document.createElement('span');
        title.className = 'sol-setting-title';
        title.textContent = item.label + ' · ' + item.category;
        const sub = document.createElement('span');
        sub.className = 'sol-caption';
        sub.textContent = item.detail;
        left.append(title, sub);
        const cls = item.status === 'ok' ? 'ok' : (item.status === 'missing' ? 'danger' : 'accent');
        const txt = item.status === 'ok' ? '已就绪' : (item.status === 'missing' ? '缺少依赖' : '建议安装');
        row.append(left, makeBadge(txt, cls));
        list.appendChild(row);
      }
    }
    const fixBox = $('diagFixBox');
    const fixCmd = $('diagInstallCmd');
    if (fixBox && fixCmd) {
      if (diag.installCommand) {
        fixBox.hidden = false;
        fixCmd.textContent = diag.installCommand;
      } else {
        fixBox.hidden = true;
      }
    }
  }

  function renderAudit(items) {
    const list = $('auditList');
    if (!list) return;
    const q = (($('auditFilter') && $('auditFilter').value) || '').trim().toLowerCase();
    const filtered = (items || []).filter(it => {
      if (!q) return true;
      return JSON.stringify(it).toLowerCase().includes(q);
    });
    list.replaceChildren();
    if (!filtered.length) {
      const empty = document.createElement('div');
      empty.className = 'sol-empty';
      empty.textContent = q ? '没有匹配的审计记录。' : '暂无操作审计记录。';
      list.appendChild(empty);
      return;
    }
    for (const it of filtered) {
      const row = document.createElement('div');
      row.className = 'sol-list-row';
      const left = document.createElement('div');
      left.className = 'sol-setting-copy';
      const title = document.createElement('span');
      title.className = 'sol-setting-title sol-mono';
      title.textContent = it.method || 'event';
      const sub = document.createElement('span');
      sub.className = 'sol-caption';
      const ts = it.ts ? new Date(it.ts).toLocaleTimeString() : '';
      const extra = it.error ? (' · ' + it.error) : (it.ms != null ? (' · ' + it.ms + 'ms') : '');
      sub.textContent = ts + extra;
      left.append(title, sub);
      row.append(left, makeBadge(it.ok === false ? '拒绝' : '通过', it.ok === false ? 'danger' : 'ok'));
      list.appendChild(row);
    }
  }

  function renderState(d) {
    const hero = $('heroCard');
    if (hero) hero.dataset.paused = String(!!d.emergencyStopActive);
    const pill = $('phasePill');
    if (pill) {
      pill.className = 'sol-badge ' + (d.emergencyStopActive ? 'danger' : 'ok');
      const pt = $('phasePillText');
      if (pt) pt.textContent = d.phaseLabel || (d.emergencyStopActive ? '已暂停' : '运行中');
    }
    const kvAddr = $('kvAddr'); if (kvAddr) kvAddr.textContent = d.listenAddr || '';
    const kvState = $('kvState'); if (kvState) kvState.textContent = d.phaseLabel || '';
    const kvPerm = $('kvPerm'); if (kvPerm) kvPerm.textContent = d.permissionLevel || '';
    const kvAuto = $('kvAuto'); if (kvAuto) kvAuto.textContent = d.autostart ? '已开启，登录后后台运行' : '未开启';
    const kvBackend = $('kvBackend'); if (kvBackend) kvBackend.textContent = (d.backend || '') + (d.trayActive ? ' · 托盘已就绪' : '');

    if (d.token && $('token')) $('token').textContent = d.token;
    if (d.pairingJson && $('pair')) $('pair').textContent = d.pairingJson;
    if (d.pairingQrSvg && $('pairQrSvg') && d.pairingJson !== lastPairJson) {
      lastPairJson = d.pairingJson || '';
      $('pairQrSvg').innerHTML = d.pairingQrSvg;
    }

    const btnStop = $('btnHoldStop');
    if (btnStop) {
      btnStop.textContent = d.emergencyStopActive ? '按住解除急停' : '按住开启急停';
      btnStop.className = 'sol-btn ' + (d.emergencyStopActive ? 'solid' : 'danger');
    }

    const swUsb = $('swUsbAutoPair');
    if (swUsb) swUsb.setAttribute('aria-checked', String(!!d.usbAutoPair));
    const swAuto = $('swAutostart');
    if (swAuto) swAuto.setAttribute('aria-checked', String(!!d.autostart));

    document.querySelectorAll('[data-perm]').forEach(btn => {
      btn.setAttribute('aria-selected', String(btn.dataset.perm === d.permissionLevel));
    });

    renderUsb(d.usbDevices);
    renderBridge(d.agentBridge);
    renderLegacy(d.legacy);
    renderDiagnostics(d.diagnostics);
    renderAudit(d.audit);
  }

  function bindHoldActions() {
    for (const c of holdCleanups) c();
    holdCleanups = [];
    const bindOne = (id, title, body, okLabel, action) => {
      const btn = $(id);
      if (!btn || typeof solHold !== 'function') return;
      holdCleanups.push(solHold(
        btn,
        () => id,
        () => apiAction({ action }),
        () => openConfirm(title, body, okLabel, () => apiAction({ action })),
        900
      ));
    };
    bindOne('btnHoldStop', '切换急停保护？', '开启急停后将立即拦截所有远程操控请求；解除后恢复服务。', '确认切换', 'toggle_emergency_stop');
    bindOne('btnHoldRotate', '轮换配对令牌？', '旧配对令牌将立即失效，已连接手机需要重新扫码或更新令牌。', '确认轮换', 'rotate_token');
    bindOne('btnHoldQuit', '停止电脑代理？', '将优雅关闭后台守护进程与 Codex 直连桥接，手机端将断开连接。', '确认退出', 'shutdown_agent');
  }

  const commands = [
    { label: '配对与连接', hint: '页面', run: () => selectTab('pair', true) },
    { label: '桌面 Agent 桥接（Codex / Claude / Antigravity）', hint: '页面', run: () => selectTab('bridge', true) },
    { label: '安全与设置', hint: '页面', run: () => selectTab('control', true) },
    { label: 'Linux 环境自检', hint: '页面', run: () => selectTab('diag', true) },
    { label: '审计日志', hint: '页面', run: () => selectTab('audit', true) },
    { label: '立即扫描 USB 手机', hint: '操作', run: () => apiAction({ action: 'rescan_usb' }) },
    { label: '清理旧版 Solbraid / Galiais 残留', hint: '清理', run: () => { selectTab('control'); apiAction({ action: 'cleanup_legacy' }); } },
    { label: '启动 Codex 局域网直连桥接', hint: '桥接', run: () => { selectTab('bridge'); apiAction({ action: 'start_codex_bridge', mode: 'lan', port: 4500 }); } },
    { label: '启动 Codex USB 直连桥接', hint: '桥接', run: () => { selectTab('bridge'); apiAction({ action: 'start_codex_bridge', mode: 'usb', port: 4500 }); } },
    { label: '测试 Linux 系统通知', hint: 'S1', run: () => apiAction({ action: 'test_notification' }) },
    { label: '切换深色外观', hint: '外观', run: () => setPrefTheme('dark') },
    { label: '切换浅色外观', hint: '外观', run: () => setPrefTheme('light') },
    { label: '切换高对比度', hint: '无障碍', run: () => setPrefTheme('contrast') },
  ];

  function openPalette() {
    const dlg = $('cmdDlg');
    const inp = $('cmdInput');
    const list = $('cmdList');
    if (!dlg || !inp || !list) return;
    const render = () => {
      const q = inp.value.trim().toLowerCase();
      list.replaceChildren();
      for (const c of commands.filter(x => !q || x.label.toLowerCase().includes(q) || x.hint.toLowerCase().includes(q))) {
        const b = document.createElement('button');
        b.type = 'button';
        b.className = 'sol-btn sol-cmd-item';
        const l = document.createElement('span'); l.textContent = c.label;
        const r = document.createElement('span'); r.className = 'sol-kbd'; r.textContent = c.hint;
        b.append(l, r);
        b.onclick = () => { dlg.close(); c.run(); };
        list.appendChild(b);
      }
    };
    inp.value = '';
    inp.oninput = render;
    render();
    if (typeof dlg.showModal === 'function') dlg.showModal();
    inp.focus();
  }

  function init() {
    applyStoredPrefs();
    bindSolClipboard(document);
    bindHoldActions();

    const tabs = [...document.querySelectorAll('[role="tab"][data-tab]')];
    tabs.forEach((btn, i) => {
      btn.onclick = () => selectTab(btn.dataset.tab, false);
      btn.onkeydown = e => {
        const d = ({ ArrowLeft: -1, ArrowUp: -1, ArrowRight: 1, ArrowDown: 1 })[e.key];
        if (!d) return;
        e.preventDefault();
        const next = tabs[(i + d + tabs.length) % tabs.length];
        selectTab(next.dataset.tab, true);
      };
    });

    $('btnCmdOpen')?.addEventListener('click', openPalette);
    $('cmdClose')?.addEventListener('click', () => $('cmdDlg')?.close());
    $('cmdDlg')?.addEventListener('keydown', e => {
      if (typeof solNavigate === 'function') solNavigate($('cmdList'), e, 'button');
    });

    $('confirmCancel')?.addEventListener('click', () => { confirmCallback = null; $('confirmDlg')?.close(); });
    $('confirmOk')?.addEventListener('click', () => {
      const fn = confirmCallback;
      confirmCallback = null;
      $('confirmDlg')?.close();
      if (fn) fn();
    });

    $('btnRescanUsb')?.addEventListener('click', () => apiAction({ action: 'rescan_usb' }));
    $('btnRefreshState')?.addEventListener('click', () => apiState(true).then(() => toast('已刷新状态')));
    $('btnCleanupLegacy')?.addEventListener('click', () => apiAction({ action: 'cleanup_legacy' }));
    $('swUsbAutoPair')?.addEventListener('click', e => {
      const next = e.currentTarget.getAttribute('aria-checked') !== 'true';
      apiAction({ action: 'toggle_usb_autopair', enable: next });
    });
    $('swAutostart')?.addEventListener('click', e => {
      const next = e.currentTarget.getAttribute('aria-checked') !== 'true';
      apiAction({ action: 'toggle_autostart', enable: next });
    });
    document.querySelectorAll('[data-perm]').forEach(btn => {
      btn.addEventListener('click', () => apiAction({ action: 'set_permission', value: btn.dataset.perm }));
    });
    $('btnStartCodexLan')?.addEventListener('click', () => {
      const port = parseInt(($('codexPort') && $('codexPort').value) || '4500', 10) || 4500;
      apiAction({ action: 'start_codex_bridge', mode: 'lan', port });
    });
    $('btnStartCodexUsb')?.addEventListener('click', () => {
      const port = parseInt(($('codexPort') && $('codexPort').value) || '4500', 10) || 4500;
      apiAction({ action: 'start_codex_bridge', mode: 'usb', port });
    });
    $('btnStopCodex')?.addEventListener('click', () => apiAction({ action: 'stop_codex_bridge' }));
    $('btnTestNotify')?.addEventListener('click', () => apiAction({ action: 'test_notification' }));
    $('btnOpenCfgDir')?.addEventListener('click', () => apiAction({ action: 'open_config_dir' }));
    $('auditFilter')?.addEventListener('input', () => renderAudit(state ? state.audit : []));
    $('prefTheme')?.addEventListener('change', e => setPrefTheme(e.target.value));
    $('swTouch')?.addEventListener('click', e => {
      const next = e.currentTarget.getAttribute('aria-checked') !== 'true';
      e.currentTarget.setAttribute('aria-checked', String(next));
      if (next) root.setAttribute('data-touch', ''); else root.removeAttribute('data-touch');
      try { localStorage.setItem('sol-desktop-touch', next ? '1' : '0'); } catch {}
    });
    $('swReduce')?.addEventListener('click', e => {
      const next = e.currentTarget.getAttribute('aria-checked') !== 'true';
      e.currentTarget.setAttribute('aria-checked', String(next));
      if (next) root.setAttribute('data-reduce', ''); else root.removeAttribute('data-reduce');
      try { localStorage.setItem('sol-desktop-reduce', next ? '1' : '0'); } catch {}
    });

    document.addEventListener('keydown', e => {
      if (typeof solShortcut === 'function' && solShortcut(e, 'linux') && e.key.toLowerCase() === 'k') {
        e.preventDefault();
        openPalette();
      }
    });

    if (isLive && uiKey) {
      apiState().catch(() => {});
      setInterval(() => {
        if (!document.hidden) apiState().catch(() => {});
      }, 5000);
    }
  }

  init();
})();
`
