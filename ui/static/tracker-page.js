/*
 * tracker-page.js —— 印迹（专注时长日历）
 *
 * 数据：
 *   GET /api/focus/stats  → { todayMs, weekMs, monthMs }
 *   GET /api/focus/daily  → [{ date: '2026-11-27', ms: 3600000 }]
 *
 * 热力图固定 52 列 × 7 行，列为周（周一→周日），最后一列是本周；
 * 没有记录的日期保留空底色，未来的日期再淡一档。
 */
(function () {
    'use strict';

    var TOKEN_KEY = 'yanmo_token';
    var token = null;
    try { token = sessionStorage.getItem(TOKEN_KEY); } catch (e) { token = null; }
    if (!token) { location.href = '/login'; return; }

    var WEEK_COUNT = 52;

    function el(id) { return document.getElementById(id); }

    function api(url) {
        return fetch(url, { headers: { 'Authorization': 'Bearer ' + token } }).then(function (r) {
            if (r.status === 401 || r.status === 403) {
                sessionStorage.removeItem(TOKEN_KEY);
                location.href = '/login';
                throw new Error('unauthorized');
            }
            return r.json();
        }).then(function (b) {
            return b && b.data !== undefined ? b.data : b;
        });
    }

    function pad(n) { return n < 10 ? '0' + n : String(n); }

    function ymd(d) {
        return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate());
    }

    /** 毫秒 → 「X 时 Y 分」；不足一分钟按 0 分。 */
    function fmtDuration(ms) {
        var min = Math.floor(ms / 60000);
        var h = Math.floor(min / 60);
        var m = min % 60;
        if (h > 0 && m > 0) return h + ' 时 ' + m + ' 分';
        if (h > 0) return h + ' 时';
        return m + ' 分';
    }

    function loadStats() {
        api('/api/focus/stats').then(function (s) {
            if (!s) return;
            el('today-focus').textContent = fmtDuration(s.todayMs || 0);
            el('week-focus').textContent = fmtDuration(s.weekMs || 0);
            el('month-focus').textContent = fmtDuration(s.monthMs || 0);
        }).catch(function () { /* 小计失败不阻塞热力图 */ });
    }

    function loadDaily() {
        api('/api/focus/daily?weeks=' + WEEK_COUNT).then(function (list) {
            var rows = list || [];
            renderHeatmap(rows);
            renderWeekBars(rows);
        }).catch(function () {
            el('heat-summary').textContent = '印迹读取失败，请稍后刷新。';
        });
    }

    /** 五档墨色：0 空、其余按当周最大值线性分档。 */
    function levelColor(ms, max) {
        if (!ms) return '#EDEAE2';
        var r = max > 0 ? ms / max : 1;
        if (r > 0.75) return '#2B2A26';
        if (r > 0.5) return '#5D5A52';
        if (r > 0.25) return '#8F8A7E';
        return '#C4BEAF';
    }

    function renderHeatmap(rows) {
        var map = {};
        var max = 0;
        var activeDays = 0;
        rows.forEach(function (r) {
            map[r.date] = r.ms;
            if (r.ms > max) max = r.ms;
            if (r.ms > 0) activeDays += 1;
        });

        var host = el('heatmap');
        host.innerHTML = '';

        var today = new Date();
        today.setHours(0, 0, 0, 0);
        var dow = (today.getDay() + 6) % 7;              // 周一=0
        var thisMonday = new Date(today);
        thisMonday.setDate(today.getDate() - dow);
        var start = new Date(thisMonday);
        start.setDate(thisMonday.getDate() - (WEEK_COUNT - 1) * 7);

        for (var w = 0; w < WEEK_COUNT; w++) {
            var col = document.createElement('div');
            col.className = 'hm-col';
            for (var d = 0; d < 7; d++) {
                var day = new Date(start);
                day.setDate(start.getDate() + w * 7 + d);
                var cell = document.createElement('div');
                cell.className = 'hm-cell';
                var key = ymd(day);
                var ms = map[key] || 0;
                if (day.getTime() > today.getTime()) {
                    cell.classList.add('future');
                } else {
                    cell.style.background = levelColor(ms, max);
                }
                cell.title = key + ' · ' + (ms > 0 ? fmtDuration(ms) : '未燃香');
                col.appendChild(cell);
            }
            host.appendChild(col);
        }

        if (activeDays > 0) {
            host.style.display = 'flex';
            el('heat-empty').classList.add('hidden');
            el('heat-summary').textContent = '近一年燃香 ' + activeDays + ' 日 · 最盛 ' + fmtDuration(max);
        } else {
            host.style.display = 'none';
            el('heat-empty').classList.remove('hidden');
            el('heat-summary').textContent = '近一年尚未留下印迹';
        }
    }

    function renderWeekBars(rows) {
        var map = {};
        rows.forEach(function (r) { map[r.date] = r.ms; });

        var today = new Date();
        today.setHours(0, 0, 0, 0);

        var days = [];
        var values = [];
        var total = 0;
        for (var i = 6; i >= 0; i--) {
            var d = new Date(today);
            d.setDate(today.getDate() - i);
            days.push(d);
            var v = map[ymd(d)] || 0;
            values.push(v);
            total += v;
        }
        var max = Math.max.apply(null, values.concat([1]));

        var host = el('week-bars');
        host.innerHTML = '';
        days.forEach(function (d, i) {
            var col = document.createElement('div');
            col.className = 'wk-col';

            var val = document.createElement('span');
            val.className = 'wk-val';
            val.textContent = values[i] > 0 ? Math.round(values[i] / 60000) + '′' : '';

            var track = document.createElement('div');
            track.className = 'wk-track';
            var bar = document.createElement('div');
            bar.className = 'wk-bar';
            if (values[i] > 0) {
                bar.style.height = Math.max(6, Math.round(values[i] / max * 100)) + '%';
            } else {
                bar.style.height = '2px';
                bar.style.background = '#E4E0D6';
            }
            track.appendChild(bar);

            var lab = document.createElement('span');
            lab.className = 'wk-lab';
            lab.textContent = (d.getMonth() + 1) + '/' + d.getDate();

            col.appendChild(val);
            col.appendChild(track);
            col.appendChild(lab);
            host.appendChild(col);
        });

        el('week-total').textContent = '合计 ' + fmtDuration(total);
    }

    loadStats();
    loadDaily();
})();
