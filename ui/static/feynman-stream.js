/*
 * 费曼流式客户端（S4）
 *
 * 为什么单独成文件，不直接写进 reader-panel.js？
 *   1. 这里的逻辑是"纯传输 + 解析"，不碰 DOM，可以在 Node 里单测；
 *   2. JSONL 的行缓冲是最容易出错的部分（半包、多字节被切开），
 *      独立出来后用真实 chunk 边界验证，比在浏览器里肉眼观察可靠；
 *   3. reader-panel.js 只负责"把帧画到页面上"，职责清晰。
 *
 * 协议：contracts/stream-frames.md
 *   start → (token | tool)* → (error)? → done
 */
(function (root) {
    'use strict';

    /**
     * 创建一个「按行」解码器。
     *
     * 网络分块不保证按行到达：一次 read() 可能拿到半行，也可能一次拿到三行。
     * 所以必须自己缓冲，只把完整的 '\n' 之前的内容交给 JSON.parse。
     *
     * @param {(frame: object) => void} onFrame 解析成功的回调
     * @param {(raw: string, err: Error) => void} [onParseError] 脏行回调（不抛，避免一条坏行毁掉整轮）
     */
    function createJsonlDecoder(onFrame, onParseError) {
        var buffer = '';

        function emit(line) {
            var trimmed = line.trim();
            if (!trimmed) return;
            try {
                onFrame(JSON.parse(trimmed));
            } catch (err) {
                if (onParseError) onParseError(trimmed, err);
            }
        }

        return {
            push: function (text) {
                buffer += text;
                var index;
                while ((index = buffer.indexOf('\n')) >= 0) {
                    emit(buffer.slice(0, index));
                    buffer = buffer.slice(index + 1);
                }
            },
            /** 流结束时调用：处理最后一行没有换行符的情况 */
            flush: function () {
                if (buffer.trim()) emit(buffer);
                buffer = '';
            },
            /** 仅用于调试/单测：查看还没成行的残余 */
            pending: function () {
                return buffer;
            }
        };
    }

    /**
     * 发起流式请求并把帧交给 onFrame。
     *
     * 为什么不复用一个全局 AbortController？
     *   abort 之后 controller 不可复用；每轮新建一个，语义清晰。
     *
     * @returns {Promise<void>} 流结束（或被 abort）后 resolve；网络/HTTP 错误 reject
     */
    function createChatStream(options) {
        var endpoint = options.endpoint;
        var token = options.token || '';
        var signal = options.signal;

        var headers = {
            'Content-Type': 'application/json',
            'Accept': 'application/x-ndjson'
        };
        // 用户态凭据：Java 侧校验 JWT，再由 Java 用内部 token 转发给 AI 服务。
        // 前端绝不持有内部 token——那是服务间凭据。
        if (token) headers['Authorization'] = 'Bearer ' + token;

        return fetch(endpoint, {
            method: 'POST',
            headers: headers,
            body: JSON.stringify(options.body || {}),
            credentials: 'same-origin',
            signal: signal
        }).then(function (response) {
            if (!response.ok) {
                // 后端错误是 JSON 信封（非流），这里读一次即可
                return response.text().then(function (text) {
                    var code = 'HTTP_' + response.status;
                    var message = '请求失败';
                    try {
                        var body = JSON.parse(text);
                        if (body && body.error) {
                            code = body.error.code || code;
                            message = body.error.message || message;
                        }
                    } catch (e) { /* 非 JSON 就保留默认文案 */ }
                    var err = new Error(message);
                    err.status = response.status;
                    err.code = code;
                    throw err;
                });
            }

            if (!response.body || !response.body.getReader) {
                throw new Error('当前浏览器不支持流式响应');
            }

            var reader = response.body.getReader();
            // stream: true 让 TextDecoder 自己处理"多字节字符被 chunk 切开"的情况，
            // 否则中文会被解成乱码（一个汉字 3 字节，可能跨两个 chunk）。
            var textDecoder = new TextDecoder('utf-8');
            var jsonl = createJsonlDecoder(options.onFrame, options.onParseError);

            function pump() {
                return reader.read().then(function (result) {
                    if (result.done) {
                        jsonl.push(textDecoder.decode());
                        jsonl.flush();
                        return;
                    }
                    jsonl.push(textDecoder.decode(result.value, { stream: true }));
                    return pump();
                });
            }

            return pump();
        });
    }

    root.FeynmanStream = {
        createJsonlDecoder: createJsonlDecoder,
        createChatStream: createChatStream
    };
})(typeof window !== 'undefined' ? window : globalThis);
