/*
 * reader 右侧面板交互（R0-3：自 reader.html 内联脚本迁出）
 *
 * 已删除的 Mock（待 S4/S5 接入真实后端）：
 *   - sendFeynmanMsg()：随机追问的假对话
 *   - saveToFSRS()：假成功提示
 *   - Enter / Ctrl+Enter 绑定
 *
 * 保留：侧边栏折叠、ODL 面板折叠、方法切换、FTS5 检索交互层（仍为演示数据）。
 */
(function () {
    'use strict';

    var sourceEl = document.querySelector('[data-source-id]');
    var SOURCE_ID = sourceEl ? sourceEl.dataset.sourceId : '';

    // ==========================================
    // UI 侧边栏折叠交互
    // ==========================================
    var leftOpen = true;
    var rightOpen = true;

    function toggleLeft() {
        var sb = document.getElementById('sidebar-left');
        var rb = document.getElementById('restore-left');
        leftOpen = !leftOpen;
        if (!leftOpen) {
            sb.classList.add('collapsed-left');
            setTimeout(function () {
                rb.classList.remove('opacity-0', 'pointer-events-none', 'translate-x-[-100%]');
                rb.classList.add('opacity-100', 'translate-x-0');
            }, 300);
        } else {
            rb.classList.remove('opacity-100', 'translate-x-0');
            rb.classList.add('opacity-0', 'pointer-events-none', 'translate-x-[-100%]');
            sb.classList.remove('collapsed-left');
        }
    }

    function toggleRight(forceOpen) {
        if (forceOpen === undefined) forceOpen = false;
        if (forceOpen) rightOpen = false;
        var sb = document.getElementById('sidebar-right');
        var rb = document.getElementById('restore-right');
        rightOpen = !rightOpen;
        if (!rightOpen) {
            sb.classList.add('collapsed-right');
            setTimeout(function () {
                rb.classList.remove('opacity-0', 'pointer-events-none', 'translate-x-[100%]');
                rb.classList.add('opacity-100', 'translate-x-0');
            }, 300);
        } else {
            rb.classList.remove('opacity-100', 'translate-x-0');
            rb.classList.add('opacity-0', 'pointer-events-none', 'translate-x-[100%]');
            sb.classList.remove('collapsed-right');
        }
    }

    // ==========================================
    // ODL 结构纲要面板折叠
    // ==========================================
    function toggleOdlPanel() {
        var panel = document.getElementById('odl-elements-panel');
        var icon = document.getElementById('odl-toggle-icon');
        panel.classList.toggle('hidden');
        icon.style.transform = panel.classList.contains('hidden') ? '' : 'rotate(180deg)';
    }

    // ==========================================
    // 认知方法引擎 (Fen Jue / Methodologies)
    // ==========================================
    function setMethod(type, btn) {
        // UI 互斥按钮切换
        document.querySelectorAll('.method-tab').forEach(function (b) {
            b.classList.remove('bg-paper', 'shadow-sm', 'text-ink-dark', 'border-paper-border');
            b.classList.add('text-ink-light', 'border-transparent');
        });
        btn.classList.add('bg-paper', 'shadow-sm', 'text-ink-dark', 'border-paper-border');
        btn.classList.remove('text-ink-light', 'border-transparent');

        var title = document.getElementById('method-title');
        var tip = document.getElementById('method-tip');
        var input = document.getElementById('method-input');
        var container = document.getElementById('method-container');

        // 细微闪烁用于空间转移过渡
        container.style.opacity = 0;
        setTimeout(function () {
            var chatContainer = document.getElementById('feynman-chat-container');
            var footer = document.querySelector('#method-container > .flex.justify-between.items-center');

            if (type === 'normal') {
                title.innerText = '静思 (Normal)';
                tip.innerText = '基础记忆录帖';
                tip.className = 'font-sans text-[10px] text-ink-light bg-paper border border-paper-border px-2 py-0.5';
                input.classList.remove('hidden');
                chatContainer.classList.add('hidden');
                footer.classList.remove('hidden');
                input.placeholder = '记录简单的灵感、笔记或答案...\n适合名词解释与小概念。';
                input.value = '';
            } else if (type === 'feynman') {
                title.innerHTML = '辩析 <span class=\'text-seal text-xs font-bold bg-seal/10 px-1 ml-1\'>[费曼探讨]</span>';
                tip.innerText = '理查德[费曼探讨]输出技巧';
                tip.className = 'font-sans text-[10px] text-seal bg-paper border border-seal/30 px-2 py-0.5';

                // 隐藏原有的 textarea 和底部按钮，显示聊天 UI
                input.classList.add('hidden');
                footer.classList.add('hidden');
                chatContainer.classList.remove('hidden');
            } else if (type === 'polya') {
                title.innerHTML = '剥茧 <span class=\'text-jade text-xs font-bold bg-jade/10 px-1 ml-1\'>[波利亚解题]</span>';
                tip.innerText = '解构高数/线代重型题阵';
                tip.className = 'font-sans text-[10px] text-jade bg-paper border border-jade/30 px-2 py-0.5';

                input.classList.remove('hidden');
                chatContainer.classList.add('hidden');
                footer.classList.remove('hidden');
                input.value = '【理解局】(这题给了什么已知？最后要敲什么门？)\n▸ \n\n【寻桥局】(已知和未知之间，长得像以往做过的哪个定理/旧题？)\n▸ \n\n【陷阱防线】(命题人挖的最大的坑在哪一步？死局怎么活？)\n▸ ';
            }
            container.style.opacity = 1;
        }, 200);
    }

    // ==========================================
    // PDF 自动大纲解析与本地检索（交互层仍为演示数据，待接入 FTS 接口）
    // ==========================================
    var searchInput = document.getElementById('local-search-input');
    var tocContainer = document.getElementById('toc-container');
    var searchResults = document.getElementById('search-results-container');
    var resultContent = document.getElementById('search-results-content');
    var searchIcon = document.getElementById('search-icon');
    var clearBtn = document.getElementById('clear-search-btn');

    if (searchInput) {
        searchInput.addEventListener('keydown', function (e) {
            if (e.key === 'Enter') {
                var query = e.target.value.trim();
                if (query) {
                    performFts5Search(query);
                }
            }
        });

        searchInput.addEventListener('input', function (e) {
            if (e.target.value.trim().length > 0) {
                searchIcon.classList.add('hidden');
                clearBtn.classList.remove('hidden');
            } else {
                searchIcon.classList.remove('hidden');
                clearBtn.classList.add('hidden');
                if (searchResults && !searchResults.classList.contains('hidden')) {
                    clearSearchFn();
                }
            }
        });
    }

    function performFts5Search(query) {
        tocContainer.classList.add('hidden');
        searchResults.classList.remove('hidden');

        resultContent.innerHTML = [
            '<div class="p-8 flex flex-col items-center justify-center text-ink-light space-y-4">',
            '    <div class="relative w-8 h-8">',
            '        <div class="absolute inset-0 border-2 border-seal/30 rounded-full"></div>',
            '        <div class="absolute inset-0 border-2 border-seal rounded-full border-t-transparent animate-spin"></div>',
            '    </div>',
            '    <span class="font-sans text-xs tracking-widest">遍历 FTS5 本地索引中...</span>',
            '</div>'
        ].join('\n');

        setTimeout(function () {
            resultContent.innerHTML = [
                '<div class="px-6 py-2 border-b border-seal/20 flex justify-between items-center bg-seal/5 sticky top-0 z-10 backdrop-blur-sm">',
                '    <span class="font-sans text-[10px] text-seal tracking-widest font-bold">全卷检出 2 处笔墨</span>',
                '</div>',
                '<ul class="space-y-0">',
                '    <li>',
                '        <a href="/reader/' + SOURCE_ID + '?page=142" class="block px-6 py-4 border-b border-paper-border/50 hover:bg-paper transition-colors group">',
                '            <div class="flex justify-between font-sans text-xs text-ink-dark mb-2">',
                '                <span class="font-bold border-b border-transparent group-hover:border-seal transition-colors">书页 142</span>',
                '                <span class="text-ink-pale text-[10px] bg-paper-dark px-1 border border-paper-border">7.2 节</span>',
                '            </div>',
                '            <p class="font-serif text-sm text-ink-base leading-relaxed line-clamp-3">',
                '                ...当求导后导函数出现极点剧烈振荡时，<mark class="bg-seal-bg text-seal px-0.5 font-bold shadow-sm">' + query + '</mark>的极限根本不存在。此时法则会彻底失效...',
                '            </p>',
                '        </a>',
                '    </li>',
                '    <li>',
                '        <a href="/reader/' + SOURCE_ID + '?page=145" class="block px-6 py-4 border-b border-paper-border/50 hover:bg-paper transition-colors group">',
                '            <div class="flex justify-between font-sans text-xs text-ink-dark mb-2">',
                '                <span class="font-bold border-b border-transparent group-hover:border-seal transition-colors">书页 145</span>',
                '                <span class="text-ink-pale text-[10px] bg-paper-dark px-1 border border-paper-border">课后习题</span>',
                '            </div>',
                '            <p class="font-serif text-sm text-ink-base leading-relaxed line-clamp-3">',
                '                【注】避免盲目依赖<mark class="bg-seal-bg text-seal px-0.5 font-bold shadow-sm">' + query + '</mark>，在实战运用前，必须严格判定前置条件是否为 0/0 型或 ∞/∞ 型的不定式...',
                '            </p>',
                '        </a>',
                '    </li>',
                '    <li class="px-6 py-8 text-center border-t border-paper-border/30">',
                '        <span class="text-[10px] font-sans text-ink-pale tracking-widest">—— 已到达卷尾 ——</span>',
                '    </li>',
                '</ul>'
            ].join('\n');
        }, 800);
    }

    function clearSearchFn() {
        if (searchInput) searchInput.value = '';
        searchIcon.classList.add('hidden');
        clearBtn.classList.add('hidden');

        searchResults.classList.add('hidden');
        resultContent.innerHTML = '';
        tocContainer.classList.remove('hidden');
        searchInput.focus();
    }

    // 供 HTML 内联 onclick 调用
    window.toggleLeft = toggleLeft;
    window.toggleRight = toggleRight;
    window.toggleOdlPanel = toggleOdlPanel;
    window.setMethod = setMethod;
    window.clearSearchFn = clearSearchFn;
})();

// ==========================================
// 三栏入场动画（R0-3：自 reader.html 迁出）
// ==========================================
(function () {
    'use strict';

    document.addEventListener('DOMContentLoaded', function () {
        // Apply line-height for CJK typography
        document.body.classList.add('leading-[1.8]');

        var cols = [
            document.getElementById('sidebar-left'),
            document.querySelector('main.flex-1'),
            document.getElementById('sidebar-right')
        ];

        cols.forEach(function (col, i) {
            if (col) {
                col.style.opacity = '0';
                col.style.transform = i === 0 ? 'translateX(-24px)' : (i === 2 ? 'translateX(24px)' : 'translateY(16px)');

                // Stagger: 100ms, 200ms, 300ms
                setTimeout(function () {
                    col.style.transition = 'opacity var(--dur-flow) var(--ease-ink-drop), transform var(--dur-flow) var(--ease-spring-settle)';
                    col.style.opacity = '1';
                    col.style.transform = i === 0 || i === 2 ? 'translateX(0)' : 'translateY(0)';
                }, 100 * (i + 1));
            }
        });
    });

    // 内功心法: Cowan: WM capacity = 4±1 chunks; never show >4 buttons simultaneously
})();

// ==========================================
// 费曼对话（S4）：流式接入 /api/feynman/chat
// ==========================================
(function () {
    'use strict';

    var chatContainer = document.getElementById('feynman-chat-container');
    if (!chatContainer) return;

    var historyEl = document.getElementById('feynman-chat-history');
    var inputEl = document.getElementById('feynman-reply');
    var sendBtn = document.getElementById('feynman-send-btn');
    if (!historyEl || !inputEl || !sendBtn) return;

    // 端点由模板下传：以后换成 Java 代理路径时，只改 HTML 属性，不动 JS
    var endpoint = chatContainer.getAttribute('data-chat-endpoint') || '/api/feynman/chat';

    // 会话标识规则与服务端一致：feynman:{sourceId}:{page}
    // 同一页刷新后仍能续接历史（checkpoint 按 thread_id 存）
    var sourceEl = document.querySelector('[data-source-id]');
    var sourceId = sourceEl ? Number(sourceEl.dataset.sourceId || 0) : 0;
    var page = sourceEl ? Number(sourceEl.dataset.page || 1) : 1;
    var threadId = 'feynman:' + sourceId + ':' + page;

    var busy = false;
    var controller = null;

    function scrollToBottom() {
        historyEl.scrollTop = historyEl.scrollHeight;
    }

    /**
     * 所有模型输出一律走 textContent。
     * 模型可能被诱导输出 <script> 或 onerror=，用 innerHTML 拼接等于把 XSS 直接放进页面。
     */
    function makeEl(tag, className, text) {
        var node = document.createElement(tag);
        if (className) node.className = className;
        if (text) node.textContent = text;
        return node;
    }

    function appendUserBubble(text) {
        var row = makeEl('div', 'flex gap-2 justify-end');
        var bubble = makeEl(
            'div',
            'bg-paper border border-paper-border p-3 shadow-sm rounded-bl-lg rounded-br-sm rounded-tl-lg max-w-[85%]',
            text
        );
        bubble.classList.add('text-ink-dark');
        row.appendChild(bubble);
        historyEl.appendChild(row);
        scrollToBottom();
    }

    /** 返回一个 AI 气泡控制器：追加文字 / 改状态行 */
    function appendAiBubble() {
        var row = makeEl('div', 'flex gap-2 feynman-ai-in');
        row.appendChild(
            makeEl(
                'div',
                'w-6 h-6 rounded bg-seal text-paper flex items-center justify-center font-serif flex-shrink-0',
                '师'
            )
        );

        var box = makeEl(
            'div',
            'bg-seal/5 border border-seal/20 p-3 shadow-sm rounded-br-lg rounded-bl-sm rounded-tr-lg border-l-2 border-l-seal max-w-[85%]'
        );
        box.appendChild(makeEl('p', 'text-ink-dark font-bold text-xs mb-1 opacity-60', '论道设局：'));

        var body = makeEl('p', 'text-ink-dark whitespace-pre-wrap');
        var status = makeEl('p', 'text-[10px] text-ink-pale mt-1');

        box.appendChild(body);
        box.appendChild(status);
        row.appendChild(box);
        historyEl.appendChild(row);
        scrollToBottom();

        return {
            setStatus: function (text) {
                status.textContent = text || '';
                scrollToBottom();
            },
            appendText: function (text) {
                // 用 textContent 追加，天然转义，不做任何字符串拼接
                body.textContent += text;
                scrollToBottom();
            }
        };
    }

    function setBusy(next) {
        busy = next;
        sendBtn.textContent = busy ? '停止' : '回复 (Enter)';
        sendBtn.classList.toggle('bg-ink-dark', busy);
    }

    function handleFrame(frame, ui) {
        switch (frame.type) {
            case 'start':
                ui.setStatus('正在思考…');
                break;
            case 'token':
                ui.appendText(frame.text || '');
                break;
            case 'tool':
                ui.setStatus(frame.status === 'call' ? '正在查资料…' : '资料已就绪');
                break;
            case 'error':
                // LLM_NOT_CONFIGURED 是"演示模式"标记，不是故障，用不同措辞
                if (frame.code === 'LLM_NOT_CONFIGURED') {
                    ui.setStatus('演示模式：未配置模型');
                } else {
                    ui.setStatus('出错：' + (frame.message || '请稍后重试'));
                }
                break;
            case 'done':
                ui.setStatus(
                    frame.elapsedMs != null ? '用时 ' + (frame.elapsedMs / 1000).toFixed(1) + 's' : ''
                );
                break;
            default:
                // 未知帧忽略：向后兼容新增帧类型
                break;
        }
    }

    function readToken() {
        try {
            return sessionStorage.getItem('yanmo_token') || '';
        } catch (e) {
            // 隐私模式下 sessionStorage 可能抛错，按未登录处理
            return '';
        }
    }

    function send() {
        if (busy) return;
        var text = inputEl.value.trim();
        if (!text) return;

        inputEl.value = '';
        appendUserBubble(text);
        var ui = appendAiBubble();

        busy = true;
        setBusy(true);
        controller = new AbortController();

        var token = readToken();

        FeynmanStream.createChatStream({
            endpoint: endpoint,
            token: token,
            signal: controller.signal,
            body: {
                message: text,
                mode: 'document',
                sourceIds: sourceId ? [sourceId] : [],
                page: page,
                threadId: threadId
            },
            onFrame: function (frame) {
                handleFrame(frame, ui);
            },
            onParseError: function () {
                // 单帧坏掉不终止整轮：继续读，避免"网络抖一下就全丢"
                ui.setStatus('收到无法解析的数据，已忽略一帧');
            }
        }).then(
            function () {
                setBusy(false);
                controller = null;
            },
            function (err) {
                if (err && err.name === 'AbortError') {
                    ui.setStatus('已停止生成');
                } else if (err && (err.status === 401 || err.status === 403)) {
                    ui.setStatus('登录已过期，请重新登录后再试');
                } else if (err && err.code === 'LLM_NOT_CONFIGURED') {
                    ui.setStatus('演示模式：未配置模型');
                } else {
                    ui.setStatus('网络异常，请重试');
                }
                setBusy(false);
                controller = null;
            }
        );
    }

    sendBtn.addEventListener('click', function () {
        if (busy && controller) {
            controller.abort(); // 停止：保留已生成内容，不再追加
            return;
        }
        send();
    });

    inputEl.addEventListener('keydown', function (event) {
        // Shift+Enter 换行，Enter 直接发送；输入法组字期间不触发（isComposing）
        if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
            event.preventDefault();
            send();
        }
    });

    // ── 结丹入匣（S5）：两段式人工确认 ──────────────────────────────────
    // 第一次点击：生成草稿，按钮变成"确认入匣：<正面摘要>"；
    // 第二次点击：真正落库。中途不落库，避免模型写歪就污染复习库。
    var saveBtn = document.getElementById('save-card-btn');
    var saveLabel = saveBtn ? saveBtn.querySelector('span') : null;
    var saveEndpoint = chatContainer.getAttribute('data-save-endpoint') || '/api/feynman/save-card';
    var pendingPreview = null;
    var saving = false;

    function setSaveLabel(text, disabled) {
        if (!saveLabel) return;
        saveLabel.textContent = text;
        saveBtn.disabled = !!disabled;
        saveBtn.classList.toggle('opacity-60', !!disabled);
    }

    function postSave(confirm) {
        return fetch(saveEndpoint, {
            method: 'POST',
            headers: {
                'Content-Type': 'application/json',
                'Authorization': 'Bearer ' + readToken()
            },
            body: JSON.stringify({
                threadId: threadId,
                sourceId: sourceId,
                page: page,
                confirm: confirm
            })
        }).then(function (resp) {
            return resp.text().then(function (text) {
                var body = {};
                try {
                    body = JSON.parse(text);
                } catch (e) { /* 非 JSON 走默认文案 */ }
                if (!resp.ok) {
                    var err = new Error((body.error && body.error.message) || '保存失败');
                    err.status = resp.status;
                    err.code = body.error && body.error.code;
                    throw err;
                }
                return body;
            });
        });
    }

    if (saveBtn) {
        saveBtn.addEventListener('click', function () {
            if (saving) return;
            if (!sourceId) {
                setSaveLabel('需从文档页进入', false);
                return;
            }

            saving = true;

            if (!pendingPreview) {
                setSaveLabel('正在生成卡片…', true);
                postSave(false)
                    .then(function (body) {
                        pendingPreview = (body.data && body.data.preview) || {};
                        var front = (pendingPreview.front || '').slice(0, 12);
                        setSaveLabel('确认入匣：' + front, false);
                    })
                    .catch(function (err) {
                        var text = err.status === 401 || err.status === 403 ? '请先登录' : err.message || '保存失败';
                        setSaveLabel(text, false);
                    })
                    .then(function () {
                        saving = false;
                    });
                return;
            }

            setSaveLabel('正在入匣…', true);
            postSave(true)
                .then(function (body) {
                    var id = body.data && body.data.cardId;
                    setSaveLabel(id ? '已入匣 #' + id : '已入匣', false);
                    pendingPreview = null;
                })
                .catch(function (err) {
                    if (err.status === 409) {
                        pendingPreview = null;
                        setSaveLabel('确认已过期，请重试', false);
                    } else {
                        var text = err.status === 401 || err.status === 403 ? '请先登录' : '入匣失败，重试';
                        setSaveLabel(text, false);
                    }
                })
                .then(function () {
                    saving = false;
                });
        });
    }
})();
