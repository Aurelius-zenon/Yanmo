/*
 * import-panel.js —— 典藏页逻辑（Java BFF 版本，水墨版 UI）
 *
 * 职责：
 *   1. 拖拽 / 点选一个 .md / .markdown / .txt 文件，可选填科目
 *   2. POST /api/documents/import（multipart/form-data），带 JWT；
 *      用 XHR 而不是 fetch，只为拿到 upload.onprogress 做进度条
 *   3. 展示结果：资料已入库 + 向量索引是否建成
 *      （索引失败不影响导入成功——见 ImportService 的降级策略）
 *   4. 拉 GET /api/documents 渲染「藏阁记录」
 *   5. 401/403 → 跳 /login
 *
 * 为什么用 FormData 而不是 JSON？
 *   文件上传是二进制流，multipart/form-data 是 HTTP 上传文件的标准格式。
 *   注意：手动设 Content-Type 会丢掉 boundary，后端解析失败，所以不设。
 */
(function () {
    'use strict';

    var API_LIST = '/api/documents';
    var API_IMPORT = '/api/documents/import';
    var ALLOWED = ['.md', '.markdown', '.txt'];

    function token() { return sessionStorage.getItem('yanmo_token'); }
    function el(id) { return document.getElementById(id); }

    function handleAuthFailure(status) {
        if (status === 401 || status === 403) {
            sessionStorage.removeItem('yanmo_token');
            location.href = '/login';
            return true;
        }
        return false;
    }

    function fileExt(name) {
        var i = name.lastIndexOf('.');
        return i >= 0 ? name.substring(i).toLowerCase() : '';
    }

    function setStatus(msg, isError) {
        var s = el('import-status');
        if (!s) return;
        s.textContent = msg;
        s.className = 'font-sans text-xs mt-3 h-4 ' + (isError ? 'text-seal' : 'text-ink-pale');
    }

    /* ---------- 藏阁记录 ---------- */

    function renderLibrary(sources) {
        var list = el('library-list');
        var empty = el('library-empty');
        list.textContent = '';
        empty.style.display = sources.length ? 'none' : 'block';

        sources.forEach(function (src) {
            var li = document.createElement('li');
            var a = document.createElement('a');
            a.href = '/reader/' + src.id;
            a.className = 'flex justify-between items-center group cursor-pointer hover:bg-paper-dark p-2 -mx-2 transition-colors no-underline';

            var left = document.createElement('div');
            left.className = 'flex items-center gap-3 min-w-0';

            var badge = document.createElement('span');
            badge.className = 'font-serif text-xs text-paper bg-ink-dark px-2 py-0.5 shrink-0';
            badge.textContent = src.subject || '未分类';
            left.appendChild(badge);

            var name = document.createElement('span');
            name.className = 'font-sans text-sm text-ink-dark group-hover:text-seal transition-colors truncate';
            name.textContent = src.title || '未命名';
            left.appendChild(name);

            var meta = document.createElement('span');
            meta.className = 'font-sans text-xs text-ink-light shrink-0 ml-3';
            meta.textContent = (src.pageCount || 0) + '页 · 已入库';

            a.appendChild(left);
            a.appendChild(meta);
            li.appendChild(a);
            list.appendChild(li);
        });
    }

    function loadLibrary() {
        fetch(API_LIST, { headers: { 'Authorization': 'Bearer ' + token() } })
            .then(function (r) {
                if (handleAuthFailure(r.status)) return null;
                return r.json();
            })
            .then(function (j) {
                if (!j || !j.ok) return;
                renderLibrary(j.data || []);
            })
            .catch(function () { /* 列表失败不阻断导入 */ });
    }

    /* ---------- 导入结果 ---------- */

    function showResult(data) {
        var box = el('import-result');
        box.style.display = 'block';
        box.textContent = '';

        var title = document.createElement('div');
        title.className = 'font-serif text-lg text-ink-dark';
        title.textContent = data.title;
        box.appendChild(title);

        var meta = document.createElement('div');
        meta.className = 'font-sans text-xs text-ink-pale mt-1';
        meta.textContent = '科目：' + data.subject + ' · ' + data.pageCount + ' 页';
        box.appendChild(meta);

        var indexLine = document.createElement('div');
        indexLine.className = 'font-sans text-sm mt-3 ' + (data.indexed ? 'text-jade' : 'text-ink-light');
        indexLine.textContent = data.indexed
            ? '向量索引已建立（' + data.chunks + ' 块），可在对话中检索命中'
            : '资料已入库，但向量索引未建成（AI 未配置或暂不可用）。仍可阅读与复习。';
        box.appendChild(indexLine);

        var actions = document.createElement('div');
        actions.className = 'mt-4 flex gap-4';
        var read = document.createElement('a');
        read.href = '/reader/' + data.sourceId;
        read.className = 'font-sans text-sm text-seal hover:underline no-underline';
        read.textContent = '展卷开读 →';
        actions.appendChild(read);
        var back = document.createElement('a');
        back.href = '/';
        back.className = 'font-sans text-sm text-ink-light hover:underline no-underline';
        back.textContent = '回书案';
        actions.appendChild(back);
        box.appendChild(actions);
    }

    /* ---------- 上传 ---------- */

    function upload(file) {
        if (!file) { setStatus('请先选择一个文件', true); return; }
        if (ALLOWED.indexOf(fileExt(file.name)) === -1) {
            setStatus('只支持 .md / .markdown / .txt', true);
            return;
        }

        var container = el('progress-container');
        var bar = el('progress-bar');
        var pctText = el('progress-pct');
        var statusText = el('progress-status');
        var titleText = el('progress-title');
        var spinner = el('progress-spinner');
        var readBtn = el('read-btn');

        container.style.display = 'block';
        bar.style.width = '0%';
        pctText.textContent = '0%';
        titleText.textContent = '正在研磨解析中...';
        statusText.textContent = '上传文件：' + file.name;
        spinner.classList.add('animate-pulse');
        readBtn.classList.add('hidden');
        el('import-result').style.display = 'none';
        setStatus('', false);
        el('drop-text').textContent = '正在研磨：' + file.name;
        el('drop-hint').textContent = '解析中...';

        var fd = new FormData();
        fd.append('file', file);
        var subject = el('import-subject').value.trim();
        if (subject) fd.append('subject', subject);

        var xhr = new XMLHttpRequest();

        // 上传阶段 0% ~ 50%
        xhr.upload.addEventListener('progress', function (e) {
            if (!e.lengthComputable) return;
            var pct = Math.round((e.loaded / e.total) * 50);
            bar.style.width = pct + '%';
            pctText.textContent = pct + '%';
            statusText.textContent = '上传中：' + file.name;
        });

        // 服务端解析阶段 50% ~ 90%（建筑索引耗时未知，用缓动占位）
        xhr.upload.addEventListener('load', function () {
            bar.style.width = '50%';
            pctText.textContent = '50%';
            statusText.textContent = '正在建立全文索引...';
            var fake = 50;
            xhr._parseInterval = setInterval(function () {
                fake += Math.floor(Math.random() * 6) + 2;
                if (fake > 90) fake = 90;
                bar.style.width = fake + '%';
                pctText.textContent = fake + '%';
            }, 500);
        });

        xhr.addEventListener('load', function () {
            clearInterval(xhr._parseInterval);
            bar.style.width = '100%';
            pctText.textContent = '100%';
            spinner.classList.remove('animate-pulse');

            el('drop-text').textContent = '铺陈画轴 (拖入典籍)';
            el('drop-hint').textContent = '支持 Markdown 笔记（.md / .markdown / .txt）。上传后自动建全文索引与向量索引。';

            var body = null;
            try { body = JSON.parse(xhr.responseText); } catch (e) { body = null; }

            if (xhr.status >= 200 && xhr.status < 300 && body && body.ok) {
                titleText.textContent = '研磨完毕';
                statusText.textContent = '解析完成，已入藏 (' + file.name + ')';
                container.classList.remove('border-l-ink-dark');
                container.classList.add('border-l-jade');
                readBtn.href = '/reader/' + body.data.sourceId;
                readBtn.classList.remove('hidden');
                setStatus('导入完成', false);
                showResult(body.data);
                loadLibrary();
            } else {
                titleText.textContent = '解析异常';
                var msg = (body && body.error && body.error.message) ? body.error.message : '导入失败，请重试';
                statusText.textContent = msg;
                container.classList.remove('border-l-ink-dark');
                container.classList.add('border-l-seal');
                setStatus(msg, true);
            }
            el('import-file').value = '';
        });

        xhr.addEventListener('error', function () {
            clearInterval(xhr._parseInterval);
            spinner.classList.remove('animate-pulse');
            titleText.textContent = '网络异常';
            statusText.textContent = '上传失败，请检查服务是否在线';
            setStatus('网络错误，请重试', true);
            el('drop-text').textContent = '铺陈画轴 (拖入典籍)';
        });

        xhr.open('POST', API_IMPORT);
        xhr.setRequestHeader('Authorization', 'Bearer ' + token());
        xhr.send(fd);
    }

    /* ---------- 拖拽 ---------- */

    function bindDropZone() {
        var zone = el('drop-zone');
        var fileInput = el('import-file');
        if (!zone || !fileInput) return;

        fileInput.addEventListener('change', function () {
            setStatus('', false);
            if (fileInput.files && fileInput.files[0]) upload(fileInput.files[0]);
        });

        ['dragenter', 'dragover'].forEach(function (evt) {
            zone.addEventListener(evt, function (e) {
                e.preventDefault();
                zone.classList.add('border-seal', 'bg-seal/5');
                zone.classList.remove('border-ink-pale');
                el('drop-text').textContent = '松手即可纳入书阁';
                el('drop-icon').classList.add('text-seal', 'scale-110');
            });
        });

        ['dragleave', 'drop'].forEach(function (evt) {
            zone.addEventListener(evt, function (e) {
                e.preventDefault();
                zone.classList.remove('border-seal', 'bg-seal/5');
                zone.classList.add('border-ink-pale');
                el('drop-text').textContent = '铺陈画轴 (拖入典籍)';
                el('drop-icon').classList.remove('text-seal', 'scale-110');
            });
        });

        zone.addEventListener('drop', function (e) {
            var files = e.dataTransfer && e.dataTransfer.files;
            if (files && files.length) upload(files[0]);
        });
    }

    function init() {
        if (!token()) { location.href = '/login'; return; }
        bindDropZone();
        loadLibrary();
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', init);
    } else {
        init();
    }
})();
