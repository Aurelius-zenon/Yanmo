// Tracker page visualizations
(function() {
    // Heatmap rendering
    window.renderHeatmap = function(containerId, data) {
        const container = document.getElementById(containerId);
        if (!container) return;

        // Build 52-week x 7-day grid
        const today = new Date();
        const grid = {};

        // Map data to grid
        data.forEach(d => { grid[d.day] = d.reviews + Math.floor(d.focus_ms / 60000); });

        let html = '<div class="heatmap-grid">';
        // Month labels
        html += '<div class="heatmap-months">';
        const months = ['一月','二月','三月','四月','五月','六月','七月','八月','九月','十月','十一月','十二月'];
        for (let m = 0; m < 12; m++) {
            html += `<span class="heatmap-month-label">${months[m]}</span>`;
        }
        html += '</div>';

        // Day labels
        const dayLabels = ['一','','三','','五','','日'];

        html += '<div class="heatmap-body">';
        html += '<div class="heatmap-day-labels">';
        dayLabels.forEach(l => { html += `<span>${l}</span>`; });
        html += '</div>';

        html += '<div class="heatmap-cells">';
        for (let w = 51; w >= 0; w--) {
            html += '<div class="heatmap-week">';
            for (let d = 0; d < 7; d++) {
                const date = new Date(today);
                date.setDate(date.getDate() - (w * 7 + (6 - d)));
                const dateStr = date.toISOString().split('T')[0];
                const count = grid[dateStr] || 0;
                const level = count === 0 ? 0 : count <= 2 ? 1 : count <= 5 ? 2 : count <= 10 ? 3 : 4;
                html += `<div class="heatmap-cell heatmap-cell-${level}" title="${dateStr}: ${count} 活动"></div>`;
            }
            html += '</div>';
        }
        html += '</div></div></div>';

        container.innerHTML = html;
    };

    // Format milliseconds to human readable
    window.formatDuration = function(ms) {
        const hours = Math.floor(ms / 3600000);
        const mins = Math.floor((ms % 3600000) / 60000);
        if (hours > 0) return `${hours}h ${mins}m`;
        return `${mins}m`;
    };
})();
