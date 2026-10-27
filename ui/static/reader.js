/* reader.js — PDF reader interactions */
(function () {
  const container = document.getElementById('page-container');
  const img = document.getElementById('page-img');
  const svg = document.getElementById('annotation-svg');
  const selectBox = document.getElementById('select-box');
  const sourceId = container.dataset.sourceId;
  const currentPage = parseInt(container.dataset.page);
  const pageCount = parseInt(container.dataset.pageCount);

  let activeColor = '#FBBF24';
  let drawing = false;
  let startX = 0, startY = 0;

  // Sync SVG overlay position to match the image
  function syncSvg() {
    const rect = img.getBoundingClientRect();
    const cRect = container.getBoundingClientRect();
    svg.style.left = (rect.left - cRect.left) + 'px';
    svg.style.top = (rect.top - cRect.top) + 'px';
    svg.style.width = rect.width + 'px';
    svg.style.height = rect.height + 'px';
  }
  img.addEventListener('load', syncSvg);
  window.addEventListener('resize', syncSvg);
  container.addEventListener('scroll', syncSvg);
  syncSvg();

  // Tool buttons
  document.querySelectorAll('[id^="tool-highlight"]').forEach(btn => {
    btn.addEventListener('click', () => {
      document.querySelectorAll('[id^="tool-highlight"]').forEach(b =>
        b.classList.remove('tool-active'));
      btn.classList.add('tool-active');
      activeColor = btn.dataset.color;
    });
  });
  // Default active
  const defaultBtn = document.getElementById('tool-highlight');
  if (defaultBtn) defaultBtn.classList.add('tool-active');

  // Normalize mouse coords to 0-1 relative to image
  function normalize(e) {
    const rect = img.getBoundingClientRect();
    return {
      x: Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width)),
      y: Math.max(0, Math.min(1, (e.clientY - rect.top) / rect.height)),
    };
  }

  // Mouse drawing
  container.addEventListener('mousedown', (e) => {
    if (e.target.closest('.ann-rect')) return;
    e.preventDefault();
    drawing = true;
    const p = normalize(e);
    startX = p.x;
    startY = p.y;
    selectBox.style.display = 'block';
    updateSelectBox(startX, startY, startX, startY);
  });

  container.addEventListener('mousemove', (e) => {
    if (!drawing) return;
    const p = normalize(e);
    updateSelectBox(startX, startY, p.x, p.y);
  });

  container.addEventListener('mouseup', (e) => {
    if (!drawing) return;
    drawing = false;
    selectBox.style.display = 'none';
    const p = normalize(e);
    const x0 = Math.min(startX, p.x), y0 = Math.min(startY, p.y);
    const x1 = Math.max(startX, p.x), y1 = Math.max(startY, p.y);
    // Ignore tiny drags
    if (x1 - x0 < 0.01 || y1 - y0 < 0.005) return;
    createAnnotation(x0, y0, x1, y1);
  });

  function updateSelectBox(sx, sy, ex, ey) {
    const rect = img.getBoundingClientRect();
    const cRect = container.getBoundingClientRect();
    const offX = rect.left - cRect.left;
    const offY = rect.top - cRect.top;
    const x0 = Math.min(sx, ex), y0 = Math.min(sy, ey);
    const x1 = Math.max(sx, ex), y1 = Math.max(sy, ey);
    selectBox.style.left = (offX + x0 * rect.width) + 'px';
    selectBox.style.top = (offY + y0 * rect.height) + 'px';
    selectBox.style.width = ((x1 - x0) * rect.width) + 'px';
    selectBox.style.height = ((y1 - y0) * rect.height) + 'px';
    selectBox.style.borderColor = activeColor;
  }

  function createAnnotation(x0, y0, x1, y1) {
    const form = new FormData();
    form.append('source_id', sourceId);
    form.append('page_number', currentPage);
    form.append('ann_type', 'highlight');
    form.append('color', activeColor);
    form.append('x0', x0.toFixed(4));
    form.append('y0', y0.toFixed(4));
    form.append('x1', x1.toFixed(4));
    form.append('y1', y1.toFixed(4));
    fetch('/htmx/annotation', { method: 'POST', body: form })
      .then(r => r.text())
      .then(html => {
        svg.innerHTML = html;
        bindAnnotationClicks();
        refreshAnnotationList();
      });
  }

  function bindAnnotationClicks() {
    svg.querySelectorAll('.ann-rect').forEach(rect => {
      rect.addEventListener('click', (e) => {
        e.stopPropagation();
        const id = rect.dataset.id;
        const content = rect.dataset.content || '';
        showSelectedText(content, id);
      });
    });
  }

  function showSelectedText(text, annId) {
    const area = document.getElementById('selected-text-area');
    const content = document.getElementById('selected-text-content');
    area.style.display = 'block';
    content.textContent = text;
    document.getElementById('form-ann-id').value = annId || '0';
    document.getElementById('form-back').value = text;
    // Auto-fill front with first line
    if (text) {
      const first = text.split('\n')[0].substring(0, 80);
      document.getElementById('form-front').value = first + '…？';
    }
  }

  function refreshAnnotationList() {
    fetch(`/htmx/annotations/${sourceId}/${currentPage}`)
      .then(r => r.text())
      .then(html => {
        // Parse annotation data from SVG for the sidebar list
        const parser = new DOMParser();
        const doc = parser.parseFromString(
          `<svg xmlns="http://www.w3.org/2000/svg">${html}</svg>`, 'image/svg+xml');
        const rects = doc.querySelectorAll('rect');
        const list = document.getElementById('annotation-list');
        list.innerHTML = '';
        rects.forEach(r => {
          const li = document.createElement('li');
          li.className = 'annotation-item';
          const text = r.getAttribute('data-content') || '(无文本)';
          const id = r.getAttribute('data-id');
          li.innerHTML = `
            <span class="ann-color" style="background:${r.getAttribute('stroke')}"></span>
            <span class="ann-text">${text.substring(0, 40)}</span>
            <button class="btn-small btn-error ann-delete" data-id="${id}">删</button>
          `;
          list.appendChild(li);
        });
        // Bind delete buttons
        list.querySelectorAll('.ann-delete').forEach(btn => {
          btn.addEventListener('click', () => deleteAnnotation(btn.dataset.id));
        });
      });
  }

  function deleteAnnotation(annId) {
    fetch(`/htmx/annotation/${annId}?source_id=${sourceId}&page_number=${currentPage}`, {
      method: 'DELETE'
    }).then(r => r.text()).then(html => {
      svg.innerHTML = html;
      bindAnnotationClicks();
      refreshAnnotationList();
    });
  }

  // Page jump
  const jumpInput = document.getElementById('page-jump');
  if (jumpInput) {
    jumpInput.addEventListener('change', () => {
      const p = parseInt(jumpInput.value);
      if (p >= 1 && p <= pageCount) {
        window.location.href = `/reader/${sourceId}?page=${p}`;
      }
    });
  }

  // Keyboard navigation
  document.addEventListener('keydown', (e) => {
    if (e.target.tagName === 'INPUT' || e.target.tagName === 'TEXTAREA') return;
    if (e.key === 'ArrowLeft' && currentPage > 1) {
      window.location.href = `/reader/${sourceId}?page=${currentPage - 1}`;
    } else if (e.key === 'ArrowRight' && currentPage < pageCount) {
      window.location.href = `/reader/${sourceId}?page=${currentPage + 1}`;
    }
  });

  // Initial load: bind clicks on annotations loaded via HTMX
  document.body.addEventListener('htmx:afterSwap', (e) => {
    if (e.detail.target.id === 'annotation-overlay') {
      svg.innerHTML = e.detail.target.innerHTML;
      e.detail.target.innerHTML = '';
      bindAnnotationClicks();
      refreshAnnotationList();
    }
  });
})();