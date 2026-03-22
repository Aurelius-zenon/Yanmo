// Review page interactions
(function() {
    let cardStartTime = Date.now();

    // Update elapsed_ms before HTMX sends rating
    document.body.addEventListener('htmx:beforeRequest', function(e) {
        const el = document.querySelector('.elapsed-input');
        if (el) el.value = Date.now() - cardStartTime;
    });

    // Reset timer after new card loads
    document.body.addEventListener('htmx:afterSwap', function(e) {
        if (e.detail.target && e.detail.target.id === 'review-area') {
            cardStartTime = Date.now();
        }
    });

    // Keyboard shortcuts
    document.addEventListener('keydown', function(e) {
        if (e.target.tagName === 'INPUT' || e.target.tagName === 'TEXTAREA') return;

        const flipBtn = document.getElementById('flip-btn');
        const ratingBtns = document.querySelectorAll('.btn-rating');

        if (e.code === 'Space' && flipBtn) {
            e.preventDefault();
            flipBtn.click();
        }
        // 1-4 for ratings
        if (e.key >= '1' && e.key <= '4' && ratingBtns.length > 0) {
            const idx = parseInt(e.key) - 1;
            if (ratingBtns[idx]) ratingBtns[idx].click();
        }
    });

    // Card flip
    window.flipCard = function(cardId) {
        const front = document.getElementById('front-' + cardId);
        const back = document.getElementById('back-' + cardId);
        const flipBtn = document.getElementById('flip-btn');
        const ratingSection = document.getElementById('rating-section');
        if (front) front.style.display = 'none';
        if (back) back.style.display = 'block';
        if (flipBtn) flipBtn.style.display = 'none';
        if (ratingSection) ratingSection.style.display = 'block';
    };
})();
