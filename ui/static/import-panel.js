/*
 * import-panel.js —— 典藏页逻辑（Java BFF 版本，水墨版 UI）
 *
 * 职责：
 *   1. 拖拽 / 点选一个 .md / .markdown / .txt 文件，可选填科目
 *   2. POST /api/documents/import（multipart/form-data），带 JWT；
 *      接口只做“落盘 + 写 sources 行”就返回任务 id，索引在服务端后台继续
 *   3. 上传完成即恢复可操作，不阻塞等待；研磨进度由全站 ingest-notify.js 轮询广播
 *   4. 拉 GET /api/documents 渲染「藏阁记录」
 *   5. 401/403 → 跳 /login
 *
 * 为什么用 XHR 而不是 fetch？
 *   只为拿到 upload.onprogress 做“上传阶段”的进度；服务端研磨阶段不再假装百分比。
 *
 * 为什么用户切页也不会中断？
 *   建索引本来就在服务端后台线程里跑，与浏览器这条请求无关；页面离开只是不再看进度，
 *   完成时由 <head> 里常驻的 ingest-notify.js 弹提示。
 */
(function () {
    'use strict';

    var API_LIST = '/api/documents';
    var API_IMPORT = '/api/documents/import';
    var ALLOWED = ['.md', '.markdown', '.txt'];
    var DEFAULT_HINT = '支持 Markdown 笔记（.md / .markdown / .txt）。上传即转入后台研磨，可先去别处，完成时会提示。';

    var ACOPT = window.YanMoPage ? { signal: window.YanMoPage.signal } : undefined;

    /** 本次页面正在关注的任务；刷新后若后端还有 running 任务，也会自动接管。 */
    var watchedJobId = null;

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

    function resetDropText() {
        var text = el('drop-text');
        var hint = el('drop-hint');
        if (text) text.textContent = '铺陈画轴 (拖入典籍)';
        if (hint) hint.textContent = DEFAULT_HINT;
    }

    function setTone(tone) {
        var container = el('progress-container');
        if (!container) return;
        ['border-l-ink-dark', 'border-l-jade', 'border-l-seal'].forEach(function (c) {
            container.classList.remove(c);
        });
        container.classList.add(tone);
    }

    /* ---------- 藏阁记录 ---------- */

    function renderLibrary(sources) {
        var list = el('library-list');
        var empty = el('library-empty');
        if (!list || !empty) return;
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

    /* ---------- 研磨状态 ---------- */

    function renderRunning(job) {
        var container = el('progress-container');
        if (!container) return;

        container.style.display = 'block';
        setTone('border-l-ink-dark');

        var title = el('progress-title');
        var pct = el('progress-pct');
        var bar = el('progress-bar');
        var status = el('progress-status');
        var spinner = el('progress-spinner');
        var read = el('read-btn');

        if (title) title.textContent = '正在后台研磨中...';
        if (pct) pct.textContent = '后台';
        if (bar) {
            bar.style.width = '100%';
            bar.classList.add('is-background');
        }
        if (status) status.textContent = '已收下《' + (job.title || '未命名') + '》，可先离开此页，完成时会提示';
        if (spinner) spinner.classList.add('animate-pulse');
        if (read) read.classList.add('hidden');

        var result = el('import-result');
        if (result) result.style.display = 'none';
        resetDropText();
    }

    function renderFinished(job) {
        var container = el('progress-container');
        if (!container) return;

        var indexed = !!job.indexed;
        container.style.display = 'block';
        setTone(indexed ? 'border-l-jade' : 'border-l-seal');

        var title = el('progress-title');
        var pct = el('progress-pct');
        var bar = el('progress-bar');
        var status = el('progress-status');
        var spinner = el('progress-spinner');
        var read = el('read-btn');

        if (title) title.textContent = indexed ? '研磨完毕' : '资料已入藏';
        if (pct) pct.textContent = '100%';
        if (bar) {
            bar.classList.remove('is-background');
            bar.style.width = '100%';
        }
        if (status) {
            status.textContent = indexed
                ? '解析完成，已入藏（' + (job.title || '未命名') + '）'
                : '向量索引未建成，资料仍可阅读与复习';
        }
        if (spinner) spinner.classList.remove('animate-pulse');
        if (read) {
            read.href = '/reader/' + job.sourceId;
            read.classList.remove('hidden');
        }

        showResult(job);
        loadLibrary();
        setStatus(indexed ? '导入完成' : '已入藏，索引稍后补建', false);
    }

    function onJobs(jobs) {
        if (!Array.isArray(jobs)) return;

        var running = jobs.filter(function (job) { return job.status === 'running'; });

        // 刚进页面 / 刷新：自动接管还在跑的任务，让用户知道后台仍在研磨
        if (!watchedJobId) {
            if (running.length) {
                watchedJobId = running[0].jobId;
                renderRunning(running[0]);
            }
            return;
        }

        var mine = null;
        for (var i = 0; i < jobs.length; i++) {
            if (jobs[i].jobId === watchedJobId) { mine = jobs[i]; break; }
        }
        if (!mine) { watchedJobId = null; return; } // 任务已被清理，放弃跟踪

        if (mine.status === 'running') {
            renderRunning(mine);
            return;
        }
        watchedJobId = null;
        renderFinished(mine);
    }

    /* ---------- 导入结果 ---------- */

    function showResult(job) {
        var box = el('import-result');
        if (!box) return;
        box.style.display = 'block';
        box.textContent = '';

        var title = document.createElement('div');
        title.className = 'font-serif text-lg text-ink-dark';
        title.textContent = job.title || '未命名';
        box.appendChild(title);

        var meta = document.createElement('div');
        meta.className = 'font-sans text-xs text-ink-pale mt-1';
        meta.textContent = '科目：' + (job.subject || '未分类') + ' · ' + (job.pageCount || 1) + ' 页';
        box.appendChild(meta);

        var indexLine = document.createElement('div');
        indexLine.className = 'font-sans text-sm mt-3 ' + (job.indexed ? 'text-jade' : 'text-ink-light');
        indexLine.textContent = job.indexed
            ? '向量索引已建立（' + (job.chunks || 0) + ' 块），可在对话中检索命中'
            : '资料已入库，但向量索引未建成（AI 未配置或暂不可用）。仍可阅读与复习。';
        box.appendChild(indexLine);

        var actions = document.createElement('div');
        actions.className = 'mt-4 flex gap-4';
        var read = document.createElement('a');
        read.href = '/reader/' + job.sourceId;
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

        if (container) container.style.display = 'block';
        setTone('border-l-ink-dark');
        if (bar) {
            bar.classList.remove('is-background');
            bar.style.width = '0%';
        }
        if (pctText) pctText.textContent = '0%';
        if (titleText) titleText.textContent = '正在上传典籍...';
        if (statusText) statusText.textContent = '上传文件：' + file.name;
        if (spinner) spinner.classList.add('animate-pulse');
        if (readBtn) readBtn.classList.add('hidden');
        var resultBox = el('import-result');
        if (resultBox) resultBox.style.display = 'none';
        setStatus('', false);
        var dropText = el('drop-text');
        var dropHint = el('drop-hint');
        if (dropText) dropText.textContent = '正在研磨：' + file.name;
        if (dropHint) dropHint.textContent = '上传完成后会转入后台，可继续做别的事。';

        var fd = new FormData();
        fd.append('file', file);
        var subjectInput = el('import-subject');
        var subject = subjectInput ? subjectInput.value.trim() : '';
        if (subject) fd.append('subject', subject);

        var xhr = new XMLHttpRequest();

        // 只反映真实的上传进度（0~100%）；解析进度不再假装
        xhr.upload.addEventListener('progress', function (e) {
            if (!e.lengthComputable) return;
            var pct = Math.round((e.loaded / e.total) * 100);
            if (bar) bar.style.width = pct + '%';
            if (pctText) pctText.textContent = pct + '%';
            if (statusText) statusText.textContent = '上传中：' + file.name;
        });

        xhr.addEventListener('load', function () {
            resetDropText();

            var body = null;
            try { body = JSON.parse(xhr.responseText); } catch (e) { body = null; }

            if (xhr.status >= 200 && xhr.status < 300 && body && body.ok && body.data) {
                // 服务端已落库并把索引转后台：立刻恢复操作，等全站提示
                watchedJobId = body.data.jobId;
                renderRunning(body.data);
                setStatus('已收下，后台研磨中', false);
                if (window.YanMoIngest) window.YanMoIngest.kick();
            } else {
                var msg = (body && body.error && body.error.message) ? body.error.message : '导入失败，请重试';
                setTone('border-l-seal');
                if (titleText) titleText.textContent = '解析异常';
                if (statusText) statusText.textContent = msg;
                if (spinner) spinner.classList.remove('animate-pulse');
                if (bar) {
                    bar.classList.remove('is-background');
                    bar.style.width = '0%';
                }
                if (pctText) pctText.textContent = '';
                setStatus(msg, true);
            }
            var input = el('import-file');
            if (input) input.value = '';
        });

        xhr.addEventListener('error', function () {
            resetDropText();
            setTone('border-l-seal');
            if (titleText) titleText.textContent = '网络异常';
            if (statusText) statusText.textContent = '上传失败，请检查服务是否在线';
            if (spinner) spinner.classList.remove('animate-pulse');
            setStatus('网络错误，请重试', true);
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

        // 全站轮询广播：后台任务结束时同步更新本页卡片
        document.addEventListener('yanmo:ingest-jobs', function (e) { onJobs(e.detail); }, ACOPT);

        loadLibrary();
        // 页面挂载后立刻问一次：刷新回来时若有任务还在跑，面板自动显示“后台研磨中”
        if (window.YanMoIngest) window.YanMoIngest.kick();
    }

    if (window.YanMoPage) {
        window.YanMoPage.ready(init);
    } else if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', init);
    } else {
        init();
    }
})();
