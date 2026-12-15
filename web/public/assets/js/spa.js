(function () {
  let suggestTimer = null;
  let prefetchTimer = null;
  let activeNavAbort = null;
  const spaCache = new Map();
  const SPA_CACHE_TTL_MS = 45_000;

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

  function progressStart() {
    const bar = document.getElementById('hs-progress-bar');
    if (!bar) return;
    bar.style.width = '28%';
    bar.classList.add('is-active');
    requestAnimationFrame(() => {
      bar.style.width = '76%';
    });
  }

  function progressDone() {
    const bar = document.getElementById('hs-progress-bar');
    if (!bar) return;
    bar.style.width = '100%';
    setTimeout(() => {
      bar.classList.remove('is-active');
      bar.style.width = '0%';
    }, 220);
  }

  function updateHeaderState() {
    const header = document.getElementById('hs-header');
    if (!header) return;
    const hasHero = Boolean(document.getElementById('hs-hero'));
    header.classList.toggle('is-solid', !hasHero);
    header.classList.toggle('is-scrolled', window.scrollY > 30);
  }

  async function fetchSpaPayload(url, signal) {
    const cached = spaCache.get(url);
    if (cached && Date.now() - cached.ts < SPA_CACHE_TTL_MS) {
      return cached.data;
    }

    const res = await fetch(url, {
      headers: {
        'X-HS-SPA': '1',
        Accept: 'application/json',
      },
      signal,
    });
    if (!res.ok) return null;
    const data = await res.json();
    if (spaCache.size > 30) {
      const firstKey = spaCache.keys().next().value;
      if (firstKey) spaCache.delete(firstKey);
    }
    spaCache.set(url, { ts: Date.now(), data });
    return data;
  }

  async function navigate(url, push = true) {
    const root = document.getElementById('spa-root');
    if (!root) {
      window.location.href = url;
      return;
    }

    if (activeNavAbort) activeNavAbort.abort();
    activeNavAbort = new AbortController();

    progressStart();
    root.classList.add('is-loading');
    window.HsAiDub?.stop();
    window.HsPlayer?.destroy();
    document.body.classList.remove('is-theater-mode');
    document.getElementById('hs-mobile-drawer')?.classList.remove('is-open');

    try {
      const data = await fetchSpaPayload(url, activeNavAbort.signal);
      if (!data) {
        window.location.href = url;
        return;
      }

      const applyDom = () => {
        root.innerHTML = data.html || '';
        if (data.title) document.title = data.title;
        if (data.page) document.body.setAttribute('data-page', data.page);
      };

      if (document.startViewTransition) {
        await document.startViewTransition(applyDom).finished.catch(() => null);
      } else {
        applyDom();
      }

      if (push) {
        window.history.pushState({ hsSpa: true }, '', url);
      }

      window.scrollTo({ top: 0, behavior: 'instant' in window ? 'instant' : 'auto' });
      updateHeaderState();
      document.dispatchEvent(new CustomEvent('hs:page-loaded', { detail: { url, page: data.page } }));
    } catch (err) {
      if (err?.name !== 'AbortError') {
        window.location.href = url;
      }
    } finally {
      root.classList.remove('is-loading');
      progressDone();
    }
  }

  function bindGlobalNavigation() {
    document.addEventListener('click', (e) => {
      const t = elFromTarget(e.target);
      if (!t) return;

      const link = t.closest('a[data-spa]');
      if (link) {
        if (e.metaKey || e.ctrlKey || e.shiftKey || e.altKey || link.target === '_blank') return;
        const href = link.getAttribute('href');
        if (!href || href.startsWith('#') || href.startsWith('http')) return;
        e.preventDefault();
        navigate(href, true);
        return;
      }

      const tabBtn = t.closest('[data-tab-target]');
      if (tabBtn) {
        const targetId = tabBtn.getAttribute('data-tab-target');
        const group = tabBtn.closest('[data-tab-group]');
        const container = tabBtn.closest('[data-tab-container]') || group?.parentElement;
        group?.querySelectorAll('[data-tab-target]').forEach((b) => b.classList.toggle('is-active', b === tabBtn));
        container?.querySelectorAll('.hs-tab-pane').forEach((pane) => {
          pane.style.display = '';
          pane.classList.toggle('is-active', pane.id === targetId);
        });
        return;
      }

      const detailSvBtn = t.closest('[data-detail-server]');
      if (detailSvBtn) {
        const svIdx = detailSvBtn.getAttribute('data-detail-server');
        document.querySelectorAll('[data-detail-server]').forEach((b) => b.classList.toggle('is-active', b === detailSvBtn));
        document.querySelectorAll('[data-detail-ep-panel]').forEach((p) => {
          p.style.display = p.getAttribute('data-detail-ep-panel') === svIdx ? '' : 'none';
        });
        return;
      }

      const shareBtn = t.closest('[data-share-url]');
      if (shareBtn) {
        const url = shareBtn.getAttribute('data-share-url') || window.location.href;
        navigator.clipboard?.writeText(url).then(() => {
          window.HsSync?.toast('Đã sao chép liên kết phim!');
        });
        return;
      }

      if (t.closest('#hs-mobile-toggle')) {
        document.getElementById('hs-mobile-drawer')?.classList.toggle('is-open');
      }
    });

    // Hover prefetch for faster SPA transitions
    document.addEventListener('mouseover', (e) => {
      const t = elFromTarget(e.target);
      const link = t?.closest('a[data-spa]');
      if (!link) return;
      const href = link.getAttribute('href');
      if (!href || href.startsWith('#') || href.startsWith('http') || href.startsWith('/xem-phim')) return;
      clearTimeout(prefetchTimer);
      prefetchTimer = setTimeout(() => {
        if (!spaCache.has(href)) {
          fetchSpaPayload(href).catch(() => null);
        }
      }, 180);
    });

    document.addEventListener('submit', (e) => {
      const formEl = elFromTarget(e.target);
      if (!formEl) return;

      const headerSearch = formEl.closest('#hs-header-search-form');
      if (headerSearch) {
        e.preventDefault();
        const q = document.getElementById('hs-search-input')?.value.trim() || '';
        document.getElementById('hs-search-dropdown')?.classList.remove('is-open');
        navigate('/tim-kiem?q=' + encodeURIComponent(q), true);
        return;
      }

      const spaForm = formEl.closest('form[data-spa-form]');
      if (spaForm) {
        e.preventDefault();
        const params = new URLSearchParams(new FormData(spaForm));
        const action = spaForm.getAttribute('action') || '/loc-phim';
        navigate(action + '?' + params.toString(), true);
      }
    });

    window.addEventListener('popstate', () => {
      navigate(window.location.pathname + window.location.search, false);
    });

    window.addEventListener('scroll', updateHeaderState, { passive: true });
  }

  function bindLiveSearch() {
    const input = document.getElementById('hs-search-input');
    const dropdown = document.getElementById('hs-search-dropdown');
    if (!input || !dropdown) return;

    const escapeHtml = (s) =>
      String(s || '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));

    input.addEventListener('input', () => {
      const q = input.value.trim();
      clearTimeout(suggestTimer);
      if (q.length < 2) {
        dropdown.classList.remove('is-open');
        return;
      }
      suggestTimer = setTimeout(async () => {
        try {
          const res = await fetch('/api/search/suggest?q=' + encodeURIComponent(q));
          const json = await res.json();
          const groups = json.groups || [];
          if (!groups.length) {
            dropdown.innerHTML = '<div style="padding:14px;color:var(--text-muted);text-align:center;">Không thấy kết quả phù hợp</div>';
          } else {
            dropdown.innerHTML =
              groups
                .map(
                  (g) =>
                    `<div class="hs-suggest-group-title">${escapeHtml(g.label)}</div>` +
                    (g.items || [])
                      .map(
                        (item) => `
                        <a href="${escapeHtml(item.detailUrl)}" class="hs-suggest-item" data-spa>
                          <img src="${escapeHtml(item.posterUrl || item.thumbUrl)}" alt="${escapeHtml(item.title)}">
                          <div class="hs-suggest-meta">
                            <strong>${escapeHtml(item.title)}</strong>
                            <span>${escapeHtml(item.originalTitle || item.providerLabel)} • ${escapeHtml(item.episodeBadge || item.quality)}</span>
                          </div>
                        </a>`
                      )
                      .join('')
                )
                .join('') +
              `<a href="/tim-kiem?q=${encodeURIComponent(q)}&provider=all" class="hs-suggest-footer" data-spa>Xem tất cả theo từng nguồn cho "${escapeHtml(q)}" ›</a>`;
          }
          dropdown.classList.add('is-open');
        } catch {
          dropdown.classList.remove('is-open');
        }
      }, 240);
    });

    document.addEventListener('click', (e) => {
      const t = elFromTarget(e.target);
      if (!t || !t.closest('.hs-search-wrap') || t.closest('.hs-search-dropdown a')) {
        dropdown.classList.remove('is-open');
      }
    });
  }

  window.HsSpa = { navigate };

  onReady(() => {
    updateHeaderState();
    bindGlobalNavigation();
    bindLiveSearch();
  });
})();
