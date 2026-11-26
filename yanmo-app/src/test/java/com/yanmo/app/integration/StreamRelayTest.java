package com.yanmo.app.integration;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 流式转发器测试：正常透传、断流补帧、空转超时三条路径。
 *
 * <p>这三条路径对应三种线上事故：
 * 正常（用户看到逐字输出）、上游崩溃（前端不能卡死）、模型卡住（必须超时）。
 * 全部用内存流验证，不需要真的起服务。</p>
 */
class StreamRelayTest {

    @Test
    void passes_bytes_through_and_detects_done() throws IOException {
        String upstream = """
                {"type": "start", "traceId": "abc12345", "threadId": "feynman:1:2"}
                {"type": "token", "text": "你提到"}
                {"type": "token", "text": "了可逆"}
                {"type": "done", "usage": null, "elapsedMs": 10}
                """;
        ByteArrayOutputStream downstream = new ByteArrayOutputStream();

        boolean sawDone = StreamRelay.relay(stream(upstream), downstream, 5000);

        assertTrue(sawDone);
        assertEquals(upstream, downstream.toString(StandardCharsets.UTF_8), "必须逐字节透传，不能改帧");
    }

    @Test
    void appends_error_and_done_when_upstream_truncates() throws IOException {
        String upstream = """
                {"type": "start", "traceId": "abc12345", "threadId": "feynman:1:2"}
                {"type": "token", "text": "说到一半"}
                """;
        ByteArrayOutputStream downstream = new ByteArrayOutputStream();

        boolean sawDone = StreamRelay.relay(stream(upstream), downstream, 5000);

        assertFalse(sawDone);
        String output = downstream.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("\"type\":\"error\""), output);
        assertTrue(output.contains("\"code\":\"INTERNAL\""), output);
        assertTrue(output.endsWith("{\"type\":\"done\",\"usage\":null,\"elapsedMs\":0}\n"), output);
    }

    @Test
    void idle_stream_times_out_with_ai_timeout_frame() throws Exception {
        // 第一块数据正常返回，之后“模型卡住”：read 一直阻塞，直到看门狗关闭流
        StallingStream upstream = new StallingStream(
                "{\"type\": \"start\", \"traceId\": \"abc12345\"}\n".getBytes(StandardCharsets.UTF_8));

        ByteArrayOutputStream downstream = new ByteArrayOutputStream();
        boolean sawDone = StreamRelay.relay(upstream, downstream, 100);

        assertFalse(sawDone);
        String output = downstream.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("\"code\":\"AI_TIMEOUT\""), output);
        assertTrue(output.endsWith("\"elapsedMs\":0}\n"), output);
    }

    private ByteArrayInputStream stream(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 模拟“上游卡住”的流：首块正常返回，之后阻塞直到 {@link #close()} 被调用。
     *
     * <p>为什么不用 {@link java.io.PipedInputStream}？
     * 它的阻塞 read 在 close 之后并不会立刻抛异常（内部靠 1 秒轮询，
     * 且关闭标记只在方法入口检查），测试会永久挂住——这是真实踩过的坑，
     * 所以这里用一个“可控闩锁”的替身：close 时放行阻塞线程，让它抛 IOException，
     * 与真实 HTTP 流被关闭时的行为一致。</p>
     */
    private static final class StallingStream extends java.io.InputStream {

        private final ByteArrayInputStream firstChunk;
        private final java.util.concurrent.CountDownLatch closed = new java.util.concurrent.CountDownLatch(1);
        private boolean firstChunkServed;

        private StallingStream(byte[] data) {
            this.firstChunk = new ByteArrayInputStream(data);
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int read = read(one, 0, 1);
            return read == -1 ? -1 : (one[0] & 0xff);
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (!firstChunkServed) {
                firstChunkServed = true;
                return firstChunk.read(buffer, offset, length);
            }
            try {
                closed.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            throw new IOException("stream closed by watchdog");
        }

        @Override
        public void close() {
            closed.countDown();
        }
    }
}
