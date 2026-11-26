package com.yanmo.app.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 应用配置（前缀 {@code yanmo.*}），与 {@code src/main/resources/application.yml} 一一对应。
 *
 * <p>为什么用 record 而不是一堆 {@code @Value}？
 * 1. 类型安全：拼错字段会在启动时报错，而不是运行到那行才 NPE；
 * 2. 可测试：单元测试直接 {@code new YanmoProperties(...)}，不必起 Spring 容器；
 * 3. 不可变：配置是启动期常量，运行期改它只会制造“一半新一半旧”的幽灵 bug。</p>
 *
 * <p>注意：Spring Boot 3 的构造器绑定对 record 的支持要求参数名与配置键一致，
 * 因此 {@code db-path} 对应 {@code dbPath}（kebab-case → camelCase 由框架完成）。</p>
 */
@ConfigurationProperties(prefix = "yanmo")
public record YanmoProperties(
        /** app.db 的绝对或相对路径；相对路径以“启动进程的工作目录”为基准。 */
        String dbPath,
        /** Python 侧解析缓存目录：data/cache/{sourceId}/odl_elements.json。 */
        String cacheDir,
        /** 登录口令；为空时登录接口直接拒绝（fail closed，绝不“没配就放行”）。 */
        String appPassword,
        /** JWT 签名密钥；为空时启动生成一次性随机密钥并在日志里告警。 */
        String jwtSecret,
        /** JWT 有效期（分钟）。 */
        long jwtExpireMinutes,
        /** 内网接口共享令牌：Python → Java、Java → Python 都靠它。 */
        String internalToken,
        /** 下游 AI 服务的连接参数。 */
        Ai ai,
        /**
         * 前端静态资源目录（外部文件系统）。
         *
         * <p>默认指向仓库根下的 {@code ui/static}——也就是 Python 侧那套已被 S4 验证过的
         * {@code reader-panel.js / feynman-stream.js}。复用而不是拷贝的原因：
         * JS 只有一份来源，改一处两端同时生效，避免“Java 页面和 Python 页面行为不一致”的幽灵。
         * 该目录不存在时自动回退到 jar 内的 {@code classpath:/static/}。</p>
         */
        String staticDir,
        /**
         * 启动时若 {@code sources} 表为空，是否播种一份示例 markdown 资料。
         *
         * <p>学习项目首次启动希望“打开就有东西看”，所以默认开启；
         * 已存在任意资料时不会重复播种（幂等）。生产部署设为 false。</p>
         */
        boolean seedSample
) {

    /**
     * AI 服务（yanmo-ai，:8090）配置。
     *
     * @param baseUrl            形如 http://127.0.0.1:8090
     * @param token              调用 AI 时携带的 X-Internal-Token；留空则回退到 {@code yanmo.internal-token}
     * @param connectTimeoutMs   建连超时：AI 挂了要“快速失败”，不能让用户干等
     * @param readTimeoutMs      非流式请求的整体超时
     * @param streamIdleTimeoutMs 流式请求“多久没有新数据就判死”
     */
    public record Ai(
            String baseUrl,
            String token,
            long connectTimeoutMs,
            long readTimeoutMs,
            long streamIdleTimeoutMs
    ) {
    }
}
