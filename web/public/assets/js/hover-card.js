(function () {
  let hoverTimer = null;
  let hideTimer = null;
  let heroTimer = null;
  let currentHeroIdx = 0;

  function onReady(fn) {
    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', fn);
    } else {
      fn();
    }
  }

  function elFromTarget(target) {
    return target instanceof Element ? target : target?.parentElement || null;
  }

  function popup() {
    return document.getElementById('hs-hover-popup');
  }

  function hidePopup() {
    clearTimeout(hoverTimer);
    const el = popup();
    if (!el) return;
    el.classList.remove('is-visible');
  }

  function escapeHtml(s) {
    return String(s || '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
  }

  function showPopupForCard(cardEl) {
    if (window.innerWidth < 1024) return;
    const raw = cardEl.getAttribute('data-hover-card');
    if (!raw) return;
    let movie;
    try {
      movie = JSON.parse(raw);
    } catch {
      return;
    }

    const el = popup();
    if (!el) return;

    const cover = movie.thumbUrl || movie.posterUrl || '';
    const badges = (movie.langBadges || []).map((b) => `<span>${escapeHtml(b)}</span>`).join('');
    const cats = (movie.categories || []).slice(0, 3).map((c) => `<span>${escapeHtml(c)}</span>`).join('');

    el.innerHTML = `
      <div class="hs-hp-cover">
        <img src="${escapeHtml(cover)}" alt="${escapeHtml(movie.title)}">
      </div>
      <div class="hs-hp-body">
        <h4>${escapeHtml(movie.title)}</h4>
        <div class="hs-hp-orig">${escapeHtml(movie.originalTitle || movie.providerLabel)}</div>
        <div class="hs-hp-actions">
          <a href="${escapeHtml(movie.watchUrl)}" class="hs-btn-gold" data-spa>▶ Xem ngay</a>
          <button type="button" class="hs-btn-ghost" data-fav-card='${escapeHtml(raw)}'>♥ Thích</button>
          <a href="${escapeHtml(movie.detailUrl)}" class="hs-btn-ghost" data-spa>Chi tiết</a>
        </div>
        <div class="hs-hp-meta">
          <span>${escapeHtml(movie.quality || 'FHD')}</span>
          ${movie.year ? `<span>${movie.year}</span>` : ''}
          ${movie.episodeBadge ? `<span>${escapeHtml(movie.episodeBadge)}</span>` : ''}
          ${badges}${cats}
        </div>
      </div>
    `;

    const rect = cardEl.getBoundingClientRect();
    const popWidth = 340;
    const popHeight = 360;
    let left = rect.left + rect.width / 2 - popWidth / 2;
    let top = rect.top + rect.height / 2 - popHeight / 2;

    left = Math.max(14, Math.min(window.innerWidth - popWidth - 14, left));
    top = Math.max(82, Math.min(window.innerHeight - popHeight - 14, top));

    el.style.left = `${Math.round(left)}px`;
    el.style.top = `${Math.round(top)}px`;
    el.style.display = 'block';
    requestAnimationFrame(() => el.classList.add('is-visible'));
  }

  function initHeroCarousel() {
    clearInterval(heroTimer);
    const hero = document.getElementById('hs-hero');
    if (!hero) return;

    const slides = hero.querySelectorAll('[data-hero-slide]');
    const triggers = hero.querySelectorAll('[data-hero-trigger]');
    if (slides.length <= 1) return;

    const setSlide = (idx) => {
      currentHeroIdx = (idx + slides.length) % slides.length;
      slides.forEach((s, i) => s.classList.toggle('is-active', i === currentHeroIdx));
      triggers.forEach((t, i) => t.classList.toggle('is-active', i === currentHeroIdx));
    };

    triggers.forEach((t) => {
      t.addEventListener('click', () => {
        setSlide(Number(t.getAttribute('data-hero-trigger') || 0));
        clearInterval(heroTimer);
        heroTimer = setInterval(() => setSlide(currentHeroIdx + 1), 6500);
      });
    });

    heroTimer = setInterval(() => setSlide(currentHeroIdx + 1), 6500);
  }

  document.addEventListener('mouseover', (e) => {
    const t = elFromTarget(e.target);
    if (!t) return;
    const card = t.closest('.hs-movie-card[data-hover-card]');
    if (card) {
      clearTimeout(hideTimer);
      clearTimeout(hoverTimer);
      hoverTimer = setTimeout(() => showPopupForCard(card), 380);
      return;
    }
    if (t.closest('#hs-hover-popup')) {
      clearTimeout(hideTimer);
    }
  });

  document.addEventListener('mouseout', (e) => {
    const t = elFromTarget(e.target);
    if (!t) return;
    const leavingCard = t.closest('.hs-movie-card[data-hover-card]');
    const leavingPopup = t.closest('#hs-hover-popup');
    if (leavingCard || leavingPopup) {
      clearTimeout(hoverTimer);
      clearTimeout(hideTimer);
      hideTimer = setTimeout(hidePopup, 140);
    }
  });

  document.addEventListener('click', (e) => {
    const t = elFromTarget(e.target);
    if (!t) return;
    const scrollBtn = t.closest('[data-scroll-dir]');
    if (scrollBtn) {
      const dir = Number(scrollBtn.getAttribute('data-scroll-dir') || 1);
      const row = scrollBtn.parentElement?.querySelector('.hs-row-scroll');
      if (row) {
        row.scrollBy({ left: dir * Math.max(420, row.clientWidth * 0.78), behavior: 'smooth' });
      }
      return;
    }
    if (t.closest('#hs-hover-popup a')) {
      hidePopup();
    }
  });

  document.addEventListener('hs:page-loaded', () => {
    hidePopup();
    initHeroCarousel();
  });
  onReady(initHeroCarousel);
})();
