/**
 * 模拟三方企业宿主门户交互脚本（零外部依赖，原生 ES 模块）。
 * 负责加载宿主内存用户目录、挂载 AtengJobEmbed iframe 桥接会话、同步双端主题与密度、
 * 实时掩码展示短期令牌 TTL 与捕获 postMessage 桥接事件流。
 *
 * @author Ateng
 * @since 2026-12-28
 */

const TOKEN_TTL_SECONDS = 120;
const MAX_EVENT_LOGS = 60;
const STORAGE_THEME_KEY = 'ateng-host-theme';
const STORAGE_COLOR_KEY = 'ateng-host-color';
const STORAGE_DENSITY_KEY = 'ateng-host-density';
const STORAGE_SIDEBAR_KEY = 'ateng-host-sidebar';
const ALLOWED_ROUTES = new Set(['/overview', '/definitions', '/workflows', '/calendars', '/executions', '/log-search', '/nodes']);
const ROUTE_LABELS = {
  '/overview': '调度总览',
  '/definitions': '任务定义',
  '/workflows': '工作流编排',
  '/calendars': '排除日历',
  '/executions': '执行记录',
  '/log-search': '日志检索',
  '/nodes': '集群节点',
};
const HOST_VIEW_LABELS = {
  'overview-host': ['宿主业务域', '门户概览'],
  'orders-host': ['宿主业务域', '订单中心'],
  'billing-host': ['宿主业务域', '账单中心'],
};
const USER_EXPECTATIONS = {
  'platform-admin': '拥有全局 * 权限与跨工作组访问能力，可在 tenant-alpha、tenant-beta 与 global 三域间自由切换。',
  'orders-operator': '仅授权 tenant-alpha 下的 orders 工作组（读/触发/取消/读日志）；跨组访问 billing 或新建定义将返回 403。',
  'billing-viewer': '仅授权 tenant-beta 下的 billing 工作组与只读权限（ateng-job:read），控制台将自动隐藏所有写操作按钮。',
};
const TIME_FORMATTER = new Intl.DateTimeFormat('zh-CN', {
  hour12: false,
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
});

// ========== 1. DOM 引用与运行态 ==========
const shell = document.getElementById('portal-shell');
const sidebarBackdrop = document.getElementById('sidebar-backdrop');
const breadcrumbGroup = document.getElementById('breadcrumb-group');
const breadcrumbPage = document.getElementById('breadcrumb-page');
const badgeEl = document.getElementById('auth-mode-badge');
const userSelect = document.getElementById('user-select');
const tenantSelect = document.getElementById('tenant-select');
const themeSelect = document.getElementById('theme-select');
const colorSelect = document.getElementById('color-select');
const densitySelect = document.getElementById('density-select');
const sidebarSelect = document.getElementById('sidebar-select');
const statusPill = document.getElementById('status-pill');
const statusText = document.getElementById('status-text');
const frameLoading = document.getElementById('frame-loading');
const frameContainer = document.getElementById('job-frame-container');
const appearancePopover = document.getElementById('appearance-popover');
const inspectorPanel = document.getElementById('inspector-panel');
const inspectorToggleBtn = document.getElementById('btn-inspector-toggle');
const eventCountBadge = document.getElementById('event-count-badge');
const eventListEl = document.getElementById('event-log-list');
const eventEmptyEl = document.getElementById('event-empty');
const toastRegion = document.getElementById('toast-region');
const exitFullscreenBtn = document.getElementById('btn-exit-fullscreen');
const logSearchNavBtn = document.getElementById('nav-job-log-search');

const state = {
  authMode: 'spring-security',
  users: [],
  currentUserId: 'platform-admin',
  currentToken: '',
  tokenIssuedAt: 0,
  tokenExpiresAt: 0,
  tokenRevoked: false,
  currentView: 'console',
  currentRoute: readInitialRouteFromQuery(),
  eventFilter: 'all',
  events: [],
  bridge: null,
  readyOnce: false,
  mobileQuery: window.matchMedia('(max-width: 820px)'),
};

// ========== 2. 通用安全与视觉辅助 ==========
function readInitialRouteFromQuery() {
  const raw = new URLSearchParams(window.location.search).get('jobPath');
  if (!raw) return '/overview';
  const pathOnly = raw.split('?')[0];
  return ALLOWED_ROUTES.has(pathOnly) ? pathOnly : '/overview';
}

function readStorage(key, fallback) {
  try {
    return localStorage.getItem(key) || fallback;
  } catch {
    return fallback;
  }
}

function writeStorage(key, value) {
  try {
    localStorage.setItem(key, value);
  } catch {
    // 隐私模式禁用 localStorage 时忽略持久化
  }
}

/** 对短期令牌进行首尾保留脱敏，杜绝界面或事件流明文暴露完整凭证。 */
function maskToken(token) {
  if (!token) return '尚未签发';
  if (token.length <= 14) return `${token.slice(0, 4)}…${token.slice(-2)}`;
  return `${token.slice(0, 9)}…${token.slice(-5)}`;
}

function redactPayload(value) {
  if (Array.isArray(value)) return value.map(redactPayload);
  if (value && typeof value === 'object') {
    const out = {};
    for (const [k, v] of Object.entries(value)) {
      out[k] = k === 'accessToken' && typeof v === 'string' ? maskToken(v) : redactPayload(v);
    }
    return out;
  }
  return value;
}

function setStatus(text, tone = 'pending') {
  statusText.textContent = text;
  statusPill.dataset.state = tone;
}

function showToast(message, tone = 'info') {
  const el = document.createElement('div');
  el.className = 'toast';
  el.dataset.tone = tone;
  el.textContent = message;
  toastRegion.appendChild(el);
  window.setTimeout(() => el.remove(), 2800);
}

function currentUser() {
  return state.users.find((u) => u.userId === state.currentUserId) || null;
}

function applyAppearance(theme, primaryColor, density) {
  const safeTheme = theme === 'light' ? 'light' : 'dark';
  const safeDensity = density === 'compact' ? 'compact' : 'default';
  const safeColor = primaryColor || (safeTheme === 'light' ? '#0284c7' : '#22d3ee');

  document.documentElement.dataset.theme = safeTheme;
  document.documentElement.dataset.density = safeDensity;
  document.documentElement.style.setProperty('--accent', safeColor);
  const meta = document.querySelector('meta[name="color-scheme"]');
  if (meta) meta.setAttribute('content', safeTheme);

  themeSelect.value = safeTheme;
  colorSelect.value = safeColor;
  densitySelect.value = safeDensity;

  for (const btn of document.querySelectorAll('.swatch')) {
    btn.classList.toggle('is-active', btn.dataset.color === safeColor);
  }

  writeStorage(STORAGE_THEME_KEY, safeTheme);
  writeStorage(STORAGE_COLOR_KEY, safeColor);
  writeStorage(STORAGE_DENSITY_KEY, safeDensity);
  renderSnippet();
}

function pushThemeToConsole() {
  const payload = {
    theme: themeSelect.value,
    primaryColor: colorSelect.value,
    density: densitySelect.value,
    sidebar: sidebarSelect.value,
  };
  applyAppearance(payload.theme, payload.primaryColor, payload.density);
  writeStorage(STORAGE_SIDEBAR_KEY, payload.sidebar);
  renderSnippet();
  if (state.bridge) {
    state.bridge.setTheme(payload);
    recordEvent('out', 'THEME_CHANGE', payload);
  }
}

// ========== 3. 视图、导航与抽屉控制 ==========
function updateNavigationUI() {
  const inConsole = state.currentView === 'console';
  document.getElementById('view-console').hidden = !inConsole;
  for (const id of Object.keys(HOST_VIEW_LABELS)) {
    document.getElementById(`view-${id}`).hidden = state.currentView !== id;
  }

  if (inConsole) {
    breadcrumbGroup.textContent = '任务调度中心';
    breadcrumbPage.textContent = ROUTE_LABELS[state.currentRoute] || state.currentRoute;
  } else {
    const [group, page] = HOST_VIEW_LABELS[state.currentView];
    breadcrumbGroup.textContent = group;
    breadcrumbPage.textContent = page;
  }

  for (const btn of document.querySelectorAll('[data-view-target]')) {
    btn.classList.toggle('is-active', btn.dataset.viewTarget === state.currentView);
  }
  for (const btn of document.querySelectorAll('[data-job-route]')) {
    const matched = inConsole && btn.dataset.jobRoute === state.currentRoute;
    btn.classList.toggle('is-active', matched);
  }
}

function openHostView(viewId) {
  state.currentView = viewId;
  closeMobileNav();
  updateNavigationUI();
}

function navigateConsole(routePath) {
  const safePath = ALLOWED_ROUTES.has(routePath) ? routePath : '/overview';
  state.currentView = 'console';
  state.currentRoute = safePath;
  closeMobileNav();
  updateNavigationUI();
  if (state.bridge) {
    state.bridge.navigate(safePath);
    recordEvent('out', 'NAVIGATE', { path: safePath });
    setStatus(`已跳转: ${safePath}`, 'ok');
  }
}

function closeMobileNav() {
  shell.dataset.mobileNav = 'closed';
  sidebarBackdrop.hidden = true;
}

function toggleSidebar() {
  if (state.mobileQuery.matches) {
    const willOpen = shell.dataset.mobileNav !== 'open';
    shell.dataset.mobileNav = willOpen ? 'open' : 'closed';
    sidebarBackdrop.hidden = !willOpen;
  } else {
    shell.dataset.sidebar = shell.dataset.sidebar === 'collapsed' ? 'expanded' : 'collapsed';
  }
}

function setInspectorOpen(open) {
  inspectorPanel.hidden = !open;
  shell.dataset.inspector = open ? 'open' : 'closed';
  inspectorToggleBtn.setAttribute('aria-expanded', String(open));
}

function setFullscreen(enabled) {
  shell.dataset.fullscreen = enabled ? 'true' : 'false';
  exitFullscreenBtn.hidden = !enabled;
  if (enabled) {
    setInspectorOpen(false);
    showToast('已进入全屏沉浸模式，按 Esc 退出');
  }
}

// ========== 4. 令牌、账号档案与事件日志渲染 ==========
function renderProfileAndCards() {
  const user = currentUser();
  if (!user) return;

  const displayName = user.displayName || user.userId;
  document.getElementById('user-avatar').textContent = displayName.slice(0, 1);
  document.getElementById('user-display-name').textContent = displayName;
  document.getElementById('profile-user-id').textContent = user.userId;
  document.getElementById('profile-auth-mode').textContent = state.authMode;
  document.getElementById('profile-tenant-chip').textContent = tenantSelect.value;

  const groupsLabel = user.workerGroups && user.workerGroups.length > 0
    ? user.workerGroups.join(', ')
    : '不限制（全部工作组）';
  document.getElementById('profile-groups').textContent = groupsLabel;

  const authWrap = document.getElementById('profile-authorities');
  authWrap.replaceChildren();
  for (const auth of user.authorities || []) {
    const chip = document.createElement('span');
    chip.className = 'pill-tag';
    chip.textContent = auth;
    authWrap.appendChild(chip);
  }

  document.getElementById('profile-expectation').textContent =
    USER_EXPECTATIONS[user.userId] || '由宿主安全上下文映射权限与工作组数据域。';

  // 更新门户概览 KPI 与账号卡片矩阵
  document.getElementById('kpi-auth-mode').textContent = state.authMode;
  document.getElementById('kpi-tenant').textContent = tenantSelect.value;
  document.getElementById('kpi-groups').textContent = user.workerGroups?.length ? user.workerGroups.join(' / ') : '全部';

  const matrixGrid = document.getElementById('user-matrix-grid');
  matrixGrid.replaceChildren();
  for (const item of state.users) {
    const card = document.createElement('article');
    card.className = `account-card${item.userId === state.currentUserId ? ' is-current' : ''}`;

    const top = document.createElement('div');
    top.className = 'account-card-top';
    const titleWrap = document.createElement('div');
    const nameEl = document.createElement('div');
    nameEl.className = 'account-card-name';
    nameEl.textContent = item.displayName;
    const idEl = document.createElement('div');
    idEl.className = 'account-card-id';
    idEl.textContent = `${item.userId} · 默认租户 ${item.tenantId}`;
    titleWrap.append(nameEl, idEl);

    const switchBtn = document.createElement('button');
    switchBtn.type = 'button';
    switchBtn.className = item.userId === state.currentUserId ? 'action-btn action-btn-sm' : 'btn-secondary';
    switchBtn.style.height = '28px';
    switchBtn.style.padding = '0 10px';
    switchBtn.style.fontSize = '11.5px';
    switchBtn.textContent = item.userId === state.currentUserId ? '当前账号' : '切换账号';
    switchBtn.disabled = item.userId === state.currentUserId;
    switchBtn.addEventListener('click', () => switchAccount(item.userId, true));
    top.append(titleWrap, switchBtn);

    const chips = document.createElement('div');
    chips.className = 'chip-wrap';
    for (const a of item.authorities || []) {
      const tag = document.createElement('span');
      tag.className = a.startsWith('ateng-job:group:') ? 'pill-tag pill-accent' : 'pill-tag';
      tag.textContent = a;
      chips.appendChild(tag);
    }

    const desc = document.createElement('p');
    desc.className = 'muted-text';
    desc.textContent = USER_EXPECTATIONS[item.userId] || '';

    card.append(top, chips, desc);
    matrixGrid.appendChild(card);
  }
}

function updateTokenCountdown() {
  const maskedEl = document.getElementById('token-masked');
  const ttlTextEl = document.getElementById('token-ttl-text');
  const kpiTtlEl = document.getElementById('kpi-ttl');
  const fillEl = document.getElementById('token-ttl-fill');
  const chipEl = document.getElementById('token-state-chip');
  const progressBar = fillEl.parentElement;

  maskedEl.textContent = maskToken(state.currentToken);

  if (!state.tokenExpiresAt) {
    ttlTextEl.textContent = '—';
    kpiTtlEl.textContent = '—';
    fillEl.style.width = '0%';
    progressBar.setAttribute('aria-valuenow', '0');
    return;
  }

  const remainSec = Math.max(0, Math.round((state.tokenExpiresAt - Date.now()) / 1000));
  const totalSec = Math.max(1, Math.round((state.tokenExpiresAt - state.tokenIssuedAt) / 1000) || TOKEN_TTL_SECONDS);
  const ratio = state.tokenRevoked ? 0 : Math.min(100, Math.round((remainSec / totalSec) * 100));

  fillEl.style.width = `${ratio}%`;
  fillEl.classList.toggle('is-danger', state.tokenRevoked || remainSec <= 10);
  fillEl.classList.toggle('is-warn', !state.tokenRevoked && remainSec > 10 && remainSec <= 30);
  progressBar.setAttribute('aria-valuenow', String(state.tokenRevoked ? 0 : remainSec));

  if (state.tokenRevoked) {
    chipEl.dataset.state = 'revoked';
    chipEl.textContent = '已吊销 · 待续期';
    ttlTextEl.textContent = '已失效';
    kpiTtlEl.textContent = '已吊销';
  } else if (remainSec === 0) {
    chipEl.dataset.state = 'expiring';
    chipEl.textContent = '已过期';
    ttlTextEl.textContent = '0s';
    kpiTtlEl.textContent = '0s';
  } else if (remainSec <= 25) {
    chipEl.dataset.state = 'expiring';
    chipEl.textContent = '即将过期';
    ttlTextEl.textContent = `${remainSec}s`;
    kpiTtlEl.textContent = `${remainSec}s`;
  } else {
    chipEl.dataset.state = 'active';
    chipEl.textContent = '有效';
    ttlTextEl.textContent = `${remainSec}s`;
    kpiTtlEl.textContent = `${remainSec}s`;
  }
}

function recordEvent(direction, type, payload) {
  const entry = {
    id: `${Date.now()}-${Math.random().toString(16).slice(2, 6)}`,
    direction,
    type,
    time: TIME_FORMATTER.format(new Date()),
    payload: redactPayload(payload),
  };
  state.events.unshift(entry);
  if (state.events.length > MAX_EVENT_LOGS) {
    state.events.length = MAX_EVENT_LOGS;
  }
  eventCountBadge.textContent = String(state.events.length);
  renderEvents();
}

function renderEvents() {
  const filtered = state.eventFilter === 'all'
    ? state.events
    : state.events.filter((e) => e.direction === state.eventFilter);

  eventListEl.replaceChildren();
  eventEmptyEl.hidden = filtered.length > 0;

  for (const item of filtered) {
    const li = document.createElement('li');
    li.className = 'event-item';

    const details = document.createElement('details');
    const summary = document.createElement('summary');
    summary.className = 'event-summary';

    const dir = document.createElement('span');
    dir.className = 'event-dir';
    dir.dataset.dir = item.direction;
    dir.textContent = item.direction === 'in' ? '← IN' : '→ OUT';

    const type = document.createElement('span');
    type.className = 'event-type';
    type.textContent = item.type;

    const time = document.createElement('span');
    time.className = 'event-time';
    time.textContent = item.time;

    summary.append(dir, type, time);

    const pre = document.createElement('pre');
    pre.className = 'event-payload';
    pre.textContent = JSON.stringify(item.payload, null, 2);

    details.append(summary, pre);
    li.appendChild(details);
    eventListEl.appendChild(li);
  }
}

function renderSnippet() {
  const code = `const bridge = window.AtengJobEmbed.mount({
  container: document.getElementById('job-frame-container'),
  consoleUrl: '/ateng-job/',
  authMode: 'token', // ${state.authMode === 'sa-token' ? "sa-token 也支持 'cookie'" : '内存态短期令牌握手'}
  theme: '${themeSelect.value}',
  primaryColor: '${colorSelect.value}',
  density: '${densitySelect.value}',
  sidebar: '${sidebarSelect.value}', // hidden / collapsed / expanded
  tenantId: '${tenantSelect.value}',
  getAccessToken: async (reason) => {
    const resp = await fetch('/host/api/auth/token', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId: '${state.currentUserId}', ttlSeconds: ${TOKEN_TTL_SECONDS} }),
    });
    const data = await resp.json();
    return { accessToken: data.accessToken, expiresAt: data.expiresAt };
  },
  onCapabilities: (caps) => {
    document.getElementById('nav-job-log-search').hidden = !caps.logSearch;
  },
  onRouteChange: (path) => console.debug('route:', path),
});`;
  document.getElementById('snippet-code').textContent = code;
}

// ========== 5. 宿主鉴权接口 ==========
async function issueToken(userId) {
  const writeCookie = state.authMode === 'sa-token' && document.getElementById('chk-write-cookie').checked;
  const resp = await fetch('/host/api/auth/token', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ userId, ttlSeconds: TOKEN_TTL_SECONDS, writeCookie }),
  });
  if (!resp.ok) {
    const errText = await resp.text();
    throw new Error(`签发令牌失败 (${resp.status}): ${errText}`);
  }
  const data = await resp.json();
  state.currentToken = data.accessToken;
  state.tokenIssuedAt = Date.now();
  state.tokenExpiresAt = data.expiresAt || state.tokenIssuedAt + TOKEN_TTL_SECONDS * 1000;
  state.tokenRevoked = false;
  updateTokenCountdown();
  return data;
}

async function switchAccount(userId, syncTenant = true) {
  state.currentUserId = userId;
  userSelect.value = userId;
  const user = currentUser();
  try {
    const issued = await issueToken(userId);
    const nextTenant = syncTenant && user && user.tenantId ? user.tenantId : undefined;
    if (nextTenant) {
      tenantSelect.value = nextTenant;
    }
    // 随 AUTH_TOKEN 原子携带 tenantId，避免新令牌配旧 X-Tenant-Id 触发瞬态 403
    state.bridge?.setToken(issued.accessToken, issued.expiresAt, nextTenant);
    recordEvent('out', 'AUTH_TOKEN', {
      accessToken: issued.accessToken,
      expiresAt: issued.expiresAt,
      ...(nextTenant ? { tenantId: nextTenant } : {}),
      userId,
    });

    renderProfileAndCards();
    renderSnippet();
    setStatus(`已切换账号: ${user ? user.displayName : userId}`, 'ok');
    showToast(`已切换为 ${user ? user.displayName : userId}`, 'ok');
  } catch (err) {
    setStatus('切换账号失败', 'danger');
    showToast(err.message, 'danger');
  }
}

async function revokeCurrentToken() {
  if (!state.currentToken) return;
  try {
    await fetch('/host/api/auth/revoke', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ token: state.currentToken }),
    });
    state.tokenRevoked = true;
    updateTokenCountdown();
    setStatus('旧 Token 已吊销，等待静默续期', 'warn');
    showToast('旧 Token 已吊销；在控制台内触发任意请求可观察自动静默续期', 'warn');
  } catch (err) {
    showToast(`吊销失败: ${err.message}`, 'danger');
  }
}

// ========== 6. 事件绑定与启动 ==========
function setupTabs() {
  const tabs = Array.from(document.querySelectorAll('[role="tab"]'));
  const activate = (target) => {
    for (const t of tabs) {
      const active = t === target;
      t.classList.toggle('is-active', active);
      t.setAttribute('aria-selected', String(active));
      t.tabIndex = active ? 0 : -1;
      document.getElementById(t.getAttribute('aria-controls')).hidden = !active;
    }
  };
  for (const tab of tabs) {
    tab.addEventListener('click', () => activate(tab));
    tab.addEventListener('keydown', (e) => {
      const idx = tabs.indexOf(tab);
      let nextIdx = -1;
      if (e.key === 'ArrowRight') nextIdx = (idx + 1) % tabs.length;
      if (e.key === 'ArrowLeft') nextIdx = (idx - 1 + tabs.length) % tabs.length;
      if (e.key === 'Home') nextIdx = 0;
      if (e.key === 'End') nextIdx = tabs.length - 1;
      if (nextIdx >= 0) {
        e.preventDefault();
        tabs[nextIdx].focus();
        activate(tabs[nextIdx]);
      }
    });
  }
}

function setupAppearancePopoverFallback() {
  const trigger = document.getElementById('btn-appearance');
  if (!Object.hasOwn(HTMLElement.prototype, 'popover')) {
    appearancePopover.hidden = true;
    trigger.addEventListener('click', (e) => {
      e.stopPropagation();
      const willOpen = appearancePopover.hidden;
      appearancePopover.hidden = !willOpen;
      trigger.setAttribute('aria-expanded', String(willOpen));
    });
    document.addEventListener('click', (e) => {
      if (!appearancePopover.hidden && !appearancePopover.contains(e.target) && e.target !== trigger) {
        appearancePopover.hidden = true;
        trigger.setAttribute('aria-expanded', 'false');
      }
    });
  } else {
    appearancePopover.addEventListener('toggle', (e) => {
      trigger.setAttribute('aria-expanded', String(e.newState === 'open'));
    });
  }
}

function bindControls() {
  document.getElementById('btn-sidebar-toggle').addEventListener('click', toggleSidebar);
  sidebarBackdrop.addEventListener('click', closeMobileNav);
  inspectorToggleBtn.addEventListener('click', () => setInspectorOpen(inspectorPanel.hidden));
  document.getElementById('btn-inspector-close').addEventListener('click', () => setInspectorOpen(false));
  document.getElementById('btn-fullscreen').addEventListener('click', () => setFullscreen(true));
  exitFullscreenBtn.addEventListener('click', () => setFullscreen(false));

  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && shell.dataset.fullscreen === 'true') {
      setFullscreen(false);
    }
  });

  for (const btn of document.querySelectorAll('[data-view-target]')) {
    btn.addEventListener('click', () => openHostView(btn.dataset.viewTarget));
  }
  for (const btn of document.querySelectorAll('[data-job-route]')) {
    btn.addEventListener('click', () => navigateConsole(btn.dataset.jobRoute));
  }
  for (const btn of document.querySelectorAll('[data-jump-route]')) {
    btn.addEventListener('click', () => navigateConsole(btn.dataset.jumpRoute));
  }

  userSelect.addEventListener('change', () => switchAccount(userSelect.value, true));
  tenantSelect.addEventListener('change', () => {
    const nextTenant = tenantSelect.value;
    state.bridge?.setTenant(nextTenant);
    recordEvent('out', 'TENANT_CHANGE', { tenantId: nextTenant });
    renderProfileAndCards();
    renderSnippet();
    setStatus(`已切换租户: ${nextTenant}`, 'ok');
    showToast(`租户域已切换为 ${nextTenant}`, 'ok');
  });

  themeSelect.addEventListener('change', pushThemeToConsole);
  colorSelect.addEventListener('change', pushThemeToConsole);
  densitySelect.addEventListener('change', pushThemeToConsole);
  sidebarSelect.addEventListener('change', () => {
    const nextSidebar = sidebarSelect.value;
    writeStorage(STORAGE_SIDEBAR_KEY, nextSidebar);
    renderSnippet();
    if (state.bridge) {
      state.bridge.setSidebar(nextSidebar);
      recordEvent('out', 'THEME_CHANGE', { sidebar: nextSidebar });
    }
    showToast(`控制台左侧菜单已切换为: ${nextSidebar}`, 'ok');
  });

  document.getElementById('btn-theme-quick').addEventListener('click', () => {
    const nextTheme = themeSelect.value === 'dark' ? 'light' : 'dark';
    themeSelect.value = nextTheme;
    // 若用户未手动选非青/蓝主色，顺带切换默认深浅蓝以获得最佳对比度
    if (nextTheme === 'light' && colorSelect.value === '#22d3ee') {
      colorSelect.value = '#0284c7';
    } else if (nextTheme === 'dark' && colorSelect.value === '#0284c7') {
      colorSelect.value = '#22d3ee';
    }
    pushThemeToConsole();
  });

  for (const swatch of document.querySelectorAll('.swatch')) {
    swatch.addEventListener('click', () => {
      colorSelect.value = swatch.dataset.color;
      pushThemeToConsole();
    });
  }

  document.getElementById('btn-revoke').addEventListener('click', revokeCurrentToken);
  document.getElementById('btn-reissue').addEventListener('click', async () => {
    try {
      const issued = await issueToken(state.currentUserId);
      state.bridge?.setToken(issued.accessToken, issued.expiresAt);
      recordEvent('out', 'AUTH_TOKEN', { accessToken: issued.accessToken, expiresAt: issued.expiresAt, reason: 'manual' });
      setStatus('已主动换发并推送新 Token', 'ok');
      showToast('已换发新 Token', 'ok');
    } catch (err) {
      showToast(err.message, 'danger');
    }
  });

  for (const pill of document.querySelectorAll('[data-dir-filter]')) {
    pill.addEventListener('click', () => {
      state.eventFilter = pill.dataset.dirFilter;
      for (const p of document.querySelectorAll('[data-dir-filter]')) {
        p.classList.toggle('is-active', p === pill);
      }
      renderEvents();
    });
  }

  document.getElementById('btn-clear-events').addEventListener('click', () => {
    state.events = [];
    eventCountBadge.textContent = '0';
    renderEvents();
  });

  document.getElementById('btn-copy-snippet').addEventListener('click', async () => {
    try {
      await navigator.clipboard.writeText(document.getElementById('snippet-code').textContent);
      showToast('集成代码已复制', 'ok');
    } catch {
      showToast('剪贴板不可用，请手动选择复制', 'warn');
    }
  });

  setupTabs();
  setupAppearancePopoverFallback();
}

function attachMessageObserver() {
  window.addEventListener('message', (event) => {
    if (event.origin !== window.location.origin) return;
    if (!state.bridge || event.source !== state.bridge.iframe.contentWindow) return;
    const data = event.data;
    if (!data || typeof data !== 'object' || data.namespace !== 'ateng-job') return;
    recordEvent('in', data.type, data.payload || {});
  });
}

async function bootstrap() {
  const initialTheme = readStorage(STORAGE_THEME_KEY, 'dark') === 'light' ? 'light' : 'dark';
  const initialColor = readStorage(STORAGE_COLOR_KEY, initialTheme === 'light' ? '#0284c7' : '#22d3ee');
  const initialDensity = readStorage(STORAGE_DENSITY_KEY, 'default') === 'compact' ? 'compact' : 'default';
  const rawSidebar = readStorage(STORAGE_SIDEBAR_KEY, 'hidden');
  const initialSidebar = ['hidden', 'collapsed', 'expanded'].includes(rawSidebar) ? rawSidebar : 'hidden';
  sidebarSelect.value = initialSidebar;
  applyAppearance(initialTheme, initialColor, initialDensity);
  bindControls();
  attachMessageObserver();
  updateNavigationUI();

  try {
    const usersResp = await fetch('/host/api/auth/users');
    if (!usersResp.ok) throw new Error(`HTTP ${usersResp.status}`);
    const usersData = await usersResp.json();
    state.authMode = usersData.authMode || 'spring-security';
    state.users = Array.isArray(usersData.users) ? usersData.users : [];
    badgeEl.textContent = state.authMode;
    document.getElementById('cookie-option-row').hidden = state.authMode !== 'sa-token';

    userSelect.replaceChildren();
    for (const u of state.users) {
      const opt = document.createElement('option');
      opt.value = u.userId;
      opt.textContent = u.displayName;
      opt.title = `${u.displayName} (${u.userId} · ${u.tenantId})`;
      userSelect.appendChild(opt);
    }
    if (state.users.length > 0 && !state.users.some((u) => u.userId === state.currentUserId)) {
      state.currentUserId = state.users[0].userId;
    }
    userSelect.value = state.currentUserId;
    const activeUser = currentUser();
    if (activeUser && activeUser.tenantId) {
      tenantSelect.value = activeUser.tenantId;
    }
    renderProfileAndCards();
    renderSnippet();
  } catch (err) {
    badgeEl.textContent = '加载失败';
    setStatus('用户目录加载失败', 'danger');
    showToast(`无法加载模拟账号目录: ${err.message}`, 'danger');
    return;
  }

  state.bridge = window.AtengJobEmbed.mount({
    container: frameContainer,
    consoleUrl: '/ateng-job/',
    theme: themeSelect.value,
    primaryColor: colorSelect.value,
    density: densitySelect.value,
    sidebar: sidebarSelect.value,
    tenantId: tenantSelect.value,
    initialPath: state.currentRoute,
    getAccessToken: async (reason) => {
      setStatus(reason === 'refresh' ? '正在静默续期 Token…' : '正在完成 INIT 握手…', 'warn');
      const issued = await issueToken(state.currentUserId);
      const eventType = reason === 'refresh' ? 'AUTH_TOKEN' : 'INIT';
      recordEvent('out', eventType, {
        accessToken: issued.accessToken,
        expiresAt: issued.expiresAt,
        tenantId: tenantSelect.value,
        reason,
      });
      setStatus(reason === 'refresh' ? '已完成静默续期' : '已握手连接', 'ok');
      if (reason === 'refresh') {
        showToast('控制台已完成静默 Token 续期', 'ok');
      }
      return { accessToken: issued.accessToken, expiresAt: issued.expiresAt };
    },
    onReady: () => {
      state.readyOnce = true;
      frameLoading.classList.add('is-done');
      window.setTimeout(() => { frameLoading.hidden = true; }, 240);
      setStatus('控制台已就绪', 'ok');
    },
    onCapabilities: (caps) => {
      if (logSearchNavBtn) {
        logSearchNavBtn.hidden = !caps.logSearch;
      }
      if (!caps.logSearch && state.currentRoute === '/log-search') {
        navigateConsole('/overview');
      }
    },
    onRouteChange: (path) => {
      const normalized = ALLOWED_ROUTES.has(path) ? path : state.currentRoute;
      state.currentRoute = normalized;
      updateNavigationUI();
      setStatus(`路由同步: ${normalized}`, 'ok');
    },
    onAuthRefreshError: (err) => {
      setStatus('Token 续期失败', 'danger');
      showToast(`Token 续期失败: ${err?.message || err}`, 'danger');
    },
  });

  // 兜底防止异常场景下加载层永久遮挡 iframe
  window.setTimeout(() => {
    if (!state.readyOnce) {
      frameLoading.classList.add('is-done');
      frameLoading.hidden = true;
    }
  }, 5000);

  window.setInterval(updateTokenCountdown, 1000);
}

bootstrap();
