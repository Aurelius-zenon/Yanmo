// Ink button hover effect — GPU-accelerated gradient slide
(function() {
    const style = document.createElement('style');
    style.textContent = `
        .ink-btn {
            position: relative;
            display: inline-flex;
            align-items: center;
            justify-content: center;
            overflow: hidden;
            cursor: pointer;
            text-decoration: none;
            border: 1px solid var(--ink-dark);
            background: transparent;
            transition: border-color var(--dur-brush) var(--ease-ink-drop);
        }
        .ink-btn-text {
            position: relative;
            z-index: 2;
            font-family: 'Noto Serif SC', serif;
            letter-spacing: 0.15em;
            transition: color var(--dur-brush) var(--ease-ink-drop);
        }
        .ink-btn-bg {
            position: absolute;
            inset: 0;
            z-index: 1;
        }
        .ink-btn-bg::after {
            content: '';
            position: absolute;
            inset: 0;
            background: var(--ink-dark);
            transform: translateX(-101%);
            transition: transform 600ms cubic-bezier(0.19, 1, 0.22, 1);
            will-change: transform;
        }
        .ink-btn:hover .ink-btn-bg::after {
            transform: translateX(0);
        }
        .ink-btn:hover .ink-btn-text {
            color: var(--paper);
        }
        /* Variants */
        .ink-btn-seal { border-color: var(--seal); background: var(--seal); }
        .ink-btn-seal .ink-btn-text { color: var(--paper); }
        .ink-btn-seal .ink-btn-bg::after { background: var(--seal-light); }
        .ink-btn-jade { border-color: var(--jade); }
        .ink-btn-jade .ink-btn-bg::after { background: var(--jade); }
        /* Sizes */
        .ink-btn-sm { padding: 0.4rem 1rem; font-size: 0.8rem; }
        .ink-btn-md { padding: 0.6rem 1.8rem; font-size: 0.9rem; }
        .ink-btn-lg { padding: 0.75rem 2.5rem; font-size: 1rem; }
    `;
    document.head.appendChild(style);
})();
