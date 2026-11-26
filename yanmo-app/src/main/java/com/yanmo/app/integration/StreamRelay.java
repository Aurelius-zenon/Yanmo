package com.yanmo.app.integration;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * NDJSON 流式转发器：逐块拷贝 + 空转看门狗 + 断流补帧。
 *
 * <h2>为什么不直接 {@code in.transferTo(out)}</h2>
 * <p>三个理由，每个都对应一个真实的线上问题：
 * <ol>
 *   <li><b>flush</b>：{@code transferTo} 不会主动 flush，中间层（Tomcat/Nginx）
 *       会攒够缓冲区才发出去，前端看到的就是“卡住十几秒后突然一大段”——流式名存实亡；</li>
 *   <li><b>看门狗</b>：上游模型卡住时 {@code read()} 会一直阻塞，
 *       用户只能看着光标转圈。需要一个旁路线程监控“多久没数据”，超时就主动断开；</li>
 *   <li><b>协议完整性</b>：契约要求流必须以 {@code done} 结束。
 *       上游崩溃/断流时，Java 必须补上 {@code error + done}，
 *       否则前端会永远停在“生成中”。</li>
 * </ol></p>
 *
 * <h2>补帧策略</h2>
 * <ul>
 *   <li>空转超时 → {@code {"type":"error","code":"AI_TIMEOUT",...}} + done；</li>
 *   <li>上游提前 EOF（没见到 done）→ {@code {"type":"error","code":"INTERNAL",...}} + done；</li>
 *   <li>写下游失败（用户关页面）→ 直接放弃，不再补帧（没人收）。</li>
 * </ul>
 */
public final class StreamRelay {

    private static final byte[] DONE_MARKER_1 = "\"type\":\"done\"".getBytes(StandardCharsets.UTF_8);
    private static final byte[] DONE_MARKER_2 = "\"type\": \"done\"".getBytes(StandardCharsets.UTF_8);

    private StreamRelay() {
    }

    /**
     * 执行转发。
     *
     * @param upstream 上游响应体（由本方法负责关闭）
     * @param downstream 下游响应体（由容器管理，不关闭）
     * @param idleTimeoutMs 多久没有新数据判定为“卡死”
     * @return true 表示正常结束（收到了 done）；false 表示发生过补帧
     */
    public static boolean relay(InputStream upstream, OutputStream downstream, long idleTimeoutMs) {
        DoneWatcher watcher = new DoneWatcher();
        AtomicLong lastActivity = new AtomicLong(System.currentTimeMillis());
        AtomicBoolean watchdogFired = new AtomicBoolean(false);

        ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ndjson-watchdog");
            thread.setDaemon(true);
            return thread;
        });
        ScheduledFuture<?> future = watchdog.scheduleAtFixedRate(() -> {
            if (System.currentTimeMillis() - lastActivity.get() > idleTimeoutMs) {
                watchdogFired.set(true);
                try {
                    // 关闭流会让阻塞中的 read() 抛异常，从而跳出循环
                    upstream.close();
                } catch (IOException ignored) {
                    // 已经关了
                }
            }
        }, 1, 1, TimeUnit.SECONDS);

        boolean sawDoneAtEnd = false;
        try (upstream) {
            byte[] buffer = new byte[2048];
            int read;
            while ((read = upstream.read(buffer)) != -1) {
                lastActivity.set(System.currentTimeMillis());
                watcher.feed(buffer, read);
                downstream.write(buffer, 0, read);
                downstream.flush();
            }
            sawDoneAtEnd = watcher.doneSeen();
            if (!sawDoneAtEnd) {
                // 上游正常关闭但没发 done：属于服务端违约，补一帧让前端能收尾
                writeErrorAndDone(downstream, "INTERNAL", "连接中断，请重试");
            }
        } catch (IOException readOrWriteFailure) {
            // 区分“上游超时”与“用户断开”：用户断开时下游写会失败，补帧也写不进去
            if (watchdogFired.get()) {
                safeWriteErrorAndDone(downstream, "AI_TIMEOUT", "生成超时，请重试");
            } else if (!watcher.doneSeen()) {
                safeWriteErrorAndDone(downstream, "INTERNAL", "连接中断，请重试");
            }
        } finally {
            future.cancel(true);
            watchdog.shutdownNow();
        }
        return sawDoneAtEnd;
    }

    private static void safeWriteErrorAndDone(OutputStream downstream, String code, String message) {
        try {
            writeErrorAndDone(downstream, code, message);
        } catch (IOException ignored) {
            // 下游已断开（用户关页面），没人接收补帧，静默结束
        }
    }

    private static void writeErrorAndDone(OutputStream downstream, String code, String message) throws IOException {
        String payload = "{\"type\":\"error\",\"code\":\"" + code + "\",\"message\":\"" + message + "\"}\n"
                + "{\"type\":\"done\",\"usage\":null,\"elapsedMs\":0}\n";
        downstream.write(payload.getBytes(StandardCharsets.UTF_8));
        downstream.flush();
    }

    /**
     * 用“滚动窗口”检测流里是否出现过 done 帧。
     *
     * <p>为什么不能简单地把每个 chunk 转成字符串再 contains？
     * 一个 UTF-8 汉字可能被切在两个 chunk 之间，先解码会得到乱码；
     * 而 JSON 的 {@code "type": "done"} 本身是纯 ASCII，
     * 直接在字节层面搜是关键帧检测最稳的做法。窗口保留 32 字节，覆盖关键字跨块的情况。</p>
     */
    static final class DoneWatcher {

        private final byte[] carry = new byte[32];
        private int carryLength;
        private boolean doneSeen;

        void feed(byte[] chunk, int length) {
            if (doneSeen) {
                return;
            }
            byte[] window = new byte[carryLength + length];
            System.arraycopy(carry, 0, window, 0, carryLength);
            System.arraycopy(chunk, 0, window, carryLength, length);

            if (contains(window, DONE_MARKER_1) || contains(window, DONE_MARKER_2)) {
                doneSeen = true;
                return;
            }
            // 保留尾部，供下一个 chunk 拼接
            int keep = Math.min(carry.length, window.length);
            System.arraycopy(window, window.length - keep, carry, 0, keep);
            carryLength = keep;
        }

        boolean doneSeen() {
            return doneSeen;
        }

        private static boolean contains(byte[] haystack, byte[] needle) {
            outer:
            for (int i = 0; i + needle.length <= haystack.length; i++) {
                for (int j = 0; j < needle.length; j++) {
                    if (haystack[i + j] != needle[j]) {
                        continue outer;
                    }
                }
                return true;
            }
            return false;
        }
    }
}
