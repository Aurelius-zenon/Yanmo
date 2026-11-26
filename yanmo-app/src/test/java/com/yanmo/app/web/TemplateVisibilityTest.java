package com.yanmo.app.web;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 页面可见性回归测试。
 *
 * <p>事故背景：`/static/style.css` 为了让旧站的“水墨转场”生效，把 {@code body} 设成
 * {@code opacity: 0}，只有 {@code body.page-ready} 才恢复可见。Python 旧站由
 * {@code page-transition.js} 在加载后加这个类；Java 的几个页面只引了 style.css 却没加类，
 * 结果 DOM 有内容、截图全白——从浏览器看就是“页面无法显示”。</p>
 *
 * <p>这条测试把「引了 style.css 就必须显式 page-ready」钉死，避免再出白屏。</p>
 */
class TemplateVisibilityTest {

    private static String read(String name) throws Exception {
        return new ClassPathResource("templates/" + name)
                .getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void pagesThatLoadSharedStyleCssMustBeMarkedPageReady() throws Exception {
        for (String page : new String[]{"review.html", "import.html", "reader.html"}) {
            String html = read(page);
            // 要么直接引 style.css，要么（新派页面）通过 fragments/base 的 head 片段间接引入
            assertThat(html).as("%s 应引用共享样式", page)
                    .satisfiesAnyOf(
                            h -> assertThat(h).contains("/static/style.css"),
                            h -> assertThat(h).contains("fragments/base :: head"));
            String bodyTag = html.substring(html.indexOf("<body"), html.indexOf('>', html.indexOf("<body")) + 1);
            assertThat(bodyTag).as("%s 的 body 必须含 page-ready，否则整页 opacity:0", page)
                    .contains("page-ready");
        }
    }

    @Test
    void pagesWithSelfContainedStylesDoNotUseSharedStyleCss() throws Exception {
        for (String page : new String[]{"home.html", "login.html"}) {
            assertThat(read(page)).as("%s 不应直接引 style.css（统一走 base 片段，避免 opacity:0 隐患）", page)
                    .doesNotContain("/static/style.css");
        }
    }
}
