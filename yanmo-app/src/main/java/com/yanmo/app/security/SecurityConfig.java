package com.yanmo.app.security;

import jakarta.servlet.DispatcherType;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * Spring Security 配置：两条过滤器链，各管一段路由。
 *
 * <h2>为什么要拆成两条链</h2>
 * <ul>
 *   <li>{@code /api/**}：面向浏览器，用 <b>用户 JWT</b> 认证；无状态；除登录外都要登录；</li>
 *   <li>其余路径（{@code /internal/v1/**}、{@code /healthz}、静态资源）：
 *       不经过用户认证。<b>内部接口的安全由 {@link InternalTokenFilter} 负责</b>，
 *       它在 Security 链之前执行，失败直接写 403 信封。</li>
 * </ul>
 * 如果把内部接口塞进 JWT 链，会出现“Python 调进来的请求被要求带用户 token”的荒诞结果。
 *
 * <h2>为什么关掉 CSRF</h2>
 * <p>CSRF 攻击依赖“浏览器自动携带 Cookie”。本项目用 Authorization 头放 token，
 * 浏览器不会自动附加，因此 CSRF 面不成立；关掉可以省去每个请求带 CSRF token 的麻烦。</p>
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain apiChain(HttpSecurity http,
                                        JwtAuthFilter jwtAuthFilter,
                                        RestAuthenticationEntryPoint entryPoint,
                                        RestAccessDeniedHandler deniedHandler) throws Exception {
        http.securityMatcher("/api/**")
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        /*
                         * 关键：放行异步/错误分发。
                         *
                         * StreamingResponseBody 结束时，容器会对同一请求做一次 ASYNC 分发；
                         * Spring Security 6 默认也会对这一趟做授权判断，但此时
                         * SecurityContext 已经清空（我们用的是无状态策略），
                         * 于是“已经通过 JWT 校验的流式请求”会被二次判成匿名 → Access Denied，
                         * 表现为浏览器端流被截断（chunked 编码没写完就断开）。
                         *
                         * 首次 REQUEST 分发已经完成认证与授权，后续内部分发无需再判。
                         */
                        .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                        // 预检请求不带 Authorization，必须放行，否则浏览器拿不到 CORS 头
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers("/api/auth/login").permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(deniedHandler))
                .addFilterBefore(jwtAuthFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    /**
     * 关掉 JwtAuthFilter 的“容器级自动注册”。
     *
     * <h2>为什么必须关</h2>
     * <p>Spring Boot 会把容器里每一个 {@code Filter} 类型的 Bean 自动注册到 Servlet 容器
     * （相当于“全局过滤器”），而我们在 {@link #apiChain} 里又手动把它加进了 Security 链。
     * 结果同一个过滤器执行两次：第一次写 401 响应并提交，第二次（Security 链内）
     * 再写一次就会抛 “response is already committed”。
     * 这类问题在日志里只表现为 “Unable to handle the Spring Security Exception”，
     * 排查成本极高，因此在这里显式禁用自动注册。</p>
     */
    @Bean
    public FilterRegistrationBean<JwtAuthFilter> jwtAuthFilterRegistration(JwtAuthFilter filter) {
        FilterRegistrationBean<JwtAuthFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * 兜底链：内部接口与运维探针。
     *
     * <p>{@code /internal/v1/**} 已由 {@link InternalTokenFilter} 守卫，
     * 这里 {@code permitAll} 是“交给前面的过滤器判断”，不是“不设防”。</p>
     */
    @Bean
    public SecurityFilterChain openChain(HttpSecurity http) throws Exception {
        http.csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
        return http.build();
    }
}
