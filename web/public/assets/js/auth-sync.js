(function () {
  const LS_HISTORY = 'hs_web_history_v1';
  const LS_BOOKMARKS = 'hs_web_bookmarks_v1';
  const LS_SKIP = 'hs_web_skip_v1';
  const LS_REST_AUTH = 'hs_web_firebase_rest_v1';

  let firebaseApp = null;
  let firebaseAuth = null;
  let firebaseInitPromise = null;
  let authListenerBound = false;
  let currentUser = null;
  let authMode = 'login';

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

  function toast(msg) {
    const el = document.getElementById('hs-toast');
    if (!el) return;
    el.textContent = msg;
    el.classList.add('is-visible');
    clearTimeout(el._t);
    el._t = setTimeout(() => el.classList.remove('is-visible'), 3400);
  }

  function csrfToken() {
    return (
      document.querySelector('meta[name="csrf-token"]')?.getAttribute('content') ||
      window.HS_CONFIG?.csrfToken ||
      ''
    );
  }

  function readJson(key, fallback) {
    try {
      const raw = localStorage.getItem(key);
      return raw ? JSON.parse(raw) : fallback;
    } catch {
      return fallback;
    }
  }

  function writeJson(key, val) {
    try {
      localStorage.setItem(key, JSON.stringify(val));
    } catch {
      // Ignore storage quota errors
    }
  }

  function removeStorage(key) {
    try {
      localStorage.removeItem(key);
    } catch {
      // ignore
    }
  }

  function hashCode(str) {
    let h = 0;
    for (let i = 0; i < str.length; i++) {
      h = ((h << 5) - h + str.charCodeAt(i)) | 0;
    }
    return h || 1;
  }

  function escapeHtml(s) {
    return String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
  }

  function showAuthMessage(msg, isSuccess = false) {
    const el = document.getElementById('hs-auth-error');
    if (!el) return;
    el.textContent = msg;
    el.style.display = 'block';
    if (isSuccess) {
      el.style.color = '#6ee7b7';
      el.style.background = 'rgba(16, 185, 129, 0.12)';
      el.style.borderColor = 'rgba(16, 185, 129, 0.35)';
    } else {
      el.style.color = '#fca5a5';
      el.style.background = 'rgba(239, 68, 68, 0.12)';
      el.style.borderColor = 'rgba(239, 68, 68, 0.38)';
    }
  }

  function hideAuthMessage() {
    const el = document.getElementById('hs-auth-error');
    if (el) el.style.display = 'none';
  }

  function friendlyAuthError(err, mode = 'login') {
    const code = String(err?.code || '').toLowerCase();
    const msg = String(err?.message || '');
    switch (code) {
      case 'auth/invalid-credential':
      case 'auth/invalid-login-credentials':
      case 'auth/user-not-found':
      case 'auth/wrong-password':
        return 'Email hoặc mật khẩu không đúng.';
      case 'auth/invalid-email':
        return 'Địa chỉ email không hợp lệ.';
      case 'auth/email-already-in-use':
        return 'Email này đã có tài khoản. Hãy chuyển sang tab Đăng nhập.';
      case 'auth/weak-password':
        return 'Mật khẩu quá yếu; vui lòng dùng ít nhất 6 ký tự.';
      case 'auth/too-many-requests':
        return 'Thử quá nhiều lần. Vui lòng chờ một lúc rồi thử lại.';
      case 'auth/user-disabled':
        return 'Tài khoản này đã bị vô hiệu hóa.';
      case 'auth/popup-closed-by-user':
      case 'auth/cancelled-popup-request':
        return 'Bạn đã đóng cửa sổ đăng nhập Google trước khi hoàn tất.';
      case 'auth/popup-blocked':
        return 'Trình duyệt đã chặn popup Google — đang chuyển sang trang đăng nhập Google...';
      case 'auth/unauthorized-domain':
        return `Tên miền "${window.location.hostname}" chưa được cấp phép cho Google Sign-In. Hãy mở bằng "localhost:${window.location.port || '80'}" hoặc dùng Email/Mật khẩu.`;
      case 'auth/network-request-failed':
        return 'Không kết nối được Firebase Authentication. Hãy kiểm tra mạng và thử lại.';
      default:
        if (msg.includes('INVALID_LOGIN_CREDENTIALS') || msg.includes('EMAIL_NOT_FOUND') || msg.includes('INVALID_PASSWORD')) {
          return 'Email hoặc mật khẩu không đúng.';
        }
        return msg || (mode === 'register' ? 'Không tạo được tài khoản.' : 'Đăng nhập thất bại.');
    }
  }

  function injectScript(src) {
    return new Promise((resolve) => {
      if (document.querySelector(`script[src="${src}"]`)) {
        resolve();
        return;
      }
      const s = document.createElement('script');
      s.src = src;
      s.async = true;
      s.onload = resolve;
      s.onerror = resolve;
      document.head.appendChild(s);
    });
  }

  function bindFirebaseInstance() {
    const cfg = window.HS_CONFIG?.firebase;
    if (!cfg || !window.firebase || typeof window.firebase.auth !== 'function') {
      return null;
    }
    if (!window.firebase.apps.length) {
      firebaseApp = window.firebase.initializeApp({
        apiKey: cfg.api_key,
        authDomain: cfg.auth_domain,
        projectId: cfg.project_id,
      });
    } else {
      firebaseApp = window.firebase.app();
    }
    firebaseAuth = window.firebase.auth();

    if (!authListenerBound) {
      authListenerBound = true;
      firebaseAuth.onAuthStateChanged((user) => {
        if (user && !user.isAnonymous) {
          removeStorage(LS_REST_AUTH);
          currentUser = user;
        } else {
          const rest = readJson(LS_REST_AUTH, null);
          currentUser = rest && rest.uid && rest.idToken ? { ...rest, isRest: true } : null;
        }
        updateHeaderAuthUi();
        pullCloudAndMerge();
      });

      firebaseAuth
        .getRedirectResult()
        .then((res) => {
          if (res?.user && !res.user.isAnonymous) {
            removeStorage(LS_REST_AUTH);
            currentUser = res.user;
            updateHeaderAuthUi();
            pullCloudAndMerge();
            toast('Đăng nhập Google & đồng bộ thành công!');
          }
        })
        .catch((err) => {
          if (err?.code) {
            document.getElementById('hs-auth-modal')?.classList.add('is-open');
            showAuthMessage(friendlyAuthError(err));
          }
        });
    }
    return firebaseAuth;
  }

  function ensureFirebaseAuth(timeoutMs = 4500) {
    if (firebaseAuth) return Promise.resolve(firebaseAuth);
    const immediate = bindFirebaseInstance();
    if (immediate) return Promise.resolve(immediate);
    if (firebaseInitPromise) return firebaseInitPromise;

    firebaseInitPromise = new Promise((resolve) => {
      const start = Date.now();
      let injectedFallback = false;

      const check = async () => {
        const inst = bindFirebaseInstance();
        if (inst) {
          resolve(inst);
          return;
        }
        const elapsed = Date.now() - start;
        if (!injectedFallback && elapsed >= 1400) {
          injectedFallback = true;
          await injectScript('https://www.gstatic.com/firebasejs/10.14.1/firebase-app-compat.js');
          await injectScript('https://www.gstatic.com/firebasejs/10.14.1/firebase-auth-compat.js');
          const afterInject = bindFirebaseInstance();
          if (afterInject) {
            resolve(afterInject);
            return;
          }
        }
        if (elapsed >= timeoutMs) {
          resolve(null);
          return;
        }
        setTimeout(check, 80);
      };

      check();
    }).finally(() => {
      if (!firebaseAuth) firebaseInitPromise = null;
    });

    return firebaseInitPromise;
  }

  async function callRestAuthEndpoint(payload) {
    const res = await fetch('/api/hs-auth/email', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'X-CSRF-TOKEN': csrfToken(),
        Accept: 'application/json',
      },
      body: JSON.stringify(payload),
    });
    const data = await res.json().catch(() => ({}));
    return { ok: res.ok, status: res.status, data };
  }

  async function getValidIdToken() {
    if (!currentUser) return null;
    if (typeof currentUser.getIdToken === 'function') {
      return await currentUser.getIdToken();
    }
    if (!currentUser.isRest) return null;

    if (currentUser.idToken && Number(currentUser.expiresAtMs || 0) > Date.now() + 60_000) {
      return currentUser.idToken;
    }
    if (!currentUser.refreshToken) return currentUser.idToken || null;

    const refreshed = await callRestAuthEndpoint({
      mode: 'refresh',
      refresh_token: currentUser.refreshToken,
    }).catch(() => null);

    if (refreshed?.ok && refreshed.data?.idToken) {
      const updated = {
        ...currentUser,
        idToken: refreshed.data.idToken,
        refreshToken: refreshed.data.refreshToken || currentUser.refreshToken,
        expiresAtMs: Date.now() + Number(refreshed.data.expiresIn || 3600) * 1000,
      };
      currentUser = updated;
      writeJson(LS_REST_AUTH, updated);
      return updated.idToken;
    }
    return null;
  }

  function providerSlugFromId(providerId, mediaUrl) {
    const id = String(providerId || '').toLowerCase();
    if (id.includes('yanhh3d') || String(mediaUrl || '').includes('yanhh3d')) return 'yanhh3d';
    if (id.includes('nguonc') || String(mediaUrl || '').includes('nguonc')) return 'nguonc';
    return 'kkphim';
  }

  function slugFromUrlOrId(mediaUrl, mediaId) {
    const raw = String(mediaUrl || '').split('?')[0].split('#')[0].replace(/\/+$/, '');
    const last = raw.split('/').pop();
    return last || String(mediaId || '');
  }

  async function postSync(action, payload = {}) {
    if (!currentUser) return null;
    const token = await getValidIdToken();
    if (!token) return null;
    const res = await fetch('/api/hs-sync', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'X-CSRF-TOKEN': csrfToken(),
        Accept: 'application/json',
      },
      body: JSON.stringify({
        firebase_token: token,
        action,
        payload: { ...payload, expected_owner: currentUser.uid },
      }),
    });
    if (!res.ok) return null;
    return await res.json();
  }

  async function pullCloudAndMerge() {
    if (!currentUser) {
      hydrateDynamicViews();
      return;
    }

    try {
      const [histRes, bmRes] = await Promise.all([
        postSync('history_fetch', { paged: false }),
        postSync('bookmarks_fetch', {}),
      ]);

      if (histRes && Array.isArray(histRes.rows)) {
        const localHist = readJson(LS_HISTORY, {});
        for (const row of histRes.rows) {
          if (!row?.stable_key) continue;
          const prev = localHist[row.stable_key];
          if (!prev || Number(row.watched_at || 0) >= Number(prev.watched_at || 0)) {
            localHist[row.stable_key] = row;
          }
        }
        writeJson(LS_HISTORY, localHist);
      }

      if (bmRes && Array.isArray(bmRes.rows)) {
        const localBm = readJson(LS_BOOKMARKS, {});
        for (const row of bmRes.rows) {
          if (!row?.bookmark_key) continue;
          const prev = localBm[row.bookmark_key];
          if (!prev || Number(row.updated_at_ms || 0) >= Number(prev.updated_at_ms || 0)) {
            localBm[row.bookmark_key] = row;
          }
        }
        writeJson(LS_BOOKMARKS, localBm);
      }
    } catch {
      // Keep local data silently
    }
    hydrateDynamicViews();
    refreshLinkedDevices();
  }

  async function recordWatchProgress(entry) {
    if (!entry?.stable_key) return;
    const local = readJson(LS_HISTORY, {});
    local[entry.stable_key] = entry;
    writeJson(LS_HISTORY, local);
    hydrateDynamicViews();

    if (currentUser) {
      await postSync('history_upsert', { row: entry }).catch(() => null);
    }
  }

  function getSavedPositionMs(stableKey) {
    const local = readJson(LS_HISTORY, {});
    const row = local[stableKey];
    return row ? Number(row.position_ms || 0) : 0;
  }

  async function toggleBookmark(movie, mode) {
    if (!movie?.slug) return;
    const providerId = movie.providerId || 'builtin://hs-stream/' + (movie.provider || 'kkphim');
    const settingsId = movie.settingsId || movie.slug;
    const bookmarkKey = `${providerId}|${settingsId}`;
    const local = readJson(LS_BOOKMARKS, {});
    const existing = local[bookmarkKey];
    const now = Date.now();

    let isFav = Boolean(existing?.is_favorite);
    let watchStatus = Number(existing?.watch_status ?? 5);

    if (mode === 'favorite') {
      isFav = !isFav;
      toast(isFav ? 'Đã thêm vào Yêu thích' : 'Đã bỏ Yêu thích');
    } else {
      watchStatus = watchStatus === 5 ? 0 : 5;
      toast(watchStatus !== 5 ? 'Đã lưu vào Tủ phim' : 'Đã xóa khỏi Danh sách lưu');
    }

    if (watchStatus === 5 && !isFav) {
      delete local[bookmarkKey];
      writeJson(LS_BOOKMARKS, local);
      updateBookmarkButtons();
      hydrateDynamicViews();
      if (currentUser) {
        await postSync('bookmarks_delete', { bookmark_key: bookmarkKey, deleted_at: now }).catch(() => null);
      }
      return;
    }

    const row = {
      bookmark_key: bookmarkKey,
      local_id: existing?.local_id || Math.abs(hashCode(bookmarkKey)),
      provider_id: providerId,
      api_name: movie.apiName || movie.providerLabel || 'KKPHIM',
      media_url: movie.mediaUrl || `https://phimapi.com/phim/${settingsId}`,
      title: movie.title || '',
      poster: movie.posterUrl || movie.thumbUrl || null,
      tv_type: movie.tvType || 'TvSeries',
      year: movie.year || null,
      plot: movie.plot || null,
      tags: Array.isArray(movie.categories) ? movie.categories.slice(0, 12) : null,
      watch_status: watchStatus,
      is_favorite: isFav,
      bookmarked_at: existing?.bookmarked_at || now,
      favorites_at: isFav ? (existing?.favorites_at || now) : 0,
      updated_at_ms: now,
    };

    local[bookmarkKey] = row;
    writeJson(LS_BOOKMARKS, local);
    updateBookmarkButtons();
    hydrateDynamicViews();

    if (currentUser) {
      await postSync('bookmarks_upsert', { row }).catch(() => null);
    }
  }

  async function loadSkipSettings(movieId) {
    const local = readJson(LS_SKIP, {});
    if (currentUser) {
      const res = await postSync('skip_fetch', { movie_id: movieId }).catch(() => null);
      const row = res?.rows?.[0];
      if (row) {
        local[movieId] = row;
        writeJson(LS_SKIP, local);
        return row;
      }
    }
    if (local[movieId]) return local[movieId];

    try {
      const comRes = await fetch('/api/hs-skip/community?movie_id=' + encodeURIComponent(movieId));
      const json = await comRes.json();
      if (json?.item && Number(json.item.intro_end_seconds || 0) > Number(json.item.intro_start_seconds || 0)) {
        return { ...json.item, is_community: true, auto_skip_intro_enabled: true, ad_skip_seconds: 30 };
      }
    } catch {
      // Ignore
    }
    return null;
  }

  async function saveSkipSettings(movieId, movieName, startSec, endSec, autoSkip = true, adSkipSec = 30) {
    const row = {
      movie_id: movieId,
      movie_name: movieName || '',
      intro_start_seconds: Math.max(0, Math.round(startSec)),
      intro_end_seconds: Math.max(0, Math.round(endSec)),
      ad_skip_seconds: Math.max(0, Math.round(adSkipSec)),
      auto_skip_intro_enabled: Boolean(autoSkip),
    };
    const local = readJson(LS_SKIP, {});
    local[movieId] = row;
    writeJson(LS_SKIP, local);
    if (currentUser) {
      await postSync('skip_upsert', { row }).catch(() => null);
    }
    toast('Đã lưu cài đặt Bỏ qua Giới thiệu & Quảng cáo');
    return row;
  }

  function renderSmallCard(item, isHistory = false) {
    const provider = providerSlugFromId(item.provider_id, item.media_url);
    const slug = slugFromUrlOrId(item.media_url, item.media_id);
    const pct = isHistory && item.duration_ms > 0
      ? Math.min(100, Math.max(3, Math.round((item.position_ms / item.duration_ms) * 100)))
      : 0;
    const href = isHistory
      ? `/xem-phim/${encodeURIComponent(provider)}/${encodeURIComponent(slug)}${item.episode_id ? '?ep=' + encodeURIComponent(item.episode_id) : ''}`
      : `/phim/${encodeURIComponent(provider)}/${encodeURIComponent(slug)}`;

    const sub = isHistory
      ? (item.episode ? `Tập ${item.episode} • ${pct}%` : `${pct}% đã xem`)
      : (item.api_name || provider.toUpperCase());

    return `
      <article class="hs-movie-card">
        <a href="${href}" class="hs-card-poster" data-spa>
          <img src="${escapeHtml(item.poster || '')}" alt="${escapeHtml(item.title || '')}" loading="lazy">
          ${isHistory ? `<div class="hs-resume-bar"><span style="width:${pct}%"></span></div>` : ''}
        </a>
        <a href="${href}" class="hs-card-title" data-spa>${escapeHtml(item.title || 'Phim')}</a>
        <p class="hs-card-sub">${escapeHtml(sub)}</p>
      </article>
    `;
  }

  function hydrateDynamicViews() {
    const histMap = readJson(LS_HISTORY, {});
    const histList = Object.values(histMap).sort((a, b) => Number(b.watched_at || 0) - Number(a.watched_at || 0));

    const contSection = document.getElementById('hs-continue-section');
    const contRow = document.getElementById('hs-continue-row');
    if (contSection && contRow) {
      if (histList.length > 0) {
        contSection.style.display = '';
        contRow.innerHTML = histList.slice(0, 12).map((item) => renderSmallCard(item, true)).join('');
      } else {
        contSection.style.display = 'none';
      }
    }

    const libStatus = document.getElementById('hs-library-status');
    if (libStatus) {
      libStatus.textContent = currentUser
        ? `Đang đồng bộ 2 chiều với tài khoản: ${currentUser.email || currentUser.displayName || currentUser.uid}`
        : 'Đang lưu cục bộ trên trình duyệt — Đăng nhập tài khoản để đồng bộ 2 chiều với app Android & TV.';
    }

    const libHist = document.getElementById('hs-lib-history-grid');
    if (libHist) {
      libHist.innerHTML = histList.length
        ? histList.map((item) => renderSmallCard(item, true)).join('')
        : '<p style="color:var(--text-muted);grid-column:1/-1;">Chưa có lịch sử xem phim.</p>';
    }

    const bmMap = readJson(LS_BOOKMARKS, {});
    const bmList = Object.values(bmMap).sort((a, b) => Number(b.updated_at_ms || 0) - Number(a.updated_at_ms || 0));
    const favs = bmList.filter((b) => b.is_favorite);
    const saved = bmList.filter((b) => Number(b.watch_status ?? 5) !== 5);

    const libFav = document.getElementById('hs-lib-favorites-grid');
    if (libFav) {
      libFav.innerHTML = favs.length
        ? favs.map((item) => renderSmallCard(item, false)).join('')
        : '<p style="color:var(--text-muted);grid-column:1/-1;">Chưa có phim yêu thích.</p>';
    }

    const libBm = document.getElementById('hs-lib-bookmarks-grid');
    if (libBm) {
      libBm.innerHTML = saved.length
        ? saved.map((item) => renderSmallCard(item, false)).join('')
        : '<p style="color:var(--text-muted);grid-column:1/-1;">Chưa có phim trong danh sách lưu.</p>';
    }

    const cHist = document.getElementById('hs-count-history');
    const cFav = document.getElementById('hs-count-favorites');
    const cBm = document.getElementById('hs-count-bookmarks');
    if (cHist) cHist.textContent = `(${histList.length})`;
    if (cFav) cFav.textContent = `(${favs.length})`;
    if (cBm) cBm.textContent = `(${saved.length})`;

    updateBookmarkButtons();
  }

  function updateBookmarkButtons() {
    const bmMap = readJson(LS_BOOKMARKS, {});
    document.querySelectorAll('[data-bookmark-toggle]').forEach((btn) => {
      try {
        const movie = JSON.parse(btn.getAttribute('data-movie-json') || '{}');
        const providerId = movie.providerId || 'builtin://hs-stream/' + (movie.provider || 'kkphim');
        const key = `${providerId}|${movie.settingsId || movie.slug}`;
        const row = bmMap[key];
        const mode = btn.getAttribute('data-bookmark-toggle');
        const active = mode === 'favorite' ? Boolean(row?.is_favorite) : (row && Number(row.watch_status ?? 5) !== 5);
        btn.classList.toggle('is-active', Boolean(active));
        btn.classList.toggle('is-on', Boolean(active));
      } catch {
        // ignore
      }
    });
  }

  async function refreshLinkedDevices() {
    const box = document.getElementById('hs-linked-devices-box');
    if (!box || !currentUser) return;
    const res = await postSync('devices_list', {}).catch(() => null);
    const devices = res?.devices || [];
    if (!devices.length) {
      box.innerHTML = '<span>Chưa có TV / Android Box nào được ghép.</span>';
      return;
    }
    box.innerHTML =
      '<div style="font-weight:700;margin-bottom:6px;color:#fff;">Thiết bị đã ghép:</div>' +
      devices
        .map(
          (d) => `<div style="display:flex;justify-content:space-between;padding:4px 0;">
            <span>${escapeHtml(d.device_name || d.device_id)}</span>
            <button type="button" data-revoke-device="${escapeHtml(d.device_id)}" style="background:none;border:0;color:#f87171;cursor:pointer;">Gỡ</button>
          </div>`
        )
        .join('');
  }

  function updateHeaderAuthUi() {
    const btn = document.getElementById('hs-member-btn');
    const lbl = document.getElementById('hs-member-label');
    const guest = document.getElementById('hs-auth-guest-view');
    const signed = document.getElementById('hs-auth-signed-view');
    const accLbl = document.getElementById('hs-account-label');

    if (currentUser) {
      btn?.classList.add('is-signed-in');
      if (lbl) lbl.textContent = currentUser.displayName || currentUser.email || 'Tài khoản';
      if (guest) guest.style.display = 'none';
      if (signed) signed.style.display = 'block';
      if (accLbl) accLbl.textContent = currentUser.email || currentUser.displayName || currentUser.uid;
    } else {
      btn?.classList.remove('is-signed-in');
      if (lbl) lbl.textContent = 'Thành viên';
      if (guest) guest.style.display = 'block';
      if (signed) signed.style.display = 'none';
    }
  }

  function setSubmitBusy(busy) {
    const btn = document.getElementById('hs-auth-submit');
    if (!btn) return;
    btn.disabled = busy;
    btn.style.opacity = busy ? '0.68' : '';
    if (busy) {
      btn.textContent = authMode === 'register' ? 'Đang tạo tài khoản...' : 'Đang đăng nhập...';
    } else {
      btn.textContent = authMode === 'register' ? 'Tạo tài khoản' : 'Đăng nhập';
    }
  }

  function setGoogleBusy(busy) {
    const btn = document.getElementById('hs-google-login-btn');
    if (!btn) return;
    btn.disabled = busy;
    btn.style.opacity = busy ? '0.68' : '';
    const span = btn.querySelector('span');
    if (span) {
      span.textContent = busy ? 'Đang kết nối Google...' : 'Đăng nhập nhanh bằng Google';
    }
  }

  async function handleEmailAuthSubmit(e) {
    e.preventDefault();
    hideAuthMessage();

    const email = (document.getElementById('hs-auth-email')?.value || '').trim();
    const password = document.getElementById('hs-auth-password')?.value || '';
    if (!email || !email.includes('@')) {
      showAuthMessage('Vui lòng nhập địa chỉ email hợp lệ.');
      return;
    }
    if (!password || password.length < 6) {
      showAuthMessage('Mật khẩu phải có ít nhất 6 ký tự.');
      return;
    }

    setSubmitBusy(true);
    try {
      const authInst = await ensureFirebaseAuth(3500);
      if (authInst) {
        if (authMode === 'register') {
          await authInst.createUserWithEmailAndPassword(email, password);
          toast('Đăng ký & đồng bộ thành công!');
        } else {
          await authInst.signInWithEmailAndPassword(email, password);
          toast('Đăng nhập & đồng bộ thành công!');
        }
        document.getElementById('hs-auth-modal')?.classList.remove('is-open');
        return;
      }

      // Fallback via Laravel server REST call when Firebase JS CDN is unavailable
      const restRes = await callRestAuthEndpoint({
        mode: authMode === 'register' ? 'register' : 'login',
        email,
        password,
      });
      if (!restRes.ok || !restRes.data?.idToken) {
        showAuthMessage(restRes.data?.message || 'Không đăng nhập được.');
        return;
      }

      const restSession = {
        uid: restRes.data.uid,
        email: restRes.data.email || email,
        displayName: restRes.data.displayName || '',
        idToken: restRes.data.idToken,
        refreshToken: restRes.data.refreshToken || '',
        expiresAtMs: Date.now() + Number(restRes.data.expiresIn || 3600) * 1000,
        isRest: true,
      };
      writeJson(LS_REST_AUTH, restSession);
      currentUser = restSession;
      updateHeaderAuthUi();
      await pullCloudAndMerge();
      document.getElementById('hs-auth-modal')?.classList.remove('is-open');
      toast(authMode === 'register' ? 'Đăng ký & đồng bộ thành công!' : 'Đăng nhập & đồng bộ thành công!');
    } catch (err) {
      showAuthMessage(friendlyAuthError(err, authMode));
    } finally {
      setSubmitBusy(false);
    }
  }

  async function handleGoogleLogin() {
    hideAuthMessage();

    // Firebase Auth OAuth authorizedDomains whitelists "localhost" instead of "127.0.0.1".
    if (window.location.hostname === '127.0.0.1') {
      const target = new URL(window.location.href);
      target.hostname = 'localhost';
      target.searchParams.set('hs_auth', 'google');
      toast('Đang chuyển sang localhost để xác thực Google...');
      window.location.href = target.toString();
      return;
    }

    setGoogleBusy(true);
    try {
      const authInst = await ensureFirebaseAuth(4500);
      if (!authInst || !window.firebase?.auth?.GoogleAuthProvider) {
        showAuthMessage('Không tải được Firebase Google Auth từ gstatic.com. Anh hãy kiểm tra mạng hoặc dùng Email/Mật khẩu nhé.');
        return;
      }

      const provider = new window.firebase.auth.GoogleAuthProvider();
      provider.setCustomParameters({ prompt: 'select_account' });
      try {
        await authInst.signInWithPopup(provider);
        document.getElementById('hs-auth-modal')?.classList.remove('is-open');
        toast('Đăng nhập Google & đồng bộ thành công!');
      } catch (popupErr) {
        if (String(popupErr?.code || '').toLowerCase() === 'auth/popup-blocked') {
          showAuthMessage(friendlyAuthError(popupErr), true);
          await authInst.signInWithRedirect(provider);
          return;
        }
        throw popupErr;
      }
    } catch (err) {
      showAuthMessage(friendlyAuthError(err));
    } finally {
      setGoogleBusy(false);
    }
  }

  async function handleForgotPassword() {
    hideAuthMessage();
    const email = (document.getElementById('hs-auth-email')?.value || '').trim();
    if (!email || !email.includes('@')) {
      showAuthMessage('Vui lòng nhập địa chỉ Email ở trên trước khi bấm Quên mật khẩu.');
      document.getElementById('hs-auth-email')?.focus();
      return;
    }

    try {
      const authInst = await ensureFirebaseAuth(3000);
      if (authInst) {
        await authInst.sendPasswordResetEmail(email);
        showAuthMessage('Đã gửi email đặt lại mật khẩu! Anh hãy kiểm tra hộp thư (cả mục Spam).', true);
        return;
      }
      const restRes = await callRestAuthEndpoint({ mode: 'reset', email });
      if (restRes.ok) {
        showAuthMessage('Đã gửi email đặt lại mật khẩu! Anh hãy kiểm tra hộp thư.', true);
      } else {
        showAuthMessage(restRes.data?.message || 'Không gửi được email đặt lại mật khẩu.');
      }
    } catch (err) {
      showAuthMessage(friendlyAuthError(err, 'reset'));
    }
  }

  function bindAuthModalEvents() {
    document.getElementById('hs-auth-form')?.addEventListener('submit', handleEmailAuthSubmit);

    document.getElementById('hs-pairing-form')?.addEventListener('submit', async (e) => {
      e.preventDefault();
      if (!currentUser) return;
      const code = (document.getElementById('hs-pairing-code')?.value || '').trim();
      const token = await getValidIdToken();
      if (!token) {
        toast('Phiên đăng nhập hết hạn, vui lòng đăng nhập lại');
        return;
      }
      const res = await fetch('/api/hs-pairing/approve', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'X-CSRF-TOKEN': csrfToken(),
          Accept: 'application/json',
        },
        body: JSON.stringify({ firebase_token: token, code }),
      });
      const json = await res.json().catch(() => ({}));
      if (res.ok) {
        toast('Đã ghép nối TV thành công!');
        const codeInput = document.getElementById('hs-pairing-code');
        if (codeInput) codeInput.value = '';
        refreshLinkedDevices();
      } else {
        toast(json.message || 'Mã ghép không hợp lệ');
      }
    });

    document.addEventListener('click', async (e) => {
      const t = elFromTarget(e.target);
      if (!t) return;

      if (t.closest('#hs-member-btn')) {
        hideAuthMessage();
        document.getElementById('hs-auth-modal')?.classList.add('is-open');
        return;
      }

      const closeBtn = t.closest('[data-close-modal]');
      if (closeBtn) {
        const id = closeBtn.getAttribute('data-close-modal');
        document.getElementById(id)?.classList.remove('is-open');
        return;
      }

      // Close modal when clicking dark backdrop directly
      if (t.classList?.contains('hs-modal-backdrop')) {
        t.classList.remove('is-open');
        return;
      }

      const authTab = t.closest('[data-auth-tab]');
      if (authTab) {
        authMode = authTab.getAttribute('data-auth-tab') || 'login';
        document.querySelectorAll('[data-auth-tab]').forEach((node) => node.classList.toggle('is-active', node === authTab));
        hideAuthMessage();
        setSubmitBusy(false);
        return;
      }

      if (t.closest('#hs-google-login-btn')) {
        await handleGoogleLogin();
        return;
      }

      if (t.closest('#hs-forgot-pass-btn')) {
        await handleForgotPassword();
        return;
      }

      if (t.closest('#hs-logout-btn')) {
        removeStorage(LS_REST_AUTH);
        if (firebaseAuth) {
          await firebaseAuth.signOut().catch(() => null);
        }
        currentUser = null;
        updateHeaderAuthUi();
        hydrateDynamicViews();
        document.getElementById('hs-auth-modal')?.classList.remove('is-open');
        toast('Đã đăng xuất');
        return;
      }

      const bmBtn = t.closest('[data-bookmark-toggle]');
      if (bmBtn) {
        const movie = JSON.parse(bmBtn.getAttribute('data-movie-json') || '{}');
        await toggleBookmark(movie, bmBtn.getAttribute('data-bookmark-toggle'));
        return;
      }

      const favBtn = t.closest('[data-fav-card]');
      if (favBtn) {
        const movie = JSON.parse(favBtn.getAttribute('data-fav-card') || '{}');
        await toggleBookmark(movie, 'favorite');
        return;
      }

      const revokeBtn = t.closest('[data-revoke-device]');
      if (revokeBtn) {
        const deviceId = revokeBtn.getAttribute('data-revoke-device');
        await postSync('devices_revoke', { device_id: deviceId });
        toast('Đã gỡ thiết bị');
        refreshLinkedDevices();
        return;
      }

      if (t.closest('#hs-library-sync-btn')) {
        if (!currentUser) {
          hideAuthMessage();
          document.getElementById('hs-auth-modal')?.classList.add('is-open');
          showAuthMessage('Hãy đăng nhập tài khoản để đồng bộ Tủ phim & Lịch sử xem 2 chiều.', true);
          return;
        }
        await pullCloudAndMerge();
        toast('Đã đồng bộ dữ liệu mới nhất');
      }
    });
  }

  window.HsSync = {
    toast,
    recordWatchProgress,
    getSavedPositionMs,
    toggleBookmark,
    loadSkipSettings,
    saveSkipSettings,
    hydrateDynamicViews,
  };

  onReady(() => {
    const restSaved = readJson(LS_REST_AUTH, null);
    if (restSaved && restSaved.uid && restSaved.idToken) {
      currentUser = { ...restSaved, isRest: true };
    }
    updateHeaderAuthUi();
    hydrateDynamicViews();
    bindAuthModalEvents();
    ensureFirebaseAuth(4500);

    try {
      const url = new URL(window.location.href);
      if (url.searchParams.get('hs_auth') === 'google') {
        url.searchParams.delete('hs_auth');
        window.history.replaceState({}, '', url.pathname + url.search + url.hash);
        if (!currentUser) {
          document.getElementById('hs-auth-modal')?.classList.add('is-open');
          showAuthMessage('Đã chuyển sang địa chỉ localhost hợp lệ — Anh bấm nút Google bên dưới để hoàn tất đăng nhập!', true);
        }
      }
    } catch {
      // ignore
    }
  });

  document.addEventListener('hs:page-loaded', hydrateDynamicViews);
})();
