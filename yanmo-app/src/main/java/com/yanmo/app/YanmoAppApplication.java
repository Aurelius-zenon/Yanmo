package com.yanmo.app;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * yanmo-app 启动类。
 *
 * <p>为什么这个类只有几行？
 * Spring Boot 的约定是：启动类只负责“告诉框架从哪个包开始扫描”。
 * 具体能力（Web、Security、JDBC、配置）都由 starter 与 {@code @Configuration} 提供，
 * 启动类里堆代码会让入口变成一个没人敢动的上帝类（R0 重构把 ui/app.py 从 700 行压到 28 行，
 * 就是同一个道理）。</p>
 *
 * <p>{@code @ConfigurationPropertiesScan} 让 {@code YanmoProperties} 这类
 * “带类型的安全配置”无需逐个 {@code @EnableConfigurationProperties}。</p>
 *
 * <p>为什么排除 {@code UserDetailsServiceAutoConfiguration}？
 * 它会在启动日志里生成一个随机的 “security password” 内存用户。
 * 我们的认证完全由 JWT 过滤器负责，这个用户既用不上、又会让日志显得“好像有默认口令”，
 * 属于典型的噪音，直接关掉。</p>
 */
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@ConfigurationPropertiesScan
public class YanmoAppApplication {

    public static void main(String[] args) {
        SpringApplication.run(YanmoAppApplication.class, args);
    }
}
