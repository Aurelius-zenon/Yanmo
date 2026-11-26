package com.yanmo.app.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Web MVC 装配：静态资源映射。
 *
 * <p>核心设计：<b>复用 Python 侧 {@code ui/static} 里的 JS，而不是拷一份到 Java 资源目录</b>。
 * 这样 {@code reader-panel.js / feynman-stream.js}（S4 交付物、已有 Node 单测覆盖）
 * 只有一份来源，改一处两端同时生效，不会出现“Python 页面行为对、Java 页面行为错”的幽灵。</p>
 *
 * <h2>查找顺序</h2>
 * <ol>
 *   <li>{@code yanmo.static-dir} 指向的外部目录（默认 {@code ../ui/static}）——命中即用；</li>
 *   <li>jar 内的 {@code classpath:/static/}——兜底，保证打包后自包含也能跑。</li>
 * </ol>
 *
 * <p>{@code setCachePeriod(0)}：学习阶段不缓存浏览器，改完 JS 刷新即生效，
 * 省去每次“清缓存再试”的心智负担。生产部署应改回正数或用版本化文件名。</p>
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final YanmoProperties props;

    public WebConfig(YanmoProperties props) {
        this.props = props;
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        List<String> locations = new ArrayList<>();

        String dir = props.staticDir();
        if (dir != null && !dir.isBlank()) {
            Path p = Path.of(dir).toAbsolutePath().normalize();
            if (Files.isDirectory(p)) {
                // 末尾的 "/" 不能省：ResourceHandler 要求目录 location 以分隔符结尾
                locations.add("file:" + p + "/");
            }
        }
        locations.add("classpath:/static/");

        registry.addResourceHandler("/static/**")
                .addResourceLocations(locations.toArray(String[]::new))
                .setCachePeriod(0);
    }
}
