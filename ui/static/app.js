/**
 * 研墨 (YanMo) — Global Application JavaScript
 * Handles circadian theming, flow starter, search/capture modals,
 * timer system, library drawer, and page transitions.
 */

// ─── Circadian Theme ────────────────────────────────────────────
function applyCircadianTheme() {
  const hour = new Date().getHours();
  let theme;
  if (hour >= 6 && hour < 10) theme = 'morning';
  else if (hour >= 10 && hour < 17) theme = 'midday';
  else if (hour >= 17 && hour < 20) theme = 'evening';
  else theme = 'night';
  document.documentElement.setAttribute('data-theme', theme);
}

applyCircadianTheme();
setInterval(applyCircadianTheme, 60_000);

// ─── Flow Starter (index page only) ────────────────────────────
function initFlowStarter() {
  const starter = document.getElementById('flow-starter');
  const dashboard = document.getElementById('main-dashboard');
  const enterBtn = document.getElementById('enter-flow');
  if (!starter || !dashboard || !enterBtn) return;

  if (sessionStorage.getItem('flowStarted')) {
    starter.style.display = 'none';
    dashboard.style.opacity = '1';
    dashboard.style.transform = 'scale(1)';
    dashboard.style.display = '';
    return;
  }

  dashboard.style.display = 'none';
  starter.style.display = '';

  enterBtn.addEventListener('click', () => {
    starter.style.transition = 'opacity 500ms ease';
    starter.style.opacity = '0';
    setTimeout(() => {
      starter.style.display = 'none';
      dashboard.style.display = '';
      dashboard.style.opacity = '0';
      dashboard.style.transform = 'scale(0.96)';
      dashboard.style.transition = 'opacity 500ms ease, transform 500ms ease';
      requestAnimationFrame(() => {
        dashboard.style.opacity = '1';
        dashboard.style.transform = 'scale(1)';
      });
      sessionStorage.setItem('flowStarted', 'true');
    }, 500);
  });
}

// ─── Search Modal (Cmd+K / Ctrl+K) ─────────────────────────────
function toggleSearchModal() {
  const modal = document.getElementById('search-modal');
  if (!modal) return;
  const isHidden = modal.classList.toggle('hidden');
  if (!isHidden) {
    const input = modal.querySelector('input[type="search"], input[type="text"], input');
    input?.focus();
  }
}

// ─── Capture Modal (Ctrl+Shift+N) ──────────────────────────────
function toggleCaptureModal() {
  const modal = document.getElementById('capture-modal');
  if (!modal) return;
  modal.classList.toggle('hidden');
}

// ─── Keyboard Shortcuts ─────────────────────────────────────────
document.addEventListener('keydown', (e) => {
  // Cmd+K or Ctrl+K → global search
  if ((e.metaKey || e.ctrlKey) && e.key === 'k') {
    e.preventDefault();
    toggleSearchModal();
  }
  // Ctrl+Shift+N → quick capture
  if (e.ctrlKey && e.shiftKey && e.key === 'N') {
    e.preventDefault();
    toggleCaptureModal();
  }
});

// ─── Timer System ───────────────────────────────────────────────
let timerInterval = null;
let timerRemaining = 0;
let timerStartedAt = null;
let timerDurationMs = 0;

function toggleTimerMenu() {
  const menu = document.getElementById('timer-menu');
  if (!menu) return;
  menu.classList.toggle('hidden');
}

function updateTimerDisplay() {
  const el = document.getElementById('timer-text');
  if (!el) return;
  const mins = Math.floor(timerRemaining / 60);
  const secs = timerRemaining % 60;
  el.textContent = `${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}`;
}

function startCustomTimer(mins) {
  if (timerInterval) clearInterval(timerInterval);
  timerRemaining = mins * 60;
  timerDurationMs = mins * 60 * 1000;
  timerStartedAt = new Date().toISOString();
  updateTimerDisplay();

  // Hide menu after selection
  const menu = document.getElementById('timer-menu');
  if (menu) menu.classList.add('hidden');

  timerInterval = setInterval(() => {
    timerRemaining--;
    updateTimerDisplay();
    if (timerRemaining <= 0) {
      stopTimer(true);
    }
  }, 1000);
}

function stopTimer(completed = false) {
  if (timerInterval) {
    clearInterval(timerInterval);
    timerInterval = null;
  }
  const el = document.getElementById('timer-text');
  if (el) {
    el.textContent = completed ? '香尽回神' : '已掐断';
  }

  if (completed && timerStartedAt) {
    fetch('/htmx/focus-session', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        started_at: timerStartedAt,
        duration_ms: timerDurationMs,
      }),
    }).catch(() => {});
  }
  timerStartedAt = null;
  timerDurationMs = 0;
  timerRemaining = 0;
}

// Close timer menu on outside click
document.addEventListener('click', (e) => {
  const container = document.querySelector('.timer-dropdown-container');
  const menu = document.getElementById('timer-menu');
  if (container && menu && !container.contains(e.target)) {
    menu.classList.add('hidden');
  }
});

// ─── Library Drawer Toggle ──────────────────────────────────────
function toggleLibrary() {
  const drawer = document.getElementById('library-drawer');
  const desk = document.getElementById('desk-center');
  if (!drawer) return;

  const isOpen = drawer.classList.toggle('open');
  if (desk) {
    desk.style.transition = 'opacity 400ms ease';
    desk.style.opacity = isOpen ? '0.3' : '1';
  }
}

// ─── Page Transitions ───────────────────────────────────────────
document.body.style.opacity = '0';
document.body.style.transition = 'opacity 400ms ease';

window.addEventListener('load', () => {
  document.body.style.opacity = '1';
  initFlowStarter();
});

document.addEventListener('click', (e) => {
  const link = e.target.closest('a[href]');
  if (!link) return;
  const href = link.getAttribute('href');
  if (!href || href.startsWith('#') || href.startsWith('http') || href.startsWith('javascript')) return;

  e.preventDefault();
  document.body.style.opacity = '0';
  setTimeout(() => {
    window.location.href = href;
  }, 400);
});
