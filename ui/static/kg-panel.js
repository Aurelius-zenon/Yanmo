/*
 * kg-panel.js —— 阅读页「脉络 · 本卷」知识图谱面板
 *
 * 后端：GET /api/knowledge-graph/source/{sourceId}
 *   返回 { version, nodes[], edges[], anchors{ nodeId → [{cardId, page, blockAnchor}] } }
 *
 * 渲染策略：
 *   ≤ 120 节点 → SVG 力导向图（纯 JS 弹簧模拟，无 D3 依赖）
 *   > 120 节点 → 降级列表（按节点度降序）
 *   空态 / 错误 → 整块隐藏
 *
 * 点击锚点跳转：优先用 blockAnchor（块内精确位置），找不到时回退页码（ReaderDoc.goToPage）。
 */
(function () {
    'use strict';

    var TOKEN_KEY = 'yanmo_token';
    var token = null;
    try { token = sessionStorage.getItem(TOKEN_KEY); } catch (e) { token = null; }
    if (!token) { return; } // 未登录不加载

    var sourceId = document.body.dataset.sourceId;
    if (!sourceId) { return; }

    function el(id) { return document.getElementById(id); }

    function api(url) {
        return fetch(url, { headers: { 'Authorization': 'Bearer ' + token } }).then(function (r) {
            if (r.status === 401 || r.status === 403) {
                sessionStorage.removeItem(TOKEN_KEY);
                location.href = '/login';
                throw new Error('unauthorized');
            }
            return r.json();
        });
    }

    /* ---------- 拉数据 ---------- */

    function load() {
        var loading = el('kg-loading');
        var graphWrap = el('kg-graph-wrap');
        var list = el('kg-list');

        api('/api/knowledge-graph/source/' + sourceId).then(function (j) {
            if (!j || !j.ok || !j.data) { hide(); return; }
            var v = j.data;

            if (!v.nodes || v.nodes.length === 0) { hide(); return; }

            show();
            el('kg-count').textContent = v.nodes.length + ' 节点';

            // 清空上次的渲染
            graphWrap.innerHTML = '';
            graphWrap.classList.add('hidden');
            list.innerHTML = '';
            list.classList.add('hidden');

            if (v.nodes.length <= 120) {
                loading.style.display = 'none';
                graphWrap.classList.remove('hidden');
                renderForceGraph(v);
            } else {
                loading.style.display = 'none';
                list.classList.remove('hidden');
                renderList(v);
            }
        }).catch(function () {
            hide();
        });
    }

    function show() {
        var panel = el('kg-panel');
        if (!panel) return;
        panel.classList.remove('hidden');
        if (!panel.classList.contains('collapsed')) {
            var body = el('kg-body');
            if (body) body.style.display = '';
        }
    }

    function hide() {
        var panel = el('kg-panel');
        if (panel) panel.classList.add('hidden');
    }

    /* ---------- 力导向图 ---------- */

    /**
     * 弹簧模拟：每个节点受斥力（类库仑）+ 连线弹簧力 + 阻尼。
     * 纯 JS 无依赖，约 200 次迭代收敛。
     */
    function renderForceGraph(view) {
        var nodes = view.nodes;
        var edges = view.edges;
        var anchors = view.anchors || {};

        var W = 220;
        var H = 200;

        // 初始化位置：围绕中心随机散布
        var state = nodes.map(function (n, i) {
            var angle = (i / nodes.length) * Math.PI * 2;
            var r = 30 + Math.random() * 40;
            return {
                id: n.id,
                label: n.label,
                kind: n.kind,
                x: W / 2 + Math.cos(angle) * r + (Math.random() - 0.5) * 20,
                y: H / 2 + Math.sin(angle) * r + (Math.random() - 0.5) * 20,
                vx: 0, vy: 0
            };
        });

        var byId = {};
        state.forEach(function (s) { byId[s.id] = s; });

        // 边列表（from/to 可能是 String 或 Number，统一转 String）
        var edgePairs = edges.map(function (e) {
            var f = byId[String(e.from)] || byId[Number(e.from)];
            var t = byId[String(e.to)] || byId[Number(e.to)];
            return { from: f, to: t };
        }).filter(function (p) { return p.from && p.to; });

        // 迭代
        var ITER = 180;
        var REPULSION = 1200;   // 斥力系数
        var SPRING_LEN = 40;    // 弹簧原长
        var SPRING_K = 0.04;    // 弹簧刚度
        var DAMP = 0.85;        // 阻尼
        var CENTER_K = 0.008;   // 向中心拉力（防飞散）

        for (var it = 0; it < ITER; it++) {
            var T = 1 - it / ITER; // 逐渐降温

            // 1. 斥力
            for (var i = 0; i < state.length; i++) {
                for (var j = i + 1; j < state.length; j++) {
                    var a = state[i], b = state[j];
                    var dx = b.x - a.x, dy = b.y - a.y;
                    var dist2 = dx * dx + dy * dy;
                    if (dist2 < 1) dist2 = 1;
                    var dist = Math.sqrt(dist2);
                    var f = REPULSION / dist2;
                    var fx = (dx / dist) * f;
                    var fy = (dy / dist) * f;
                    a.vx -= fx; a.vy -= fy;
                    b.vx += fx; b.vy += fy;
                }
            }

            // 2. 弹簧力
            for (var k = 0; k < edgePairs.length; k++) {
                var e = edgePairs[k];
                var dx2 = e.to.x - e.from.x, dy2 = e.to.y - e.from.y;
                var dist2_2 = dx2 * dx2 + dy2 * dy2;
                if (dist2_2 < 1) dist2_2 = 1;
                var dist2_v = Math.sqrt(dist2_2);
                var extend = dist2_v - SPRING_LEN;
                var fx2 = (dx2 / dist2_v) * extend * SPRING_K;
                var fy2 = (dy2 / dist2_v) * extend * SPRING_K;
                e.from.vx += fx2; e.from.vy += fy2;
                e.to.vx -= fx2; e.to.vy -= fy2;
            }

            // 3. 中心拉力 + 阻尼 + 更新位置 + 边界
            for (var m = 0; m < state.length; m++) {
                var s = state[m];
                s.vx += (W / 2 - s.x) * CENTER_K;
                s.vy += (H / 2 - s.y) * CENTER_K;
                s.vx *= DAMP; s.vy *= DAMP;
                s.x += s.vx * T;
                s.y += s.vy * T;

                var pad = 20;
                if (s.x < pad) { s.x = pad; s.vx = Math.abs(s.vx) * 0.5; }
                if (s.x > W - pad) { s.x = W - pad; s.vx = -Math.abs(s.vx) * 0.5; }
                if (s.y < pad) { s.y = pad; s.vy = Math.abs(s.vy) * 0.5; }
                if (s.y > H - pad) { s.y = H - pad; s.vy = -Math.abs(s.vy) * 0.5; }
            }
        }

        // 渲染 SVG
        var NS = 'http://www.w3.org/2000/svg';
        var svg = document.createElementNS(NS, 'svg');
        svg.setAttribute('viewBox', '0 0 ' + W + ' ' + H);
        svg.setAttribute('width', W);
        svg.setAttribute('height', H);

        // 边
        for (var ei = 0; ei < edgePairs.length; ei++) {
            var ep = edgePairs[ei];
            var l = document.createElementNS(NS, 'line');
            l.setAttribute('x1', ep.from.x);
            l.setAttribute('y1', ep.from.y);
            l.setAttribute('x2', ep.to.x);
            l.setAttribute('y2', ep.to.y);
            l.setAttribute('class', 'kg-edge');
            svg.appendChild(l);
        }

        // 节点
        state.forEach(function (s) {
            var g = document.createElementNS(NS, 'g');
            g.setAttribute('class', 'kg-node');

            // 节点颜色按 kind 区分
            var kindColor = { concept: '#8C2220', entity: '#5D7A6A', method: '#B8771F', tool: '#3A6EA5' };
            var color = kindColor[s.kind] || '#8C2220';
            var r = 3 + Math.min(5, (s.label || '').length * 0.4);

            var c = document.createElementNS(NS, 'circle');
            c.setAttribute('cx', s.x);
            c.setAttribute('cy', s.y);
            c.setAttribute('r', r);
            c.setAttribute('fill', color);
            c.setAttribute('stroke', color);
            c.setAttribute('stroke-width', 1);

            // 点击 → 跳页
            var anchorList = anchors[String(s.id)] || anchors[Number(s.id)];
            var firstAnchor = (Array.isArray(anchorList) && anchorList.length) ? anchorList[0] : null;
            if (firstAnchor) {
                c.style.cursor = 'pointer';
                c.addEventListener('click', function () {
                    var page0 = (firstAnchor.page || 1) - 1; // ReaderDoc 用 0-based
                    if (window.ReaderDoc && typeof window.ReaderDoc.goToPage === 'function') {
                        window.ReaderDoc.goToPage(page0);
                    }
                });
            }

            g.appendChild(c);

            // 标签（长标签截断）
            if ((s.label || '').length <= 8) {
                var t = document.createElementNS(NS, 'text');
                t.setAttribute('x', s.x);
                t.setAttribute('y', s.y + r + 10);
                t.textContent = s.label;
                g.appendChild(t);
            }

            svg.appendChild(g);
        });

        el('kg-graph-wrap').appendChild(svg);
    }

    /* ---------- 降级列表 ---------- */

    function renderList(view) {
        var nodes = view.nodes;
        var edges = view.edges;
        var anchors = view.anchors || {};

        // 按节点度排序（边越多 = 越核心）
        var degree = {};
        edges.forEach(function (e) {
            degree[e.from] = (degree[e.from] || 0) + 1;
            degree[e.to] = (degree[e.to] || 0) + 1;
        });

        var ordered = nodes.slice().sort(function (a, b) {
            return (degree[b.id] || 0) - (degree[a.id] || 0);
        });

        var list = el('kg-list');
        ordered.slice(0, 50).forEach(function (n) {
            var li = document.createElement('li');
            li.className = 'kg-list-item';

            var dot = document.createElement('span');
            dot.className = 'kg-list-dot';

            var label = document.createElement('span');
            label.className = 'kg-list-label';
            label.textContent = n.label;
            label.title = n.label;

            var anchorList = anchors[String(n.id)] || anchors[Number(n.id)];
            var firstAnchor = (Array.isArray(anchorList) && anchorList.length) ? anchorList[0] : null;
            var page = firstAnchor ? firstAnchor.page : null;

            var pageSpan = document.createElement('span');
            pageSpan.className = 'kg-list-page';
            pageSpan.textContent = page ? 'P' + page : '';

            li.appendChild(dot);
            li.appendChild(label);
            li.appendChild(pageSpan);

            if (page) {
                li.style.cursor = 'pointer';
                li.addEventListener('click', function () {
                    var page0 = page - 1;
                    if (window.ReaderDoc && typeof window.ReaderDoc.goToPage === 'function') {
                        window.ReaderDoc.goToPage(page0);
                    }
                });
            }

            list.appendChild(li);
        });

        if (ordered.length > 50) {
            var more = document.createElement('li');
            more.className = 'px-5 py-2 text-[10.5px] text-ink-pale tracking-[0.12em] text-center';
            more.textContent = '…及其他 ' + (ordered.length - 50) + ' 个节点';
            list.appendChild(more);
        }
    }

    /* ---------- 收展 ---------- */

    function bind() {
        var head = el('kg-head');
        if (head) {
            head.addEventListener('click', function () {
                var panel = el('kg-panel');
                if (panel) panel.classList.toggle('collapsed');
            });
        }
    }

    // 启动：等 ReaderDoc 就绪（正文加载完才渲染节点→页码映射）
    document.addEventListener('yanmo:reader-page', function () { /* 预留：翻页时可以重锚点高亮 */ });

    bind();
    load();
})();
