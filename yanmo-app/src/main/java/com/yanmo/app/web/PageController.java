package com.yanmo.app.web;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

/**
 * 页面控制器（MVC，返回 Thymeleaf 视图名）。
 *
 * <h2>与 {@code api/} 包的分工</h2>
 * <ul>
 *   <li>{@code api/*}：返回 JSON，由 JWT 守卫，给浏览器里的 JS 调用；</li>
 *   <li>本控制器：返回 HTML 壳，<b>本身不带任何敏感数据</b>，因此放在 Security 的“开放链”里，
 *       无需登录即可访问。真正的鉴权发生在 JS 调 {@code /api/**} 的那一刻——
 *       没有 token 就拿 401，前端再跳回 {@code /login}。</li>
 * </ul>
 *
 * <p>这是典型的“SSR 壳 + 无状态 JWT API”结构：服务端只负责把页面和 JS 发出去，
 * 登录态完全由前端 {@code sessionStorage} 里的 JWT 决定，服务端不存 session。</p>
 */
@Controller
public class PageController {

    /** 首页：资料列表（数据由前端拉 {@code /api/documents}）。 */
    @GetMapping({"/", "/home"})
    public String home() {
        return "home";
    }

    /** 登录页：公开，表单提交到 {@code /api/auth/login} 换取 JWT。 */
    @GetMapping("/login")
    public String login() {
        return "login";
    }

    /**
     * 阅读页：把资料 id 下传给模板，写进 {@code <body data-source-id="...">}，
     * {@code reader-panel.js} 正是从这个属性取 sourceId 来拼 threadId 与请求体。
     */
    @GetMapping("/reader/{id}")
    public String reader(@PathVariable long id, Model model) {
        model.addAttribute("sourceId", id);
        return "reader";
    }

    /** 复习页：壳，数据由 {@code review-panel.js} 拉 {@code /api/cards/due}。 */
    @GetMapping("/review")
    public String review() {
        return "review";
    }

    /** 导入页：壳，上传由 {@code import-panel.js} POST 到 {@code /api/documents/import}。 */
    @GetMapping("/import")
    public String importPage() {
        return "import";
    }

    /** 专项对弈：暗色中盘，取今日到期卡逐题自评（数据由页面内脚本拉 /api/cards/due）。 */
    @GetMapping("/drill")
    public String drill() {
        return "drill";
    }

    /** 印迹：专注时长热力图（数据由页面内脚本拉 /api/focus/daily 与 /api/focus/stats）。 */
    @GetMapping("/tracker")
    public String tracker() {
        return "tracker";
    }
}
