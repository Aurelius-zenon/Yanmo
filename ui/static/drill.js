// Drill mode interactions
(function() {
    let drillStartTime = Date.now();
    let currentIndex = 0;

    window.drillFlip = function(idx) {
        const q = document.getElementById('drill-q-' + idx);
        const a = document.getElementById('drill-a-' + idx);
        const flipBtn = document.getElementById('drill-flip-' + idx);
        const nextBtn = document.getElementById('drill-next-' + idx);
        if (q) q.style.display = 'none';
        if (a) a.style.display = 'block';
        if (flipBtn) flipBtn.style.display = 'none';
        if (nextBtn) nextBtn.style.display = 'flex';
    };

    window.drillNext = function(cardId, idx) {
        const elapsed = Date.now() - drillStartTime;
        // Record via HTMX
        fetch('/htmx/drill/record', {
            method: 'POST',
            headers: {'Content-Type': 'application/x-www-form-urlencoded'},
            body: `card_id=${cardId}&elapsed_ms=${elapsed}`
        });

        // Hide current, show next
        const current = document.getElementById('drill-item-' + idx);
        const next = document.getElementById('drill-item-' + (idx + 1));
        const remaining = document.getElementById('drill-remaining');

        if (current) current.style.display = 'none';
        if (next) {
            next.style.display = 'block';
            currentIndex = idx + 1;
            drillStartTime = Date.now();
        } else {
            // All done
            const doneEl = document.getElementById('drill-done');
            if (doneEl) doneEl.style.display = 'block';
        }

        if (remaining) {
            const total = parseInt(remaining.dataset.total || '0');
            remaining.textContent = `${total - currentIndex - 1}`;
        }
    };

    // Keyboard: Space to flip, Enter to next
    document.addEventListener('keydown', function(e) {
        if (e.target.tagName === 'INPUT' || e.target.tagName === 'TEXTAREA') return;
        if (e.code === 'Space') {
            e.preventDefault();
            const flipBtn = document.getElementById('drill-flip-' + currentIndex);
            if (flipBtn && flipBtn.style.display !== 'none') flipBtn.click();
        }
    });
})();
