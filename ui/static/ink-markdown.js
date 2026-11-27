/*
 * ink-markdown.js —— 最小安全 Markdown 渲染器
 *
 * 用途：阅读页正文、温顾卡背面、摘录卡背面共用。
 * 原则：先把整段文本 HTML 转义，再只替换我们认识的标记；
 *       绝不让资料或卡片里的 < > 变成真实标签（防存储型 XSS）。
 *
 * 支持：围栏/缩进代码块、裸命令行识别、$$ 公式块、表格、图片、
 *       **粗体** / *斜体* / `行内代码` / > 引用 / - 或 * 列表 / 1. 有序列表 / 段落
 *
 * 为什么要有「裸命令行识别」：
 *   不少资料是从 PDF/网页转出来的纯文本，代码本身就是普通行
 *   （例如 crontab -e / ps -ef | grep 软件名），没有任何标记。
 *   这里按「短行、无中文标点、带命令特征」做保守识别，
 *   宁可漏判成普通段落，也不把正文误判成大段代码。
 */
(function () {
    'use strict';

    // 常见命令开头（只用于判断「这行像命令」，不做任何执行）
    var CMD = /^(?:sudo\s+)?(?:ps|ls|ll|cd|pwd|cat|tail|head|grep|egrep|tar|zip|unzip|crontab|chmod|chown|chgrp|mkdir|rmdir|rm|cp|mv|ln|touch|vim?|nano|cat|java|javac|mvn|gradle|git|npm|npx|yarn|pnpm|node|python3?|pip3?|docker|kubectl|curl|wget|ssh|scp|rsync|systemctl|service|yum|apt|apt-get|dnf|netstat|ss|top|htop|df|du|free|kill|killall|pkill|nohup|export|source|echo|printf|find|awk|sed|sort|uniq|wc|mount|umount|useradd|passwd|su|ping|telnet|nc|iptables|mysql|redis-cli|nginx|systemctl)\b/;

    function escapeHtml(text) {
        return String(text)
            .replace(/&/g, '&amp;')
            .replace(/</g, '&lt;')
            .replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;')
            .replace(/'/g, '&#39;');
    }

    function inline(escaped) {
        return escaped
            .replace(/`([^`]+)`/g, '<code>$1</code>')
            .replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>')
            .replace(/(^|[^*])\*([^*]+)\*/g, '$1<em>$2</em>');
    }

    /* ---------- 裸命令行识别 ---------- */

    function isCommandLine(line) {
        var t = String(line).trim();
        if (!t) return false;
        // 中文引导句是说明文字，不是代码
        if (/^(?:新建|使用|查看|如果|然后|注意|例如|说明|解释|下面|可以|这里|此时|其中|因为|所以|或者|再用|接着|最后)/.test(t)) return false;
        if (CMD.test(t)) return true;
        if (/^[$#>]\s*\S/.test(t)) return true;                       // $ cmd / # cmd
        if (/\/bin\/|\/usr\/|\/etc\/|\/var\/|\/tmp\//.test(t)) return true; // 绝对路径
        if (/^\d+(?:\s+\S+){4,}$/.test(t)) return true;               // cron: 0 0 * * 7 /bin/cp ...
        if (/^[A-Za-z]:\\/.test(t)) return true;                      // Windows 路径
        // 其余：无中文、短、带代码符号
        if (!/[\u4e00-\u9fa5]/.test(t) && t.length <= 100 && /[{}();=]|->|::/.test(t)) return true;
        return false;
    }

    function looksLikeCode(text) {
        var lines = String(text).split('\n').map(function (l) { return l.trim(); }).filter(Boolean);
        if (!lines.length || lines.length > 8) return false;
        var hits = 0;
        lines.forEach(function (l) { if (isCommandLine(l)) hits += 1; });
        return hits >= 1 && hits / lines.length >= 0.6;
    }

    /* ---------- 分块 ---------- */

    function classifyChunk(body, out) {
        var all = body.split('\n').filter(function (l) { return l.trim(); });
        var tableLines = all.filter(function (l) { return /^\s*\|/.test(l); });
        if (tableLines.length >= 2 && tableLines.length === all.length) {
            var rows = tableLines.map(function (l) {
                return l.trim().replace(/^\|/, '').replace(/\|$/, '').split('|').map(function (c) { return c.trim(); });
            }).filter(function (r) {
                return !r.every(function (c) { return /^:?-{2,}:?$/.test(c); });
            });
            if (rows.length) {
                // text 只用于卷内检索
                out.push({
                    type: 'table',
                    rows: rows,
                    text: rows.map(function (r) { return r.join(' '); }).join(' ')
                });
                return;
            }
        }
        if (looksLikeCode(body)) { out.push({ type: 'code', lang: '', text: body }); return; }
        out.push({ type: 'content', text: body });
    }

    /**
     * 把 Markdown 文本切成「结构块」。
     * 返回：[{ type:'heading', level, text } | { type:'code', lang, text }
     *        | { type:'formula', text } | { type:'table', rows }
     *        | { type:'image', alt, src } | { type:'content', text }]
     */
    function parseBlocks(rawText) {
        var lines = String(rawText == null ? '' : rawText).replace(/\r\n/g, '\n').split('\n');
        var out = [];
        var buf = [];

        function flush() {
            var body = buf.join('\n').trim();
            buf = [];
            if (body) classifyChunk(body, out);
        }

        for (var i = 0; i < lines.length; i++) {
            var line = lines[i];

            var fence = line.match(/^\s*```+\s*([\w+#.-]*)\s*$/);
            if (fence) {
                flush();
                var codeLines = [];
                i += 1;
                while (i < lines.length && !/^\s*```+\s*$/.test(lines[i])) {
                    codeLines.push(lines[i]);
                    i += 1;
                }
                out.push({ type: 'code', lang: fence[1] || '', text: codeLines.join('\n').replace(/\s+$/, '') });
                continue;
            }

            var oneLineMath = line.match(/^\s*\$\$(.+?)\$\$\s*$/);
            if (oneLineMath) {
                flush();
                out.push({ type: 'formula', text: oneLineMath[1].trim() });
                continue;
            }

            if (/^\s*\$\$\s*$/.test(line)) {
                flush();
                var mathLines = [];
                i += 1;
                while (i < lines.length && !/^\s*\$\$\s*$/.test(lines[i])) {
                    mathLines.push(lines[i]);
                    i += 1;
                }
                out.push({ type: 'formula', text: mathLines.join('\n').trim() });
                continue;
            }

            var h = line.match(/^(#{1,6})\s+(.+?)\s*$/);
            if (h) {
                flush();
                out.push({ type: 'heading', level: Math.min(h[1].length, 4), text: h[2] });
                continue;
            }

            var img = line.match(/^\s*!\[([^\]]*)\]\(\s*([^)\s]+)(?:\s+"[^"]*")?\s*\)\s*$/);
            if (img) {
                flush();
                out.push({ type: 'image', alt: img[1], src: img[2] });
                continue;
            }

            if (!line.trim()) { flush(); continue; }
            buf.push(line);
        }
        flush();
        return out;
    }

    /* ---------- 渲染 ---------- */

    function safeUrl(url) {
        return /^(https?:)?\/\//i.test(url) || /^\/static\//.test(url);
    }

    function renderContent(text) {
        var box = document.createElement('div');
        var block = String(text == null ? '' : text).trim();
        if (!block) return box;

        if (/^>\s?/m.test(block) && block.split('\n').every(function (l) { return /^>\s?/.test(l); })) {
            var quote = document.createElement('blockquote');
            quote.innerHTML = inline(escapeHtml(block.replace(/^>\s?/gm, '')));
            box.appendChild(quote);
            return box;
        }

        var lines = block.split('\n');

        if (lines.every(function (l) { return /^[-*]\s+/.test(l); })) {
            var ul = document.createElement('ul');
            lines.forEach(function (l) {
                var li = document.createElement('li');
                li.innerHTML = inline(escapeHtml(l.replace(/^[-*]\s+/, '')));
                ul.appendChild(li);
            });
            box.appendChild(ul);
            return box;
        }

        if (lines.every(function (l) { return /^\d+[.、]\s+/.test(l); })) {
            var ol = document.createElement('ol');
            lines.forEach(function (l) {
                var li = document.createElement('li');
                li.innerHTML = inline(escapeHtml(l.replace(/^\d+[.、]\s+/, '')));
                ol.appendChild(li);
            });
            box.appendChild(ol);
            return box;
        }

        var p = document.createElement('p');
        p.innerHTML = inline(escapeHtml(block)).replace(/\n/g, '<br>');
        box.appendChild(p);
        return box;
    }

    function renderBlock(block) {
        if (!block) return document.createElement('div');

        if (block.type === 'heading') {
            var tag = block.level <= 2 ? 'h2' : (block.level === 3 ? 'h3' : 'h4');
            var h = document.createElement(tag);
            h.textContent = block.text;
            return h;
        }

        if (block.type === 'code') {
            var pre = document.createElement('pre');
            pre.className = 'ink-code';
            if (block.lang) pre.setAttribute('data-lang', block.lang);
            var code = document.createElement('code');
            code.textContent = block.text;
            pre.appendChild(code);
            return pre;
        }

        if (block.type === 'formula') {
            var f = document.createElement('div');
            f.className = 'ink-formula';
            f.textContent = block.text;
            return f;
        }

        if (block.type === 'image') {
            var fig = document.createElement('figure');
            fig.className = 'ink-figure';
            if (safeUrl(block.src)) {
                var im = document.createElement('img');
                im.src = block.src;
                im.alt = block.alt || '';
                im.loading = 'lazy';
                fig.appendChild(im);
            }
            if (block.alt) {
                var cap = document.createElement('figcaption');
                cap.textContent = block.alt;
                fig.appendChild(cap);
            }
            return fig;
        }

        if (block.type === 'table') {
            var wrap = document.createElement('div');
            wrap.className = 'ink-table-wrap';
            var table = document.createElement('table');
            table.className = 'ink-table';
            var thead = document.createElement('thead');
            var headRow = document.createElement('tr');
            (block.rows[0] || []).forEach(function (cell) {
                var th = document.createElement('th');
                th.innerHTML = inline(escapeHtml(cell));
                headRow.appendChild(th);
            });
            thead.appendChild(headRow);
            table.appendChild(thead);
            var tbody = document.createElement('tbody');
            block.rows.slice(1).forEach(function (row) {
                var tr = document.createElement('tr');
                row.forEach(function (cell) {
                    var td = document.createElement('td');
                    td.innerHTML = inline(escapeHtml(cell));
                    tr.appendChild(td);
                });
                tbody.appendChild(tr);
            });
            table.appendChild(tbody);
            wrap.appendChild(table);
            return wrap;
        }

        return renderContent(block.text);
    }

    /** 兼容旧调用：把整段文本渲染成文档片段（温顾卡背面等）。 */
    function renderInkMarkdown(text) {
        var frag = document.createDocumentFragment();
        parseBlocks(text).forEach(function (b) { frag.appendChild(renderBlock(b)); });
        return frag;
    }

    window.renderInkMarkdown = renderInkMarkdown;
    window.escapeInkHtml = escapeHtml;
    window.parseInkBlocks = parseBlocks;
    window.renderInkBlock = renderBlock;
})();
