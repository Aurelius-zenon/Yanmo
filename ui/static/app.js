function initFlowStarter() {
    const enterBtn = document.getElementById('enter-flow');
    const starterScreen = document.getElementById('flow-starter');
    const mainDashboard = document.getElementById('main-dashboard');

    if (enterBtn && starterScreen && mainDashboard) {
        if (sessionStorage.getItem('flowStarted') === 'true') {
            // 已见过心流起子：直接隐藏，主面板立即就绪
            starterScreen.style.display = 'none';
            mainDashboard.classList.remove('opacity-0', 'scale-95');
            mainDashboard.classList.add('opacity-100', 'scale-100');
            mainDashboard.style.transition = 'none';
        } else {
            // 首次进入：显示心流起子
            document.body.style.opacity = '1';

            enterBtn.addEventListener('click', () => {
                starterScreen.classList.add('ink-dissolve');
                document.body.classList.add('pillow-pause');

                setTimeout(() => {
                    starterScreen.style.display = 'none';
                }, 1200);

                setTimeout(() => {
                    document.body.classList.remove('pillow-pause');
                    mainDashboard.classList.remove('opacity-0', 'scale-95');
                    mainDashboard.classList.add('opacity-100', 'scale-100');
                    sessionStorage.setItem('flowStarted', 'true');
                }, 2000);
            });
        }
    }
}

document.addEventListener('DOMContentLoaded', () => {
    initFlowStarter();
    // hx-boost 返回首页时 DOMContentLoaded 不重发，需监听 afterSwap
    document.body.addEventListener('htmx:afterSwap', initFlowStarter);

    // 搜索框快捷键绑定 (Cmd+K / Ctrl+K)
    document.addEventListener('keydown', (e) => {
        if ((e.metaKey || e.ctrlKey) && e.key === 'k') {
            e.preventDefault();
            const searchInput = document.querySelector('input[type="text"]');
            if (searchInput) searchInput.focus();
        }
    });
});
