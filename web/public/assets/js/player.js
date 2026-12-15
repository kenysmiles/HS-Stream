(function () {
  let hlsInstance = null;
  let activeContext = null;
  let activeSkipSettings = null;
  let autoSkipEnabled = true;
  let autoNextEnabled = true;
  let skippedIntroForEpisode = false;
  let lastRecordMs = 0;
  let currentQualitySources = [];
  let activeQualityIdx = 0;
  let currentStreamUrl = '';
  let currentStreamType = 'm3u8';
  let playGeneration = 0;

  let hlsLoadPromise = null;

  function ensureHlsLibrary(timeoutMs = 5000) {
    if (window.Hls) return Promise.resolve(true);
    if (hlsLoadPromise) return hlsLoadPromise;

    hlsLoadPromise = new Promise((resolve) => {
      const start = Date.now();
      let injectedFallback = false;

      const check = () => {
        if (window.Hls) {
          resolve(true);
          return;
        }
        const elapsed = Date.now() - start;
        if (!injectedFallback && elapsed >= 1500) {
          injectedFallback = true;
          const s = document.createElement('script');
          s.src = 'https://unpkg.com/hls.js@1.5.18/dist/hls.min.js';
          s.async = true;
          s.onload = () => resolve(Boolean(window.Hls));
          document.head.appendChild(s);
        }
        if (elapsed >= timeoutMs) {
          resolve(Boolean(window.Hls));
          return;
        }
        setTimeout(check, 60);
      };

      check();
    }).finally(() => {
      if (!window.Hls) hlsLoadPromise = null;
    });

    return hlsLoadPromise;
  }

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

  function stripDisguisedPngHeader(arrayBuffer) {
    const bytes = new Uint8Array(arrayBuffer);
    const limit = Math.min(bytes.length, 2048);
    const TS_PACKET = 188;
    if (limit < TS_PACKET * 2) return arrayBuffer;

    for (let offset = 0; offset < limit - TS_PACKET; offset++) {
      if (bytes[offset] !== 0x47) continue;
      if (bytes[offset + TS_PACKET] !== 0x47) continue;
      if (offset + TS_PACKET * 2 < limit && bytes[offset + TS_PACKET * 2] !== 0x47) continue;
      if (offset === 0) return arrayBuffer;
      return bytes.slice(offset).buffer;
    }
    return arrayBuffer;
  }

  function createYanHH3DLoader() {
    if (!window.Hls) return undefined;
    const DefaultLoader = window.Hls.DefaultConfig.loader;
    return class YanLoader extends DefaultLoader {
      load(context, config, callbacks) {
        const origOnSuccess = callbacks.onSuccess;
        callbacks.onSuccess = (response, stats, ctx, networkDetails) => {
          if (ctx?.type === 'fragment' && response?.data instanceof ArrayBuffer) {
            response.data = stripDisguisedPngHeader(response.data);
          }
          origOnSuccess(response, stats, ctx, networkDetails);
        };
        super.load(context, config, callbacks);
      }
    };
  }

  function destroyPlayer() {
    if (hlsInstance) {
      try {
        hlsInstance.destroy();
      } catch {
        // ignore
      }
      hlsInstance = null;
    }
    const video = document.getElementById('hs-video-player');
    if (video) {
      video.pause();
      video.removeAttribute('src');
      video.load();
    }
  }

  function setLoading(show, text = 'Đang nạp luồng phát...') {
    const el = document.getElementById('hs-player-loading');
    if (!el) return;
    el.textContent = text;
    el.classList.toggle('is-visible', show);
  }

  function renderQualitySelector(items, activeIndex = 0) {
    const bar = document.getElementById('hs-quality-bar');
    const list = document.getElementById('hs-quality-list');
    if (!bar || !list) return;

    currentQualitySources = items;
    activeQualityIdx = activeIndex;

    if (!items || items.length === 0) {
      bar.style.display = 'none';
      list.innerHTML = '';
      return;
    }

    bar.style.display = 'flex';
    list.innerHTML = items
      .map((item, idx) => {
        const activeClass = idx === activeIndex ? 'is-active' : '';
        return `<button type="button" class="hs-quality-btn ${activeClass}" data-quality-idx="${idx}">${escapeHtml(item.label)}</button>`;
      })
      .join('');
  }

  function escapeHtml(s) {
    return String(s || '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
  }

  async function playStream(url, type, fallbackEmbedUrl = '', preserveTimeSec = null, options = {}) {
    const video = document.getElementById('hs-video-player');
    const iframe = document.getElementById('hs-iframe-player');
    if (!video || !iframe) return;

    const myPlayGen = ++playGeneration;
    const notifyAi = options.notifyAi !== false;

    destroyPlayer();
    setLoading(false);

    if (type === 'embed' || (!url && fallbackEmbedUrl)) {
      const embedTarget = url || fallbackEmbedUrl;
      currentStreamUrl = embedTarget;
      currentStreamType = 'embed';
      video.style.display = 'none';
      iframe.style.display = 'block';
      iframe.src = embedTarget;
      if (notifyAi) window.HsAiDub?.onMediaChanged(activeContext, embedTarget, 'embed');
      return;
    }

    iframe.style.display = 'none';
    iframe.src = 'about:blank';
    video.style.display = 'block';

    const seekSavedPosition = () => {
      if (preserveTimeSec !== null && preserveTimeSec > 2 && Number.isFinite(video.duration) && preserveTimeSec < video.duration - 2) {
        video.currentTime = preserveTimeSec;
        return;
      }
      if (!activeContext?.historyStableKey || !window.HsSync) return;
      const savedMs = window.HsSync.getSavedPositionMs(activeContext.historyStableKey);
      if (savedMs > 10_000 && Number.isFinite(video.duration) && savedMs / 1000 < video.duration - 15) {
        video.currentTime = savedMs / 1000;
        window.HsSync.toast(`Tiếp tục xem từ ${formatSeconds(savedMs / 1000)}`);
      }
    };

    if (type === 'video' || (type !== 'm3u8' && !url.includes('.m3u8'))) {
      currentStreamUrl = url;
      currentStreamType = 'video';
      video.src = url;
      video.addEventListener('loadedmetadata', seekSavedPosition, { once: true });
      video.play().catch(() => null);
      if (notifyAi) window.HsAiDub?.onMediaChanged(activeContext, url, 'video');
      return;
    }

    if (!window.Hls && !video.canPlayType('application/vnd.apple.mpegurl')) {
      setLoading(true, 'Đang khởi tạo trình phát HLS...');
      await ensureHlsLibrary(5000);
      if (myPlayGen !== playGeneration) return;
      setLoading(false);
    }

    if (window.Hls && window.Hls.isSupported()) {
      currentStreamUrl = url;
      currentStreamType = 'm3u8';
      const loaderClass = createYanHH3DLoader();
      let mediaRecoverCount = 0;
      let networkRecoverCount = 0;

      hlsInstance = new window.Hls({
        enableWorker: true,
        lowLatencyMode: false,
        maxBufferLength: 30,
        ...(loaderClass ? { fLoader: loaderClass } : {}),
      });
      hlsInstance.loadSource(url);
      hlsInstance.attachMedia(video);
      hlsInstance.on(window.Hls.Events.MANIFEST_PARSED, (_ev, data) => {
        seekSavedPosition();
        video.play().catch(() => null);

        // Append HLS resolution options when playing KKPHIM multi-bitrate streams
        if (activeContext?.movie?.provider !== 'yanhh3d' && Array.isArray(data?.levels) && data.levels.length > 1) {
          const ep = activeContext?.activeEpisode;
          const opts = [{ label: 'Tự động (HLS Sạch QC)', kind: 'hls-level', level: -1 }];
          data.levels.forEach((lvl, li) => {
            const label = lvl.height ? `${lvl.height}p` : `Mức ${li + 1}`;
            opts.push({ label, kind: 'hls-level', level: li });
          });
          if (ep?.embedUrl) {
            opts.push({ label: 'Embed Dự Phòng', kind: 'stream', type: 'embed', url: ep.embedUrl });
          }
          renderQualitySelector(opts, 0);
        }
      });
      hlsInstance.on(window.Hls.Events.ERROR, (_ev, data) => {
        if (!data?.fatal || !hlsInstance) return;
        if (data.type === window.Hls.ErrorTypes.MEDIA_ERROR && mediaRecoverCount < 2) {
          mediaRecoverCount += 1;
          hlsInstance.recoverMediaError();
          return;
        }
        if (data.type === window.Hls.ErrorTypes.NETWORK_ERROR && networkRecoverCount < 3) {
          networkRecoverCount += 1;
          setTimeout(() => hlsInstance?.startLoad(), 800 * networkRecoverCount);
          return;
        }
        if (fallbackEmbedUrl) {
          playStream(fallbackEmbedUrl, 'embed');
        }
      });
      if (notifyAi) window.HsAiDub?.onMediaChanged(activeContext, url, 'm3u8');
    } else if (video.canPlayType('application/vnd.apple.mpegurl')) {
      currentStreamUrl = url;
      currentStreamType = 'm3u8';
      video.src = url;
      video.addEventListener('loadedmetadata', seekSavedPosition, { once: true });
      video.play().catch(() => null);
      if (notifyAi) window.HsAiDub?.onMediaChanged(activeContext, url, 'm3u8');
    } else if (fallbackEmbedUrl) {
      playStream(fallbackEmbedUrl, 'embed', '', null, { notifyAi });
    }
  }

  function formatSeconds(sec) {
    const s = Math.max(0, Math.floor(sec));
    const m = Math.floor(s / 60);
    const r = s % 60;
    return `${String(m).padStart(2, '0')}:${String(r).padStart(2, '0')}`;
  }

  function currentHistoryPayload(video) {
    if (!activeContext?.movie || !activeContext?.activeEpisode) return null;
    const movie = activeContext.movie;
    const ep = activeContext.activeEpisode;
    const dub = ep.dubStatus || 'vietsub';
    const providerId = movie.providerId || 'builtin://hs-stream/' + movie.provider;
    const mediaId = movie.mediaId || movie.slug;
    const stableKey = `${providerId}|${mediaId}|${dub}`;
    const durationMs = Math.round((video.duration || 0) * 1000);
    const positionMs = Math.round((video.currentTime || 0) * 1000);
    if (durationMs < 30_000) return null;

    return {
      stable_key: stableKey,
      schema_version: 3,
      provider_id: providerId,
      media_id: mediaId,
      episode_id: ep.id || ep.slug,
      legacy_channel_id: null,
      dub_status: dub,
      season: (activeContext.activeServerIndex || 0) + 1,
      episode: ep.number || 1,
      parent_id: null,
      legacy_episode_id: null,
      title: movie.title,
      poster: movie.posterUrl || movie.backdropUrl || null,
      media_url: movie.mediaUrl || null,
      tv_type: movie.tvType || 'TvSeries',
      stream_url: ep.streamUrl || null,
      position_ms: positionMs,
      duration_ms: durationMs,
      watched_at: Date.now(),
      is_completed: durationMs > 0 && (positionMs * 100) / durationMs >= 95,
    };
  }

  function updateSkipAdLabel() {
    const sec = Number(activeSkipSettings?.ad_skip_seconds || 30);
    const lbl = document.getElementById('hs-skip-ad-sec-label');
    if (lbl) lbl.textContent = `+${sec > 0 ? sec : 30}s`;
  }

  function setupVideoListeners() {
    const video = document.getElementById('hs-video-player');
    if (!video || video._hsBound) return;
    video._hsBound = true;

    video.addEventListener('timeupdate', () => {
      const now = Date.now();
      if (now - lastRecordMs > 10_000) {
        lastRecordMs = now;
        const row = currentHistoryPayload(video);
        if (row && window.HsSync) window.HsSync.recordWatchProgress(row);
      }

      const skipBtn = document.getElementById('hs-skip-floating-btn');
      if (activeSkipSettings && Number(activeSkipSettings.intro_end_seconds) > Number(activeSkipSettings.intro_start_seconds)) {
        const start = Number(activeSkipSettings.intro_start_seconds || 0);
        const end = Number(activeSkipSettings.intro_end_seconds || 0);
        const cur = video.currentTime || 0;
        const inRange = cur >= start && cur < end - 1.5;

        if (inRange && autoSkipEnabled && !skippedIntroForEpisode) {
          skippedIntroForEpisode = true;
          video.currentTime = end;
          window.HsSync?.toast('Đã tự động bỏ qua giới thiệu');
        }
        skipBtn?.classList.toggle('is-visible', inRange && !skippedIntroForEpisode);
      } else {
        skipBtn?.classList.remove('is-visible');
      }
    });

    const flushCheckpoint = () => {
      const row = currentHistoryPayload(video);
      if (row && window.HsSync) window.HsSync.recordWatchProgress(row);
    };
    video.addEventListener('pause', flushCheckpoint);
    video.addEventListener('seeked', flushCheckpoint);
    video.addEventListener('ended', () => {
      flushCheckpoint();
      if (autoNextEnabled) playNextEpisode();
    });
  }

  function playNextEpisode() {
    if (!activeContext?.movie || !activeContext?.activeEpisode) return;
    const svIdx = activeContext.activeServerIndex || 0;
    const server = activeContext.movie.servers?.[svIdx];
    if (!server?.episodes?.length) return;
    const idx = server.episodes.findIndex((e) => e.slug === activeContext.activeEpisode.slug);
    if (idx >= 0 && idx + 1 < server.episodes.length) {
      switchEpisodeInPlace(svIdx, server.episodes[idx + 1].slug);
    } else {
      window.HsSync?.toast('Đã hết danh sách tập ở server này');
    }
  }

  async function resolveAndPlayYanHH3D(ep) {
    setLoading(true, 'Đang tải danh sách chất lượng YANHH3D (4K / 1080 / HD)...');
    try {
      const res = await fetch('/api/stream/yanhh3d/resolve?url=' + encodeURIComponent(ep.sourceUrl));
      const json = await res.json();
      const sources = json.sources || [];
      setLoading(false);
      if (sources.length > 0) {
        const qualityOptions = sources.map((s) => ({
          label: s.name || 'HLS',
          kind: 'stream',
          type: s.type,
          url: s.url,
          fallbackEmbed: s.proxyUrl || '',
        }));
        renderQualitySelector(qualityOptions, 0);
        const first = qualityOptions[0];
        playStream(first.url, first.type, first.fallbackEmbed);
        return true;
      }
    } catch {
      setLoading(false);
    }
    return false;
  }

  async function switchEpisodeInPlace(serverIdx, epSlug) {
    if (!activeContext?.movie) return;
    const movie = activeContext.movie;
    const server = movie.servers?.[serverIdx];
    if (!server) return;
    const ep = server.episodes.find((e) => e.slug === epSlug) || server.episodes[0];
    if (!ep) return;

    activeContext.activeServerIndex = serverIdx;
    activeContext.activeEpisode = ep;
    skippedIntroForEpisode = false;
    renderQualitySelector([], 0);

    const newUrl = `/xem-phim/${encodeURIComponent(movie.provider)}/${encodeURIComponent(movie.slug)}?ep=${encodeURIComponent(ep.slug)}&sv=${serverIdx}`;
    window.history.pushState({ hsSpa: true }, '', newUrl);

    const lbl = document.getElementById('hs-watch-ep-label');
    if (lbl) lbl.textContent = `— ${ep.name}`;
    const modeBadge = document.getElementById('hs-player-mode-badge');
    if (modeBadge) modeBadge.textContent = server.name;

    document.querySelectorAll('[data-watch-server]').forEach((b) => {
      b.classList.toggle('is-active', Number(b.getAttribute('data-watch-server')) === serverIdx);
    });
    document.querySelectorAll('[data-watch-ep-panel]').forEach((p) => {
      p.style.display = Number(p.getAttribute('data-watch-ep-panel')) === serverIdx ? '' : 'none';
    });
    document.querySelectorAll('[data-watch-ep]').forEach((b) => {
      const same = b.getAttribute('data-watch-ep') === ep.slug && Number(b.getAttribute('data-watch-sv')) === serverIdx;
      b.classList.toggle('is-active', same);
    });

    if (movie.provider === 'yanhh3d' && ep.sourceUrl) {
      const ok = await resolveAndPlayYanHH3D(ep);
      if (ok) return;
    }

    if (ep.streamUrl && ep.embedUrl) {
      renderQualitySelector([
        { label: 'HLS Sạch QC', kind: 'stream', type: 'm3u8', url: ep.streamUrl, fallbackEmbed: ep.embedUrl },
        { label: 'Embed Dự Phòng', kind: 'stream', type: 'embed', url: ep.embedUrl, fallbackEmbed: '' },
      ], 0);
      playStream(ep.streamUrl, 'm3u8', ep.embedUrl);
    } else if (ep.streamUrl) {
      renderQualitySelector([{ label: 'HLS Sạch QC', kind: 'stream', type: 'm3u8', url: ep.streamUrl, fallbackEmbed: '' }], 0);
      playStream(ep.streamUrl, 'm3u8', '');
    } else if (ep.embedUrl) {
      renderQualitySelector([{ label: 'Trình phát Embed', kind: 'stream', type: 'embed', url: ep.embedUrl, fallbackEmbed: '' }], 0);
      playStream(ep.embedUrl, 'embed');
    } else {
      window.HsSync?.toast('Không tìm thấy luồng phát cho tập này');
    }
  }

  async function initWatchPage() {
    const rawEl = document.getElementById('hs-watch-context');
    if (!rawEl) {
      destroyPlayer();
      window.HsAiDub?.stop();
      activeContext = null;
      return;
    }

    try {
      activeContext = JSON.parse(rawEl.textContent || '{}');
    } catch {
      return;
    }

    skippedIntroForEpisode = false;
    setupVideoListeners();

    if (activeContext.skipMovieId && window.HsSync) {
      activeSkipSettings = await window.HsSync.loadSkipSettings(activeContext.skipMovieId);
      if (activeSkipSettings && activeSkipSettings.auto_skip_intro_enabled !== undefined) {
        autoSkipEnabled = Boolean(activeSkipSettings.auto_skip_intro_enabled);
        document.getElementById('hs-toggle-autoskip')?.classList.toggle('is-on', autoSkipEnabled);
        const st = document.getElementById('hs-autoskip-state');
        if (st) st.textContent = autoSkipEnabled ? 'ON' : 'OFF';
      }
      updateSkipAdLabel();
    }

    const ep = activeContext.activeEpisode;
    const yanSources = activeContext.yanhh3dSources || [];
    if (yanSources.length > 0) {
      const qualityOptions = yanSources.map((s) => ({
        label: s.name || 'HLS',
        kind: 'stream',
        type: s.type,
        url: s.url,
        fallbackEmbed: s.proxyUrl || '',
      }));
      renderQualitySelector(qualityOptions, 0);
      const first = qualityOptions[0];
      playStream(first.url, first.type, first.fallbackEmbed);
    } else if (activeContext.movie?.provider === 'yanhh3d' && ep?.sourceUrl) {
      await resolveAndPlayYanHH3D(ep);
    } else if (ep?.streamUrl && ep?.embedUrl) {
      renderQualitySelector([
        { label: 'HLS Sạch QC', kind: 'stream', type: 'm3u8', url: ep.streamUrl, fallbackEmbed: ep.embedUrl },
        { label: 'Embed Dự Phòng', kind: 'stream', type: 'embed', url: ep.embedUrl, fallbackEmbed: '' },
      ], 0);
      playStream(ep.streamUrl, 'm3u8', ep.embedUrl);
    } else if (ep?.streamUrl) {
      renderQualitySelector([{ label: 'HLS Sạch QC', kind: 'stream', type: 'm3u8', url: ep.streamUrl, fallbackEmbed: '' }], 0);
      playStream(ep.streamUrl, 'm3u8', '');
    } else if (ep?.embedUrl) {
      renderQualitySelector([{ label: 'Trình phát Embed', kind: 'stream', type: 'embed', url: ep.embedUrl, fallbackEmbed: '' }], 0);
      playStream(ep.embedUrl, 'embed');
    }
  }

  document.addEventListener('click', (e) => {
    const t = elFromTarget(e.target);
    if (!t) return;

    const qualBtn = t.closest('[data-quality-idx]');
    if (qualBtn) {
      const idx = Number(qualBtn.getAttribute('data-quality-idx') || 0);
      const chosen = currentQualitySources[idx];
      if (!chosen) return;

      document.querySelectorAll('[data-quality-idx]').forEach((b) => b.classList.toggle('is-active', b === qualBtn));
      activeQualityIdx = idx;

      if (chosen.kind === 'hls-level' && hlsInstance) {
        hlsInstance.currentLevel = chosen.level;
        window.HsSync?.toast(`Đã chuyển chất lượng: ${chosen.label}`);
        return;
      }

      const video = document.getElementById('hs-video-player');
      const curTime = video && video.style.display !== 'none' ? video.currentTime : 0;
      playStream(chosen.url, chosen.type, chosen.fallbackEmbed || '', curTime);
      window.HsSync?.toast(`Đã chuyển nguồn: ${chosen.label}`);
      return;
    }

    const svBtn = t.closest('[data-watch-server]');
    if (svBtn && activeContext?.movie) {
      const svIdx = Number(svBtn.getAttribute('data-watch-server') || 0);
      const server = activeContext.movie.servers?.[svIdx];
      const curNum = activeContext.activeEpisode?.number;
      const matched = server?.episodes?.find((x) => x.number === curNum) || server?.episodes?.[0];
      if (matched) switchEpisodeInPlace(svIdx, matched.slug);
      return;
    }

    const epBtn = t.closest('[data-watch-ep]');
    if (epBtn) {
      const svIdx = Number(epBtn.getAttribute('data-watch-sv') || 0);
      const epSlug = epBtn.getAttribute('data-watch-ep');
      if (epSlug) switchEpisodeInPlace(svIdx, epSlug);
      return;
    }

    if (t.closest('#hs-skip-floating-btn')) {
      const video = document.getElementById('hs-video-player');
      if (video && activeSkipSettings) {
        skippedIntroForEpisode = true;
        video.currentTime = Number(activeSkipSettings.intro_end_seconds || 0);
        t.closest('#hs-skip-floating-btn').classList.remove('is-visible');
      }
      return;
    }

    if (t.closest('#hs-skip-ad-btn')) {
      const video = document.getElementById('hs-video-player');
      const adSec = Number(activeSkipSettings?.ad_skip_seconds || 30) || 30;
      if (video && video.style.display !== 'none') {
        const target = Math.min((video.duration || Infinity) - 0.5, (video.currentTime || 0) + adSec);
        video.currentTime = Math.max(0, target);
        window.HsSync?.toast(`Đã bỏ qua quảng cáo +${adSec}s`);
      } else {
        window.HsSync?.toast('Không tua trực tiếp được trên trình phát Embed iframe');
      }
      return;
    }

    if (t.closest('#hs-toggle-autoskip')) {
      autoSkipEnabled = !autoSkipEnabled;
      const btn = document.getElementById('hs-toggle-autoskip');
      const state = document.getElementById('hs-autoskip-state');
      btn?.classList.toggle('is-on', autoSkipEnabled);
      if (state) state.textContent = autoSkipEnabled ? 'ON' : 'OFF';
      return;
    }

    if (t.closest('#hs-toggle-autonext')) {
      autoNextEnabled = !autoNextEnabled;
      const btn = document.getElementById('hs-toggle-autonext');
      const state = document.getElementById('hs-autonext-state');
      btn?.classList.toggle('is-on', autoNextEnabled);
      if (state) state.textContent = autoNextEnabled ? 'ON' : 'OFF';
      return;
    }

    if (t.closest('#hs-toggle-theater')) {
      const isTheater = document.body.classList.toggle('is-theater-mode');
      const btn = document.getElementById('hs-toggle-theater');
      const state = document.getElementById('hs-theater-state');
      btn?.classList.toggle('is-on', isTheater);
      if (state) state.textContent = isTheater ? 'ON' : 'OFF';
      return;
    }

    if (t.closest('#hs-next-episode-btn')) {
      playNextEpisode();
      return;
    }

    const presetBtn = t.closest('[data-ad-preset]');
    if (presetBtn) {
      const input = document.getElementById('hs-skip-ad-sec');
      if (input) input.value = presetBtn.getAttribute('data-ad-preset') || '30';
      return;
    }

    if (t.closest('#hs-open-skip-modal')) {
      document.getElementById('hs-skip-start').value = Number(activeSkipSettings?.intro_start_seconds || 0);
      document.getElementById('hs-skip-end').value = Number(activeSkipSettings?.intro_end_seconds || 90);
      document.getElementById('hs-skip-ad-sec').value = Number(activeSkipSettings?.ad_skip_seconds ?? 30);
      document.getElementById('hs-skip-auto-check').checked = activeSkipSettings?.auto_skip_intro_enabled !== false;
      document.getElementById('hs-skip-modal')?.classList.add('is-open');
    }
  });

  document.addEventListener('submit', async (e) => {
    const formEl = elFromTarget(e.target);
    if (formEl?.id === 'hs-skip-form' && activeContext?.skipMovieId && window.HsSync) {
      e.preventDefault();
      const start = Number(document.getElementById('hs-skip-start').value || 0);
      const end = Number(document.getElementById('hs-skip-end').value || 0);
      const adSec = Number(document.getElementById('hs-skip-ad-sec').value || 30);
      const autoCheck = document.getElementById('hs-skip-auto-check').checked;
      autoSkipEnabled = autoCheck;
      document.getElementById('hs-toggle-autoskip')?.classList.toggle('is-on', autoSkipEnabled);
      const st = document.getElementById('hs-autoskip-state');
      if (st) st.textContent = autoSkipEnabled ? 'ON' : 'OFF';

      activeSkipSettings = await window.HsSync.saveSkipSettings(
        activeContext.skipMovieId,
        activeContext.movie?.title || '',
        start,
        end,
        autoCheck,
        adSec
      );
      updateSkipAdLabel();
      document.getElementById('hs-skip-modal')?.classList.remove('is-open');
    }
  });

  async function ensureHlsForAiDub() {
    if (currentStreamType !== 'embed' && currentStreamUrl) {
      return { ok: true, streamUrl: currentStreamUrl, streamType: currentStreamType };
    }

    // 1. Check existing quality selector options for a direct HLS / video source
    const hlsQualIdx = currentQualitySources.findIndex(
      (q) => q.type === 'm3u8' || q.type === 'video' || q.kind === 'hls-level'
    );
    if (hlsQualIdx >= 0) {
      const chosen = currentQualitySources[hlsQualIdx];
      renderQualitySelector(currentQualitySources, hlsQualIdx);
      if (chosen.url) {
        await playStream(chosen.url, chosen.type || 'm3u8', chosen.fallbackEmbed || '', null, { notifyAi: false });
        window.HsSync?.toast(`Đã tự chuyển sang nguồn ${chosen.label} để dùng Suri AI`);
        return { ok: currentStreamType !== 'embed', streamUrl: currentStreamUrl, streamType: currentStreamType };
      }
    }

    // 2. Check active episode's own streamUrl (in case HLS failed temporarily before) or merged HLS server
    const curEp = activeContext?.activeEpisode;
    if (curEp?.streamUrl) {
      await playStream(curEp.streamUrl, 'm3u8', curEp.embedUrl || '', null, { notifyAi: false });
      window.HsSync?.toast('Đã chuyển sang nguồn HLS Sạch QC để dùng Suri AI');
      return { ok: currentStreamType !== 'embed', streamUrl: currentStreamUrl, streamType: currentStreamType };
    }

    const movie = activeContext?.movie;
    if (movie?.servers?.length) {
      const epNum = Number(curEp?.number || 1);
      for (let i = 0; i < movie.servers.length; i++) {
        const sv = movie.servers[i];
        const matched = sv.episodes?.find((x) => x.number === epNum || x.slug === curEp?.slug) || sv.episodes?.[0];
        if (matched?.streamUrl) {
          await playStream(matched.streamUrl, 'm3u8', matched.embedUrl || '', null, { notifyAi: false });
          window.HsSync?.toast(`Đã chuyển sang server ${sv.name} để dùng Suri AI`);
          return { ok: currentStreamType !== 'embed', streamUrl: currentStreamUrl, streamType: currentStreamType };
        }
      }
    }

    // 3. Cross-provider lookup (e.g. Nguồn C embed-only -> find KKPHIM/YANHH3D HLS stream)
    if (movie?.title) {
      try {
        const params = new URLSearchParams({
          title: movie.title || '',
          orig: movie.originalTitle || '',
          year: movie.year ? String(movie.year) : '',
          ep: String(curEp?.number || curEp?.slug || '1'),
        });
        const res = await fetch('/api/aidub/find-hls-fallback?' + params.toString());
        if (res.ok) {
          const data = await res.json();
          if (data?.found && data.streamUrl) {
            const opts = [
              { label: data.label || 'HLS Sạch QC', kind: 'stream', type: 'm3u8', url: data.streamUrl, fallbackEmbed: data.embedUrl || '' },
              ...currentQualitySources,
            ];
            renderQualitySelector(opts, 0);
            await playStream(data.streamUrl, 'm3u8', data.embedUrl || '', null, { notifyAi: false });
            window.HsSync?.toast(`Đã tự động ghép ${data.label || 'nguồn HLS'} cho Suri AI`);
            return { ok: currentStreamType !== 'embed', streamUrl: currentStreamUrl, streamType: currentStreamType };
          }
        }
      } catch {
        // ignore fallback lookup error
      }
    }

    return { ok: false, streamUrl: currentStreamUrl, streamType: currentStreamType };
  }

  window.HsPlayer = {
    destroy: destroyPlayer,
    getActiveStream: () => ({ url: currentStreamUrl, type: currentStreamType }),
    ensureHlsForAiDub,
  };

  onReady(initWatchPage);
  document.addEventListener('hs:page-loaded', initWatchPage);
})();
