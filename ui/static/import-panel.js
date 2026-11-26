/*
 * import-panel.js —— 导入页逻辑（Java BFF 版本）
 *
 * 职责：
 *   1. 选一个 .md / .markdown / .txt 文件，可选填科目
 *   2. POST /api/documents/import（multipart/form-data），带 JWT
 *   3. 展示结果：资料已入库 + 向量索引是否建成
 *      （索引失败不影响导入成功——见 ImportService 的降级策略）
 *   4. 401/403 → 跳 /login
 *
 * 为什么用 FormData 而不是 JSON？
 *   文件上传是二进制流，multipart/form-data 是 HTTP 上传文件的标准格式。
 *   注意：用 fetch 发 FormData 时<strong>不要</strong>手动设 Content-Type，
 *   浏览器会自动加上正确的 boundary；手动设反而会把 boundary 弄丢，后端解析失败。
 */
(function () {
    'use strict';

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
        s.textContent = msg;
        s.className = 'text-sm ' + (isError ? 'text-seal' : 'text-ink-pale');
    }

    function showResult(data) {
        var box = el('import-result');
        box.style.display = 'block';
        box.innerHTML = '';

        var title = document.createElement('div');
        title.className = 'font-serif text-lg text-ink-dark';
        title.textContent = data.title;
        box.appendChild(title);

        var meta = document.createElement('div');
        meta.className = 'text-xs text-ink-pale mt-1';
        meta.textContent = '科目：' + data.subject + ' · ' + data.pageCount + ' 页';
        box.appendChild(meta);

        var indexLine = document.createElement('div');
        indexLine.className = 'text-sm mt-3 ' + (data.indexed ? 'text-jade' : 'text-ink-light');
        if (data.indexed) {
            indexLine.textContent = '向量索引已建立（' + data.chunks + ' 块），可在对话中检索命中';
        } else {
            indexLine.textContent = '资料已入库，但向量索引未建成（AI 未配置或暂不可用）。'
                + '仍可阅读与复习，RAG 命中需 AI 恢复后重建索引。';
        }
        box.appendChild(indexLine);

        var actions = document.createElement('div');
        actions.className = 'mt-4 flex gap-3';
        var read = document.createElement('a');
        read.href = '/reader/' + data.sourceId;
        read.className = 'text-sm text-jade hover:underline';
        read.textContent = '去阅读 →';
        actions.appendChild(read);
        var list = document.createElement('a');
        list.href = '/';
        list.className = 'text-sm text-ink-light hover:underline';
        list.textContent = '回资料库';
        actions.appendChild(list);
        box.appendChild(actions);
    }

    function upload() {
        var input = el('import-file');
        var file = input.files && input.files[0];
        if (!file) { setStatus('请先选择一个文件', true); return; }
        if (ALLOWED.indexOf(fileExt(file.name)) === -1) {
            setStatus('只支持 .md / .markdown / .txt，PDF 请在 Python 端导入', true);
            return;
        }

        var subject = el('import-subject').value.trim();
        var btn = el('import-btn');
        btn.disabled = true;
        btn.textContent = '导入中…';
        setStatus('', false);
        el('import-result').style.display = 'none';

        var fd = new FormData();
        fd.append('file', file);
        if (subject) fd.append('subject', subject);

        fetch(API_IMPORT, {
            method: 'POST',
            headers: { 'Authorization': 'Bearer ' + token() },
            body: fd
        }).then(function (r) {
            if (handleAuthFailure(r.status)) return null;
            return r.json();
        }).then(function (j) {
            btn.disabled = false;
            btn.textContent = '导入';
            if (!j) return;
            if (j.ok) {
                setStatus('导入完成', false);
                showResult(j.data);
            } else {
                var msg = (j.error && j.error.message) ? j.error.message : '导入失败';
                setStatus(msg, true);
            }
        }).catch(function () {
            btn.disabled = false;
            btn.textContent = '导入';
            setStatus('网络错误，请重试', true);
        });
    }

    function init() {
        if (!token()) { location.href = '/login'; return; }

        var logout = el('import-logout');
        if (logout) logout.addEventListener('click', function () {
            sessionStorage.removeItem('yanmo_token');
            location.href = '/login';
        });

        el('import-btn').addEventListener('click', upload);
        // 选了文件就清掉旧的错误提示
        el('import-file').addEventListener('change', function () { setStatus('', false); });
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', init);
    } else {
        init();
    }
})();
