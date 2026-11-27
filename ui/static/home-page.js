/*
 * 书案（首页）的取数与渲染。
 *
 * 为什么是“壳 + JS 取数”，而不是服务端直出：
 * 页面本身是公开的（无 cookie），真正的数据都在 /api/** 后面由 JWT 保护。
 * 把资料标题、待温故卡片直接渲染进 HTML，就等于绕过了那层鉴权。
 *
 * 依赖：/static/style.css 与 base 片段里的 audioEngine（可能不存在，全部做了保护）。
 */
(function () {
    'use strict';

    var ACOPT = window.YanMoPage ? { signal: window.YanMoPage.signal } : undefined;

    var TOKEN_KEY = 'yanmo_token';

    function token() {
        try {
            return sessionStorage.getItem(TOKEN_KEY);
        } catch (e) {
            return null;
        }
    }

    function authHeaders(extra) {
        var h = extra || {};
        var t = token();
        if (t) h.Authorization = 'Bearer ' + t;
        return h;
    }

    function getJson(url) {
        return fetch(url, { headers: authHeaders() }).then(function (resp) {
            if (resp.status === 401) {
                sessionStorage.removeItem(TOKEN_KEY);
                window.location.href = '/login';
                throw new Error('unauthorized');
            }
            if (!resp.ok) throw new Error(url + ' -> ' + resp.status);
            return resp.json();
        }).then(function (body) {
            return body && Object.prototype.hasOwnProperty.call(body, 'data') ? body.data : body;
        });
    }

    // 与旧站一致的登出语义：清 token，回登录页
    window.logout = function () {
        sessionStorage.removeItem(TOKEN_KEY);
        window.location.href = '/login';
    };

    // ── 晨课（心流起子）→ 书案 ──────────────────────────────────────
    // 每天只出现一次：键里带日期，第二天自然失效。
    // 用 localStorage 而不是 sessionStorage——否则每开一个新标签页，都要再"入定"一次。
    function dayKey() {
        var d = new Date();
        return 'flowStarted:' + d.getFullYear() + '-' + (d.getMonth() + 1) + '-' + d.getDate();
    }

    function flowSeen() {
        try { return localStorage.getItem(dayKey()) === 'true'; } catch (e) { return false; }
    }

    function markFlowSeen() {
        try { localStorage.setItem(dayKey(), 'true'); } catch (e) { /* 隐私模式：忽略 */ }
    }

    function showDashboard() {
        var starter = document.getElementById('flow-starter');
        var dash = document.getElementById('main-dashboard');
        if (starter) {
            starter.style.transition = 'opacity .6s ease';
            starter.style.opacity = '0';
            setTimeout(function () { starter.remove(); }, 650);
        }
        if (dash) {
            // 保留 pointer-events-none：让四缘的悬浮书卷入口可点；
            // 抬头、抽屉、案头文案各自带 pointer-events-auto，不受影响。
            dash.classList.remove('opacity-0', 'scale-95');
        }
    }

    function enterFlow() {
        markFlowSeen();
        showDashboard();
    }

    // 引文：先渲染本地兜底（离线也能看），再向 /api/quote 要当天的一句（墨师生成，服务端按天缓存）。
    var QUOTES = [
        { text: '微积分中的极限不是一堵墙，而是变量无限演进的真实归宿。', cite: '今日引文 ·《数学分析》第三章' },
        { text: '把知识讲给外行听，讲不清的地方就是你的缺口。', cite: '今日引文 ·《费曼学习法》' },
        { text: '不积小流，无以成江海。', cite: '今日引文 ·《劝学》' },
        { text: '学而不思则罔，思而不学则殆。', cite: '今日引文 ·《论语》' }
    ];

    function applyQuote(data) {
        if (!data || !data.text) return;
        var host = document.getElementById('flow-quote');
        if (!host) return;
        host.textContent = data.text;
        var cite = document.getElementById('flow-cite');
        if (cite) cite.textContent = data.cite || '今日引文 · 墨师';
    }

    function renderQuote() {
        var host = document.getElementById('flow-quote');
        if (!host) return;
        var start = new Date(new Date().getFullYear(), 0, 0);
        var dayOfYear = Math.floor((Date.now() - start.getTime()) / 86400000);
        applyQuote(QUOTES[dayOfYear % QUOTES.length]);
        getJson('/api/quote').then(applyQuote).catch(function () { /* 用本地兜底，不打断晨课 */ });
    }

    function initIncense() {
        var buttons = Array.prototype.slice.call(document.querySelectorAll('.flow-incense'));
        if (!buttons.length) return;
        var saved = 0;
        try { saved = parseInt(localStorage.getItem('flowIncense'), 10) || 0; } catch (e) { saved = 0; }

        function paint(minutes) {
            buttons.forEach(function (b) {
                var on = parseInt(b.dataset.minutes, 10) === minutes;
                b.classList.toggle('border-seal', on);
                b.classList.toggle('text-seal', on);
                b.classList.toggle('bg-paper', on);
                b.classList.toggle('border-paper-border', !on);
                b.classList.toggle('text-ink-light', !on);
            });
        }

        if (saved) paint(saved);
        buttons.forEach(function (b) {
            b.addEventListener('click', function () {
                var minutes = parseInt(b.dataset.minutes, 10);
                paint(minutes);
                try { localStorage.setItem('flowIncense', String(minutes)); } catch (e) { /* 忽略 */ }
                // 入定后书案顶栏的"自定分钟"已经填好，点一次落笔即可开始燃香
                var custom = document.getElementById('custom-time-input');
                if (custom) custom.value = String(minutes);
            });
        });
    }

    function fillFlowStats(sources, due) {
        var volumes = document.getElementById('flow-volumes');
        if (volumes) volumes.textContent = String((sources || []).length);
        var count = document.getElementById('flow-due');
        if (count) {
            var n = (due || []).length;
            count.textContent = n >= 50 ? '50+' : String(n);
        }
    }

    // ── 专注时长 ───────────────────────────────────────────────────
    function formatMs(ms) {
        var total = Math.max(0, Math.floor(ms / 60000));
        return Math.floor(total / 60) + 'h ' + (total % 60) + 'm';
    }

    function renderFocus(stats) {
        var today = formatMs(stats.todayMs || 0);
        ['today-focus', 'today-focus-card'].forEach(function (id) {
            var el = document.getElementById(id);
            if (el) el.textContent = today;
        });
        var flowToday = document.getElementById('flow-today');
        if (flowToday) flowToday.textContent = today;
        var week = document.getElementById('week-focus');
        if (week) week.textContent = formatMs(stats.weekMs || 0);
        var month = document.getElementById('month-focus');
        if (month) month.textContent = formatMs(stats.monthMs || 0);
        var bar = document.getElementById('week-bar');
        if (bar) {
            // 与旧站口径一致：以每周 20 小时为满格
            var pct = Math.min(100, Math.round((stats.weekMs || 0) * 100 / (20 * 3600000)));
            bar.style.width = pct + '%';
        }
    }

    // ── 书库卡片 ───────────────────────────────────────────────────
    function renderShelf(sources) {
        var grid = document.getElementById('library-grid');
        if (!grid) return;
        var ghost = grid.querySelector('.ghost');
        Array.prototype.forEach.call(grid.querySelectorAll('.book-card:not(.ghost)'), function (n) { n.remove(); });
        (sources || []).forEach(function (src, i) {
            var seal = i % 2 === 0;
            var title = src.title || '未命名';
            var a = document.createElement('a');
            a.href = '/reader/' + src.id;
            a.className = 'block group cursor-pointer transition-reader book-card ' + (seal ? 'legendary' : 'epic');
            if (src.favorite) a.classList.add('faved');
            a.dataset.id = src.id;
            a.dataset.title = title;
            a.innerHTML =
                '<div class="aspect-[3/4] border bg-paper shadow-sm mb-4 relative overflow-hidden flex items-center justify-center transition-all hover:shadow-md ' +
                (seal ? 'border-seal/30 hover:border-seal' : 'border-jade/30 hover:border-jade') + '">' +
                '<span class="book-fav"></span>' +
                '<div class="book-actions">' +
                '<button type="button" class="stamp-btn" data-act="fav" aria-label="收藏《' + escapeHtml(title) + '》">藏</button>' +
                '<button type="button" class="stamp-btn dark" data-act="del" aria-label="删除《' + escapeHtml(title) + '》">删</button>' +
                '</div>' +
                '<div class="font-serif text-5xl transition-colors ' + (seal ? 'text-seal/20 hover:text-seal' : 'text-jade/20 hover:text-jade') + '">' +
                escapeHtml(title.charAt(0)) + '</div>' +
                '<div class="absolute bottom-0 left-0 right-0 h-1 transform scale-x-0 transition-transform origin-left ' + (seal ? 'bg-seal' : 'bg-jade') + '"></div>' +
                '</div>' +
                // 标题用墨色而不是 text-paper：卡片底是 paper-light，浅色字会糊成一片
                '<h3 class="font-serif text-sm font-bold text-ink-dark truncate">' + escapeHtml(title) + '</h3>' +
                '<p class="font-sans text-xs text-ink-light mt-1">' + escapeHtml(src.subject || '未分类') + ' · ' + (src.pageCount || 0) + '页</p>';
            grid.insertBefore(a, ghost);
        });
    }

    /** 收匣：写接口（收藏 / 删除 / 恢复）。 */
    function sendJson(url, method, body) {
        var opts = { method: method, headers: authHeaders({ 'Content-Type': 'application/json' }) };
        if (body !== undefined) opts.body = JSON.stringify(body);
        return fetch(url, opts).then(function (resp) {
            if (resp.status === 401) {
                sessionStorage.removeItem(TOKEN_KEY);
                window.location.href = '/login';
                throw new Error('unauthorized');
            }
            if (!resp.ok) throw new Error(url + ' -> ' + resp.status);
            return resp.json().then(function (b) { return b.data === undefined ? b : b.data; });
        });
    }

    /** 书封上的「藏 / 删」：事件委托一次绑定，重渲染后依然有效。 */
    function initShelfActions() {
        var grid = document.getElementById('library-grid');
        if (!grid) return;
        grid.addEventListener('click', function (e) {
            var btn = e.target.closest('.stamp-btn');
            if (!btn) return;
            e.preventDefault();
            e.stopPropagation();
            var card = btn.closest('.book-card');
            if (!card || !card.dataset.id) return;
            var id = Number(card.dataset.id);
            var title = card.dataset.title || '这本书';

            if (btn.dataset.act === 'fav') {
                var next = !card.classList.contains('faved');
                sendJson('/api/documents/' + id + '/favorite', 'POST', { favorite: next }).then(function () {
                    card.classList.toggle('faved', next);
                    if (window.YanMoTrash) {
                        window.YanMoTrash.toastUndo(next ? '已收藏《' + title + '》' : '已取消收藏《' + title + '》', '知道了', null);
                    }
                }).catch(function (err) {
                    if (err && err.message !== 'unauthorized' && window.YanMoTrash) {
                        window.YanMoTrash.toastUndo('收藏失败，请稍后重试', '', null);
                    }
                });
                return;
            }

            if (!window.YanMoTrash) return;
            window.YanMoTrash.askConfirm('移入废纸篓？',
                '《' + title + '》与其中的卡片会进废纸篓，30 天内可还。', function () {
                    sendJson('/api/documents/' + id, 'DELETE').then(function () {
                        card.classList.add('out');
                        setTimeout(function () { card.style.display = 'none'; }, 420);
                        window.YanMoTrash.toastUndo('《' + title + '》已移入废纸篓', '撤销', function () {
                            sendJson('/api/documents/' + id + '/restore', 'POST').then(function () {
                                card.style.display = '';
                                requestAnimationFrame(function () { card.classList.remove('out'); });
                                window.YanMoTrash.refresh();
                            }).catch(function () { /* 失败保持隐藏，刷新页面即可恢复 */ });
                        });
                        window.YanMoTrash.refresh();
                    }).catch(function (err) {
                        if (err && err.message !== 'unauthorized') {
                            window.YanMoTrash.toastUndo('删除失败，请稍后重试', '', null);
                        }
                    });
                });
        });
    }

    /** 废纸篓里「还回」书籍后，页面重新拉一次书架。 */
    window.onTrashRestored = function (kind) {
        if (kind !== 'documents') return;
        getJson('/api/documents').then(renderShelf).catch(function () { /* 忽略 */ });
    };

    // ── 悬浮词条矩阵（书案入口：书卷 → 阅读，帖 → 温顾）─────────────
    // 固定在左右庭径上缓慢呼吸，不再单向飘出画面——入口要一直看得见。
    // 横向航道：与原版一致，左右两侧错开，避开正中的案头文案
    var LARGE_TRACKS = ['5%', '15%', '25%', '85%', '95%', '10%', '20%', '80%', '90%'];
    var SMALL_TRACKS = ['35%', '45%', '55%', '65%', '75%', '30%', '40%', '60%', '70%'];

    function clampText(text, max) {
        var s = String(text || '').trim();
        return s.length > max ? s.slice(0, max) + '…' : s;
    }

    function renderFloatingTitles(sources, due) {
        var deep = document.getElementById('floating-titles-deep');
        var near = document.getElementById('floating-titles-near');
        if (!deep || !near) return;
        deep.innerHTML = '';
        near.innerHTML = '';

        (sources || []).slice(0, 4).forEach(function (src, i) {
            var el = document.createElement('div');
            el.className = 'floating-title title-large';
            // 书名常带作者/来源后缀，只取括号前的正题，避免长串占满庭院
            var name = String(src.title || '未命名').split(/[（(]/)[0].trim() || '未命名';
            el.textContent = clampText(name, 10);
            el.title = '展卷《' + (src.title || '未命名') + '》';
            el.setAttribute('role', 'link');
            el.setAttribute('tabindex', '0');
            el.addEventListener('click', function () { window.location.href = '/reader/' + src.id; });
            el.addEventListener('keydown', function (e) {
                if (e.key === 'Enter' || e.key === ' ') window.location.href = '/reader/' + src.id;
            });
            el.style.left = LARGE_TRACKS[i % LARGE_TRACKS.length];
            el.style.animationDuration = '25s';
            el.style.animationDelay = (i * 6) + 's';
            deep.appendChild(el);
        });

        (due || []).slice(0, 4).forEach(function (card, i) {
            var el = document.createElement('div');
            el.className = 'floating-title title-small';
            el.textContent = clampText(card.front || '', 15);
            el.title = '去温故：' + (card.front || '');
            el.setAttribute('role', 'link');
            el.setAttribute('tabindex', '0');
            el.addEventListener('click', function () { window.location.href = '/review'; });
            el.addEventListener('keydown', function (e) {
                if (e.key === 'Enter' || e.key === ' ') window.location.href = '/review';
            });
            el.style.left = SMALL_TRACKS[i % SMALL_TRACKS.length];
            el.style.animationDuration = '25s';
            el.style.animationDelay = (12.5 + i * 5) + 's';
            near.appendChild(el);
        });
    }

    function renderDueSummary(due) {
        var el = document.getElementById('due-summary');
        if (!el) return;
        var list = due || [];
        if (!list.length) {
            el.textContent = '暂无待温故之帖，可自由研读新卷。';
            return;
        }
        var subjects = [];
        list.forEach(function (c) {
            if (c.subject && subjects.indexOf(c.subject) === -1) subjects.push(c.subject);
        });
        el.textContent = '今日尚有 ' + list.length + ' 帖待温故。' + (subjects.length ? '涉及：' + subjects.join('、') + '。' : '');
    }

    function escapeHtml(value) {
        return String(value == null ? '' : value)
            .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
    }

    // ── 书库抽屉 ───────────────────────────────────────────────────
    function initDrawer() {
        var open = false;
        var drawer = document.getElementById('library-drawer');
        var handle = document.getElementById('library-handle');
        var desk = document.getElementById('desk-center');
        var arrowL = document.getElementById('library-arrow');
        var arrowR = document.getElementById('library-arrow-right');
        if (!drawer || !handle) return;

        handle.addEventListener('click', function () {
            open = !open;
            if (open) {
                drawer.classList.remove('translate-y-[calc(100%-3rem)]');
                drawer.classList.add('translate-y-0', 'shadow-[0_-20px_40px_rgba(0,0,0,0.05)]');
                if (arrowL) arrowL.classList.add('rotate-180');
                if (arrowR) arrowR.classList.add('rotate-180');
                if (desk) { desk.style.transform = 'translateY(-10vh) scale(0.95)'; desk.style.opacity = '0.3'; }
            } else {
                drawer.classList.add('translate-y-[calc(100%-3rem)]');
                drawer.classList.remove('translate-y-0', 'shadow-[0_-20px_40px_rgba(0,0,0,0.05)]');
                if (arrowL) arrowL.classList.remove('rotate-180');
                if (arrowR) arrowR.classList.remove('rotate-180');
                if (desk) { desk.style.transform = 'translateY(0) scale(1)'; desk.style.opacity = '1'; }
            }
        });
    }

    // ── 燃香计时（本轮只做显示，不落库）─────────────────────────────
    function initTimer() {
        var menu = document.getElementById('timer-menu');
        var timer = document.getElementById('zen-timer');
        var text = document.getElementById('timer-text');
        var icon = document.getElementById('timer-icon');
        var stopBtn = document.getElementById('stop-timer-btn');
        var interval = null;
        var left = 0;

        if (window.YanMoPage) {
            window.YanMoPage.onLeave(function () { clearInterval(interval); });
        }

        function tick() {
            left -= 1;
            if (left <= 0) { stop(true); return; }
            var m = String(Math.floor(left / 60)).padStart(2, '0');
            var s = String(left % 60).padStart(2, '0');
            if (text) text.textContent = '燃香 (' + m + ':' + s + ')';
        }

        function stop(completed) {
            clearInterval(interval);
            interval = null;
            if (text) text.textContent = completed ? '香尽回神' : '已掐断';
            if (icon) icon.classList.remove('animate-pulse');
            if (stopBtn) stopBtn.classList.add('hidden');
            setTimeout(function () { if (!interval && text) text.textContent = '点香 (时辰)'; }, 3000);
        }

        function start(minutes) {
            if (!minutes || minutes <= 0) return;
            if (menu) menu.classList.add('hidden');
            if (stopBtn) stopBtn.classList.remove('hidden');
            if (icon) icon.classList.add('animate-pulse');
            clearInterval(interval);
            left = minutes * 60;
            interval = setInterval(tick, 1000);
            if (text) text.textContent = '燃香 (' + String(minutes).padStart(2, '0') + ':00)';
        }

        if (timer) timer.addEventListener('click', function () { if (menu) menu.classList.toggle('hidden'); });
        document.querySelectorAll('.timer-start').forEach(function (btn) {
            btn.addEventListener('click', function () { start(parseInt(btn.dataset.minutes, 10)); });
        });
        var custom = document.getElementById('custom-timer-btn');
        if (custom) custom.addEventListener('click', function () {
            start(parseInt(document.getElementById('custom-time-input').value, 10));
        });
        if (stopBtn) stopBtn.addEventListener('click', function () { stop(false); });
    }

    // ── 听雨 · 一叶浮舟播放器（引擎没有曲目时静默）──────────────────
    // 模式：shuffle(散) / list(顺) / single(定)，与引擎 localStorage 双向同步。
    function initAudioButtons() {
        var desk = document.getElementById('playerDesk');
        var play = document.getElementById('pdPlay');
        var next = document.getElementById('pdNext');
        var modeBtn = document.getElementById('pdModeBtn');
        var boatTrack = document.getElementById('boatTrack');
        var pdTrack = document.getElementById('pdTrack');
        var pdNow = document.getElementById('pdNow');
        var pdDur = document.getElementById('pdDur');
        var waterPassed = document.getElementById('waterPassed');
        var boat = document.getElementById('boat');

        function engine() { return window.audioEngine; }

        function fmt(s) {
            s = Math.max(0, Math.floor(s || 0));
            return ('0' + Math.floor(s / 60)).slice(-2) + ':' + ('0' + (s % 60)).slice(-2);
        }

        var MODES = ['shuffle', 'list', 'single'];

        function paint(state) {
            if (!state) return;
            var p = state.duration ? (state.currentTime / state.duration * 100) : 0;
            if (boat) boat.style.left = p + '%';
            if (waterPassed) waterPassed.style.width = p + '%';
            if (pdNow) pdNow.textContent = fmt(state.currentTime);
            if (pdDur) pdDur.textContent = fmt(state.duration);
            if (pdTrack) pdTrack.textContent = state.track ? (state.track.name || '未知曲目') : '待奏';
            if (play) play.classList.toggle('is-play', !!state.isPlaying);
            if (desk) desk.classList.toggle('boat-playing', !!state.isPlaying);
            if (modeBtn) modeBtn.dataset.mode = Math.max(0, MODES.indexOf(state.mode));
            if (boatTrack) {
                boatTrack.setAttribute('aria-valuemax', Math.round(state.duration || 0));
                boatTrack.setAttribute('aria-valuenow', Math.round(state.currentTime || 0));
            }
        }

        if (play) play.addEventListener('click', function () {
            var e = engine();
            if (!e) return;
            if (e.isPlaying) e.pause(); else e.play();
        });
        if (next) next.addEventListener('click', function () {
            if (engine()) engine().playNext(true);
        });
        if (modeBtn) modeBtn.addEventListener('click', function () {
            var e = engine();
            if (!e) return;
            var cur = Math.max(0, MODES.indexOf(e.mode));
            e.setMode(MODES[(cur + 1) % MODES.length]);
        });

        function seekTo(clientX) {
            var e = engine();
            if (!e || !boatTrack) return;
            var r = boatTrack.getBoundingClientRect();
            var ratio = Math.min(Math.max((clientX - r.left) / r.width, 0), 1);
            e.seek(ratio * (e.getDuration() || 0));
        }

        if (boatTrack) {
            boatTrack.addEventListener('pointerdown', function (ev) {
                try { boatTrack.setPointerCapture(ev.pointerId); } catch (err) { /* 合成事件没有真实 pointerId */ }
                seekTo(ev.clientX);
                boatTrack.onpointermove = function (e2) { seekTo(e2.clientX); };
            });
            boatTrack.addEventListener('pointerup', function () { boatTrack.onpointermove = null; });
            boatTrack.addEventListener('pointercancel', function () { boatTrack.onpointermove = null; });
            boatTrack.addEventListener('keydown', function (ev) {
                var e = engine();
                if (!e) return;
                var d = e.getDuration() || 0;
                var t = e.getActiveAudio ? (e.getActiveAudio().currentTime || 0) : 0;
                if (ev.key === 'ArrowRight') { e.seek(Math.min(d, t + 5)); ev.preventDefault(); }
                if (ev.key === 'ArrowLeft') { e.seek(Math.max(0, t - 5)); ev.preventDefault(); }
                if (ev.key === ' ' || ev.key === 'Enter') {
                    if (e.isPlaying) e.pause(); else e.play();
                    ev.preventDefault();
                }
            });
        }

        document.addEventListener('yanmo:audio', function (ev) { paint(ev.detail); }, ACOPT);
        var e0 = engine();
        if (e0) paint(e0.getState());
    }

    // ── 生辰 ───────────────────────────────────────────────────────
    function initBirthday() {
        var mm = document.getElementById('bday-mm');
        var dd = document.getElementById('bday-dd');
        if (!mm || !dd) return;
        var saved = localStorage.getItem('yanmo_birthday');
        if (saved && saved.length >= 10) {
            mm.value = saved.substring(5, 7);
            dd.value = saved.substring(8, 10);
        }
        function save() {
            var m = mm.value.replace(/\D/g, '').padStart(2, '0');
            var d = dd.value.replace(/\D/g, '').padStart(2, '0');
            if (m && d) localStorage.setItem('yanmo_birthday', '2000-' + m + '-' + d);
        }
        mm.addEventListener('change', save);
        dd.addEventListener('change', save);
    }

    function initHome() {
        if (!token()) {
            window.location.href = '/login';
            return;
        }
        var enter = document.getElementById('enter-flow');
        var skip = document.getElementById('skip-flow');
        renderQuote();
        initIncense();

        if (flowSeen()) {
            // 今天已经入定过：不再挡一屏，直接进书案
            var starter = document.getElementById('flow-starter');
            if (starter) starter.remove();
            var dash = document.getElementById('main-dashboard');
            if (dash) dash.classList.remove('opacity-0', 'scale-95');
        } else {
            if (enter) enter.addEventListener('click', enterFlow);
        }
        if (skip) skip.addEventListener('click', enterFlow);

        initDrawer();
        initShelfActions();
        initTimer();
        initAudioButtons();
        initBirthday();

        getJson('/api/documents').then(function (sources) {
            renderShelf(sources);
            return getJson('/api/cards/due?limit=50').then(function (due) {
                renderFloatingTitles(sources, due);
                renderDueSummary(due);
                fillFlowStats(sources, due);
            });
        }).catch(function (err) {
            if (err && err.message === 'unauthorized') return;
            var summary = document.getElementById('due-summary');
            if (summary) summary.textContent = '案卷读取失败，请稍后重试。';
        });

        getJson('/api/focus/stats').then(renderFocus).catch(function () { /* 统计失败不影响书案 */ });
    }

    if (window.YanMoPage) {
        window.YanMoPage.ready(initHome);
    } else if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', initHome);
    } else {
        initHome();
    }
})();
