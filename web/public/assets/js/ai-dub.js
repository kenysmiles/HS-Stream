(function () {
  const LS_AI_PREF = 'hs_ai_dub_settings_v1';
  const DEFAULT_SERVER_URL = 'https://kenysmiles-hstranslator-narration.hf.space';
  const PROVIDER_BADGES = {
    vieneu_onnx: 'VieNeu',
    piper_onnx: 'Piper',
    edge_tts: 'Edge',
    local_gpu_f5: 'Clone',
  };

  const BUILTIN_VOICES = [
    { id: 'vieneu_thucdoan', label: 'Thục Đoan (Miền Nam)', description: 'Nữ miền Nam - VieNeu - Kể chuyện truyền cảm (Mặc định)', gender: 'female', provider: 'vieneu_onnx' },
    { id: 'piper_ngochuyen', label: 'Ngọc Huyền Pro (Siêu tốc)', description: 'Nữ - Piper - Nhẹ nhàng, review phim & đọc truyện', gender: 'female', provider: 'piper_onnx' },
    { id: 'ngochuyen', label: 'Ngọc Huyền', description: 'Nữ dịu dàng, truyền cảm (Edge TTS)', gender: 'female', provider: 'edge_tts' },
    { id: 'anhkhoi', label: 'Anh Khôi', description: 'Nam miền Bắc - Sáng rõ, trẻ trung', gender: 'male', provider: 'edge_tts' },
    { id: 'piper_ngocngan', label: 'Nguyễn Ngọc Ngạn (Siêu tốc)', description: 'Nam - Piper - Đọc truyện kinh dị, kể chuyện truyền cảm', gender: 'male', provider: 'piper_onnx' },
    { id: 'piper_minhkhang', label: 'Minh Khang (Siêu tốc)', description: 'Nam - Piper - Tự nhiên, thuyết minh phim tài liệu', gender: 'male', provider: 'piper_onnx' },
    { id: 'piper_manhdung', label: 'Mạnh Dũng (Siêu tốc)', description: 'Nam - Piper - Mạnh mẽ, phim hành động & kiếm hiệp', gender: 'male', provider: 'piper_onnx' },
    { id: 'vieneu_thuydung', label: 'Thùy Dung (Miền Nam)', description: 'Nữ miền Nam - VieNeu - Phong cách tin tức', gender: 'female', provider: 'vieneu_onnx' },
    { id: 'vieneu_trucly', label: 'Trúc Ly (Miền Bắc)', description: 'Nữ miền Bắc - VieNeu - Phong cách tự nhiên', gender: 'female', provider: 'vieneu_onnx' },
    { id: 'clone_c2fbbcdf', label: 'Khang', description: 'Giọng Nam Clone mặc định', gender: 'male', provider: 'local_gpu_f5' },
    { id: 'clone_f1de6509', label: 'Miu', description: 'Giọng Nữ Clone mặc định', gender: 'female', provider: 'local_gpu_f5' },
  ];

  let activeContext = null;
  let activeStreamUrl = '';
  let activeStreamType = 'm3u8';
  let movieSettings = defaultSettings();
  let session = null;
  let useProxyRelay = false;
  let voicesCatalog = [...BUILTIN_VOICES];
  let cues = [];
  let playedCueKeys = new Set();
  let audioBlobs = new Map();
  let fetchingAudio = new Set();
  let pollTimer = null;
  let heartbeatTimer = null;
  let tickTimer = null;
  let statusHideTimer = null;
  let voicePlayer = null;
  let isSpeaking = false;
  let lastTickSec = 0;
  let seekEpoch = 0;
  let submittedClientPlaylist = false;
  let uploadedBatchKeys = new Set();
  let inFlightBatchKeys = new Set();
  let relayQueue = [];
  let activeRelayWorkers = 0;
  let relayAbortController = null;
  let uploadedAudioRelayKeys = new Set();
  let immediatePollTimer = null;
  let inlineSubCues = [];
  let inlineSubName = '';

  function onReady(fn) {
    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', fn);
    } else {
      fn();
    }
  }

  function escapeHtml(s) {
    return String(s || '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
  }

  function csrfToken() {
    return document.querySelector('meta[name="csrf-token"]')?.getAttribute('content') || window.HS_CONFIG?.csrfToken || '';
  }

  function normalizeServerUrl(raw) {
    const fallback = (window.HS_CONFIG?.aidub?.default_server_url || DEFAULT_SERVER_URL).replace(/\/+$/, '');
    const clean = String(raw || '').trim().replace(/\/+$/, '');
    if (!clean || clean === 'undefined' || clean === 'null') return fallback;
    try {
      const u = new URL(clean);
      if (u.protocol === 'http:' || u.protocol === 'https:') {
        return clean;
      }
    } catch {
      // fall back
    }
    return fallback;
  }

  function defaultSettings() {
    return {
      dubEnabled: false,
      subVisible: false,
      duckingEnabled: true,
      originalVolumePercent: 60,
      neonText: true,
      maskHardsubBox: true,
      voiceId: window.HS_CONFIG?.aidub?.default_voice || 'vieneu_thucdoan',
      emotionMode: 'off',
      sourceMode: 'auto',
      syncDelayMs: 0,
      serverUrl: normalizeServerUrl(window.HS_CONFIG?.aidub?.default_server_url),
    };
  }

  function readAllPrefs() {
    try {
      return JSON.parse(localStorage.getItem(LS_AI_PREF) || '{}');
    } catch {
      return {};
    }
  }

  function loadSettingsForMovie(movieKey) {
    const all = readAllPrefs();
    const merged = { ...defaultSettings(), ...(all[movieKey] || {}) };
    merged.serverUrl = normalizeServerUrl(merged.serverUrl);
    return merged;
  }

  function saveSettingsForMovie(movieKey, s) {
    try {
      const all = readAllPrefs();
      all[movieKey] = { ...s, serverUrl: normalizeServerUrl(s.serverUrl) };
      localStorage.setItem(LS_AI_PREF, JSON.stringify(all));
    } catch {
      // ignore
    }
  }

  function showStatus(msg, autoHideMs = 0) {
    const pill = document.getElementById('hs-ai-status-pill');
    if (!pill) return;
    clearTimeout(statusHideTimer);
    if (!msg) {
      pill.classList.remove('is-visible');
      return;
    }
    pill.textContent = msg;
    pill.classList.add('is-visible');
    if (autoHideMs > 0) {
      statusHideTimer = setTimeout(() => pill.classList.remove('is-visible'), autoHideMs);
    }
  }

  function setSubtitleText(text) {
    const box = document.getElementById('hs-ai-subtitle-box');
    if (!box) return;
    const clean = String(text || '').trim();
    box.classList.toggle('no-neon', !movieSettings.neonText);
    box.classList.toggle('no-mask', !movieSettings.maskHardsubBox);
    if (!clean || !movieSettings.subVisible) {
      box.classList.remove('is-visible');
      box.textContent = '';
      return;
    }
    box.textContent = clean;
    box.classList.add('is-visible');
  }

  function updateToolbarButton() {
    const active = movieSettings.dubEnabled || movieSettings.subVisible;
    const btn = document.getElementById('hs-open-aidub-modal');
    const state = document.getElementById('hs-aidub-state');
    btn?.classList.toggle('is-on', active);
    if (state) state.textContent = movieSettings.dubEnabled ? 'ON' : (movieSettings.subVisible ? 'SUB' : 'OFF');
  }

  function applyVideoVolume() {
    const video = document.getElementById('hs-video-player');
    if (!video) return;
    if (movieSettings.dubEnabled && movieSettings.duckingEnabled) {
      video.volume = Math.max(0, Math.min(1, movieSettings.originalVolumePercent / 100));
    } else {
      video.volume = 1;
    }
  }

  function updateSliderVisual(sliderEl) {
    if (!sliderEl) return;
    const val = Math.max(0, Math.min(100, Number(sliderEl.value || 60)));
    sliderEl.style.setProperty('--range-pct', `${val}%`);
    const labelEl = document.getElementById('hs-ai-orig-vol-val');
    if (labelEl) labelEl.textContent = `${val}%`;
  }

  function syncFileUploadVisibility() {
    const wrap = document.getElementById('hs-ai-file-wrap');
    const mode = document.getElementById('hs-ai-source-mode')?.value || 'auto';
    if (!wrap) return;
    wrap.classList.toggle('is-visible', mode === 'file' || inlineSubCues.length > 0);
  }

  function closeAllCustomSelects(exceptRoot = null) {
    document.querySelectorAll('.hs-cselect.is-open').forEach((node) => {
      if (node !== exceptRoot) node.classList.remove('is-open');
    });
  }

  function voiceMetaForOption(opt) {
    const meta = voicesCatalog.find((v) => v.id === opt.value);
    if (meta) return meta;
    return { id: opt.value, label: opt.textContent || opt.value, description: '', gender: '', provider: '' };
  }

  function renderCustomSelect(selectEl) {
    if (!selectEl) return;
    const isVoice = selectEl.getAttribute('data-hs-select') === 'voice';
    let wrapper = selectEl.closest('.hs-cselect');
    if (!wrapper) {
      wrapper = document.createElement('div');
      wrapper.className = 'hs-cselect';
      selectEl.parentNode.insertBefore(wrapper, selectEl);
      wrapper.appendChild(selectEl);
      selectEl.classList.add('hs-cselect-native');
    }

    const triggerExisting = wrapper.querySelector('.hs-cselect-trigger');
    const menuExisting = wrapper.querySelector('.hs-cselect-menu');
    triggerExisting?.remove();
    menuExisting?.remove();

    const opts = Array.from(selectEl.options);
    const activeOpt = opts.find((o) => o.selected) || opts[0];
    const activeMeta = activeOpt ? voiceMetaForOption(activeOpt) : { label: 'Chọn...', description: '', gender: '', provider: '' };
    const activeBadge = isVoice ? (PROVIDER_BADGES[String(activeMeta.provider || '').toLowerCase()] || '') : '';

    const trigger = document.createElement('button');
    trigger.type = 'button';
    trigger.className = 'hs-cselect-trigger';
    trigger.setAttribute('aria-haspopup', 'listbox');
    trigger.innerHTML = `
      <span class="hs-cselect-val">
        ${isVoice ? `<span class="hs-voice-avatar ${activeMeta.gender === 'female' ? 'is-female' : (activeMeta.gender === 'male' ? 'is-male' : '')}" style="width:24px;height:24px;border-radius:7px;display:grid;place-items:center;font-size:12px;background:rgba(255,255,255,0.08);">${activeMeta.gender === 'female' ? '♀' : '♂'}</span>` : ''}
        <span class="hs-cselect-title">${escapeHtml(activeMeta.label)}</span>
        ${activeBadge ? `<span class="hs-cselect-badge">${escapeHtml(activeBadge)}</span>` : ''}
      </span>
      <svg class="hs-cselect-chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2">
        <path d="m6 9 6 6 6-6"></path>
      </svg>
    `;

    const menu = document.createElement('div');
    menu.className = 'hs-cselect-menu';
    menu.setAttribute('role', 'listbox');

    opts.forEach((opt) => {
      const selected = opt.value === selectEl.value;
      const meta = voiceMetaForOption(opt);
      const badge = isVoice ? (PROVIDER_BADGES[String(meta.provider || '').toLowerCase()] || '') : '';
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = `hs-cselect-opt${selected ? ' is-selected' : ''}`;
      btn.setAttribute('data-cselect-val', opt.value);

      if (isVoice) {
        const gClass = meta.gender === 'female' ? 'is-female' : (meta.gender === 'male' ? 'is-male' : '');
        const gIcon = meta.gender === 'female' ? '♀' : '♂';
        btn.innerHTML = `
          <span class="hs-voice-avatar ${gClass}">${gIcon}</span>
          <span class="hs-voice-meta">
            <strong>${escapeHtml(meta.label)}</strong>
            ${meta.description ? `<small>${escapeHtml(meta.description)}</small>` : ''}
          </span>
          ${badge ? `<span class="hs-cselect-badge">${escapeHtml(badge)}</span>` : ''}
          <span class="hs-cselect-check">✓</span>
        `;
      } else {
        btn.innerHTML = `
          <span class="hs-voice-meta">
            <strong>${escapeHtml(opt.textContent || opt.value)}</strong>
          </span>
          <span class="hs-cselect-check">✓</span>
        `;
      }

      btn.addEventListener('click', (e) => {
        e.stopPropagation();
        selectEl.value = opt.value;
        selectEl.dispatchEvent(new Event('change', { bubbles: true }));
        closeAllCustomSelects();
        renderCustomSelect(selectEl);
      });
      menu.appendChild(btn);
    });

    trigger.addEventListener('click', (e) => {
      e.stopPropagation();
      const willOpen = !wrapper.classList.contains('is-open');
      closeAllCustomSelects(wrapper);
      wrapper.classList.toggle('is-open', willOpen);
    });

    wrapper.appendChild(trigger);
    wrapper.appendChild(menu);
  }

  function renderAllCustomSelects() {
    document.querySelectorAll('#hs-aidub-modal select[data-hs-select]').forEach((el) => {
      renderCustomSelect(el);
    });
  }

  function parseTimestampSec(raw) {
    const parts = raw.trim().replace(',', '.').split(':');
    if (parts.length < 2 || parts.length > 3) return null;
    const s = parseFloat(parts[parts.length - 1]);
    if (!Number.isFinite(s)) return null;
    if (parts.length === 2) return Number(parts[0]) * 60 + s;
    return Number(parts[0]) * 3600 + Number(parts[1]) * 60 + s;
  }

  function parseSubtitleText(text) {
    const clean = text.replace(/^\uFEFF/, '').trim();
    const lines = clean.split(/\r?\n/);
    const out = [];

    if (clean.includes('[Events]') && clean.includes('Dialogue:')) {
      for (const rawLine of lines) {
        if (!rawLine.startsWith('Dialogue:')) continue;
        const parts = rawLine.slice(9).split(',');
        if (parts.length < 10) continue;
        const start = parseTimestampSec(parts[1]);
        const end = parseTimestampSec(parts[2]);
        const txt = parts.slice(9).join(',').replace(/\{[^}]*\}/g, '').replace(/\\[Nn]/g, ' ').trim();
        if (start !== null && end !== null && end > start && txt) {
          out.push({ start, end, text: txt });
        }
      }
      return out.sort((a, b) => a.start - b.start);
    }

    const rangeRe = /(\d{1,2}:)?(\d{1,2}):(\d{1,2})([.,](\d{1,3}))?\s*-->\s*(\d{1,2}:)?(\d{1,2}):(\d{1,2})([.,](\d{1,3}))?/;
    for (let i = 0; i < lines.length; i++) {
      const m = lines[i].match(rangeRe);
      if (!m) continue;
      const startStr = `${m[1] || ''}${m[2]}:${m[3]}.${(m[5] || '0').padEnd(3, '0')}`;
      const endStr = `${m[6] || ''}${m[7]}:${m[8]}.${(m[10] || '0').padEnd(3, '0')}`;
      const start = parseTimestampSec(startStr);
      const end = parseTimestampSec(endStr);
      const body = [];
      i++;
      while (i < lines.length && lines[i].trim() !== '' && !rangeRe.test(lines[i])) {
        if (!/^\d+$/.test(lines[i].trim())) body.push(lines[i].trim());
        i++;
      }
      const txt = body.join(' ').replace(/<[^>]+>/g, '').trim();
      if (start !== null && end !== null && end > start && txt) {
        out.push({ start, end, text: txt });
      }
    }
    return out.sort((a, b) => a.start - b.start);
  }

  async function refreshVoicesDropdown() {
    const sel = document.getElementById('hs-ai-voice');
    const connBadge = document.getElementById('hs-ai-conn-badge');
    if (!sel) return;

    const serverUrl = normalizeServerUrl(document.getElementById('hs-ai-server')?.value || movieSettings.serverUrl);
    if (connBadge) {
      connBadge.classList.remove('is-ok', 'is-offline');
      connBadge.textContent = 'Đang kiểm tra...';
    }

    // Paint cached/builtin list immediately so custom UI never looks empty
    sel.innerHTML = voicesCatalog.map((v) => `<option value="${escapeHtml(v.id)}">${escapeHtml(v.label)}</option>`).join('');
    sel.value = movieSettings.voiceId || 'vieneu_thucdoan';
    if (!sel.value && voicesCatalog.length) sel.value = voicesCatalog[0].id;
    renderCustomSelect(sel);

    try {
      const res = await fetch(`/api/aidub/config?server=${encodeURIComponent(serverUrl)}`);
      if (res.ok) {
        const cfg = await res.json();
        if (Array.isArray(cfg.voices) && cfg.voices.length) {
          voicesCatalog = cfg.voices.filter((v) => v.id && v.id !== 'auto_multi');
          sel.innerHTML = voicesCatalog.map((v) => `<option value="${escapeHtml(v.id)}">${escapeHtml(v.label)}</option>`).join('');
          sel.value = movieSettings.voiceId || cfg.defaultVoiceId || 'vieneu_thucdoan';
          if (!sel.value && voicesCatalog.length) sel.value = voicesCatalog[0].id;
          renderCustomSelect(sel);
        }
        if (connBadge) {
          if (cfg.upstreamReachable) {
            connBadge.classList.add('is-ok');
            connBadge.textContent = '● Suri AI Sẵn sàng';
          } else {
            connBadge.classList.add('is-offline');
            connBadge.textContent = '● Chờ kết nối';
          }
        }
      }
    } catch {
      if (connBadge) {
        connBadge.classList.add('is-offline');
        connBadge.textContent = '● Tạm mất kết nối';
      }
    }
  }

  function stopVoiceAudio() {
    if (voicePlayer) {
      try {
        voicePlayer.pause();
        voicePlayer.src = '';
      } catch {
        // ignore
      }
    }
    isSpeaking = false;
  }

  async function stopSession() {
    clearTimeout(pollTimer);
    clearTimeout(immediatePollTimer);
    clearInterval(heartbeatTimer);
    clearInterval(tickTimer);
    if (relayAbortController) {
      try {
        relayAbortController.abort();
      } catch {
        // ignore
      }
      relayAbortController = null;
    }
    stopVoiceAudio();
    const prev = session;
    const prevProxy = useProxyRelay;
    session = null;
    useProxyRelay = false;
    cues = [];
    playedCueKeys.clear();
    submittedClientPlaylist = false;
    uploadedBatchKeys.clear();
    inFlightBatchKeys.clear();
    relayQueue = [];
    activeRelayWorkers = 0;
    uploadedAudioRelayKeys.clear();
    for (const url of audioBlobs.values()) {
      URL.revokeObjectURL(url);
    }
    audioBlobs.clear();
    fetchingAudio.clear();
    showStatus('');
    setSubtitleText('');
    applyVideoVolume();

    if (prev) {
      const base = normalizeServerUrl(prev.serverUrl || movieSettings.serverUrl);
      if (prevProxy) {
        fetch('/api/aidub/cancel', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', 'X-CSRF-TOKEN': csrfToken(), 'X-Session-Token': prev.token },
          body: JSON.stringify({ sessionId: prev.sessionId, serverUrl: base }),
        }).catch(() => null);
      } else {
        fetch(`${base}/api/watch/sessions/${encodeURIComponent(prev.sessionId)}/asr/cancel`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', 'X-Session-Token': prev.token },
          body: '{}',
        }).catch(() => null);
      }
    }
  }

  function buildIdentity() {
    const movie = activeContext?.movie || {};
    const ep = activeContext?.activeEpisode || {};
    const prefix = movie.provider === 'yanhh3d' ? 'yan_' : (movie.provider === 'nguonc' ? 'ngc_' : 'kk_');
    return {
      platform: movie.provider || 'kkphim',
      bvid: `${prefix}${movie.slug || 'movie'}`,
      cid: ep.id || ep.slug || 'tap-1',
      page: Number(ep.number || 1),
      title: `${movie.title || 'HS Stream'}${ep.name ? ' - ' + ep.name : ''}`,
    };
  }

  async function createSessionViaDirectFallback(serverUrl, payloadBase, streamUrl) {
    let hlsPlaylistUrl = null;
    let hlsPlaylistText = null;
    let resolvedVideoUrl = streamUrl;
    if (streamUrl.includes('/api/stream/hls.m3u8')) {
      try {
        const plRes = await fetch('/api/aidub/resolve-playlist?stream=' + encodeURIComponent(streamUrl));
        if (plRes.ok) {
          const plJson = await plRes.json();
          hlsPlaylistUrl = plJson.playlistUrl || null;
          hlsPlaylistText = plJson.playlistText || null;
          if (hlsPlaylistUrl) resolvedVideoUrl = hlsPlaylistUrl;
        }
      } catch {
        // continue
      }
    }

    const body = { ...payloadBase };
    if (resolvedVideoUrl && resolvedVideoUrl.startsWith('http')) body.videoUrl = resolvedVideoUrl;
    if (hlsPlaylistUrl && hlsPlaylistText) {
      body.hlsPlaylistUrl = hlsPlaylistUrl;
      body.hlsPlaylistText = hlsPlaylistText;
    }
    body.url = body.publicUrl || body.videoUrl || 'https://phimapi.com/';

    const res = await fetch(`${serverUrl}/api/watch/sessions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    });
    if (!res.ok) {
      throw new Error(`HTTP ${res.status}`);
    }
    const created = await res.json();
    created.serverUrl = serverUrl;
    return created;
  }

  async function startSession(forceRefresh = false) {
    await stopSession();
    if (!movieSettings.dubEnabled && !movieSettings.subVisible) return;

    // Always sync with current active stream state on HsPlayer
    const liveStream = window.HsPlayer?.getActiveStream?.();
    if (liveStream?.url) {
      activeStreamUrl = liveStream.url;
      activeStreamType = liveStream.type || activeStreamType;
    }

    const mode = movieSettings.sourceMode || 'auto';
    if (mode === 'file' && !inlineSubCues.length) {
      showStatus('Hãy chọn file phụ đề (.srt / .vtt / .ass) trong bảng Suri AI', 4500);
      return;
    }

    if ((activeStreamType === 'embed' || !activeStreamUrl) && mode !== 'file') {
      showStatus('Đang tự động chuyển sang nguồn HLS để bật Suri AI...');
      const ensured = await window.HsPlayer?.ensureHlsForAiDub?.();
      if (ensured?.ok && ensured.streamUrl && ensured.streamType !== 'embed') {
        activeStreamUrl = ensured.streamUrl;
        activeStreamType = ensured.streamType || 'm3u8';
      } else {
        showStatus('Phim này chỉ có Embed iframe (chưa hỗ trợ đọc AI), hãy dùng nguồn file .srt/.vtt.', 5200);
        return;
      }
    }

    const video = document.getElementById('hs-video-player');
    if (!video) return;

    const serverUrl = normalizeServerUrl(movieSettings.serverUrl);
    movieSettings.serverUrl = serverUrl;
    showStatus('Đang kết nối Suri AI...');
    applyVideoVolume();

    const identity = buildIdentity();
    const ep = activeContext?.activeEpisode || {};
    const movie = activeContext?.movie || {};
    const payload = {
      ...identity,
      streamUrl: activeStreamUrl,
      serverUrl,
      publicUrl: movie.mediaUrl || ep.sourceUrl || '',
      sourceMode: mode,
      voice: movieSettings.voiceId || 'vieneu_thucdoan',
      emotionMode: movieSettings.emotionMode || 'off',
      enableAsr: mode !== 'file',
      duration: Number.isFinite(video.duration) ? video.duration : 0,
      initialFrom: Math.max(0, video.currentTime || 0),
      forceRefresh: Boolean(forceRefresh),
    };
    if (mode === 'file' && inlineSubCues.length) {
      payload.inlineCues = inlineSubCues;
    }

    try {
      let created = null;
      const proxyRes = await fetch('/api/aidub/session', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Accept: 'application/json',
          'X-CSRF-TOKEN': csrfToken(),
        },
        body: JSON.stringify(payload),
      });

      if (proxyRes.ok) {
        created = await proxyRes.json();
      } else if (proxyRes.status === 419) {
        created = await createSessionViaDirectFallback(serverUrl, payload, activeStreamUrl);
      } else {
        let errJson = null;
        try {
          errJson = await proxyRes.json();
        } catch {
          // ignore
        }
        showStatus(errJson?.message || `Không kết nối được server Suri AI (HTTP ${proxyRes.status})`, 5200);
        return;
      }

      if (!created?.sessionId || !created?.token) {
        showStatus('Phản hồi phiên Suri AI không hợp lệ', 4500);
        return;
      }

      session = created;
      useProxyRelay = false;
      seekEpoch += 1;
      relayAbortController = new AbortController();
      lastTickSec = Math.max(0, video.currentTime || 0);
      showStatus('Đang chuẩn bị Vietsub & Thuyết minh AI...');
      if (session.hlsRelay) handleHlsRelayInstruction(session.hlsRelay, seekEpoch);
      if (session.audioRelay) handleAudioRelayInstruction(session.audioRelay);
      startLoops();
    } catch {
      try {
        const direct = await createSessionViaDirectFallback(serverUrl, payload, activeStreamUrl);
        if (direct?.sessionId && direct?.token) {
          session = direct;
          useProxyRelay = false;
          seekEpoch += 1;
          relayAbortController = new AbortController();
          lastTickSec = Math.max(0, video.currentTime || 0);
          showStatus('Đang chuẩn bị Vietsub & Thuyết minh AI...');
          if (session.hlsRelay) handleHlsRelayInstruction(session.hlsRelay, seekEpoch);
          if (session.audioRelay) handleAudioRelayInstruction(session.audioRelay);
          startLoops();
          return;
        }
      } catch {
        // fall through
      }
      showStatus('Không kết nối được server Suri AI trên Hugging Face', 5000);
    }
  }

  function stripDisguisedPngHeaderBytes(uint8) {
    const limit = Math.min(uint8.length, 2048);
    const TS_PACKET = 188;
    if (limit < TS_PACKET * 2) return uint8;
    for (let offset = 0; offset < limit - TS_PACKET; offset++) {
      if (uint8[offset] !== 0x47) continue;
      if (uint8[offset + TS_PACKET] !== 0x47) continue;
      if (offset + TS_PACKET * 2 < limit && uint8[offset + TS_PACKET * 2] !== 0x47) continue;
      return offset === 0 ? uint8 : uint8.subarray(offset);
    }
    return uint8;
  }

  async function decryptAes128Browser(cipherUint8, keyBytes, ivHex, seqNo) {
    const iv = new Uint8Array(16);
    const cleanHex = String(ivHex || '').replace(/^0x/i, '').trim();
    if (cleanHex) {
      const padded = cleanHex.padStart(32, '0').slice(0, 32);
      for (let i = 0; i < 16; i++) {
        iv[i] = parseInt(padded.slice(i * 2, i * 2 + 2), 16) || 0;
      }
    } else {
      let v = Math.max(0, Number(seqNo || 0));
      for (let b = 0; b < 8; b++) {
        iv[15 - b] = v & 0xff;
        v = Math.floor(v / 256);
      }
    }
    const cryptoKey = await window.crypto.subtle.importKey('raw', keyBytes, { name: 'AES-CBC' }, false, ['decrypt']);
    const plainBuf = await window.crypto.subtle.decrypt({ name: 'AES-CBC', iv }, cryptoKey, cipherUint8);
    return new Uint8Array(plainBuf);
  }

  function resolveBatchUrls(batch) {
    if (Array.isArray(batch?.urls) && batch.urls.length) return batch.urls.filter(Boolean);
    if (Array.isArray(batch?.segments)) return batch.segments.map((s) => s?.url).filter(Boolean);
    return [];
  }

  async function uploadRelayBatchDirect(activeSess, serverUrl, batch, signal) {
    const urls = resolveBatchUrls(batch);
    if (!urls.length) throw new Error('Empty batch URLs');
    const needsPhpRelay =
      useProxyRelay ||
      Boolean(batch.initByteRange) ||
      urls.some((u) => /\.png(\?|$)/i.test(u) || u.includes('defifa.com')) ||
      (String(batch.key?.method || '').toUpperCase() === 'AES-128' && !window.crypto?.subtle);

    if (needsPhpRelay) {
      throw new Error('Route via PHP relay');
    }

    let initBytes = null;
    if (batch.initUrl) {
      const initRes = await fetch(batch.initUrl, { signal });
      if (!initRes.ok) throw new Error(`init HTTP ${initRes.status}`);
      initBytes = new Uint8Array(await initRes.arrayBuffer());
    }

    let aesKeyBytes = null;
    if (String(batch.key?.method || '').toUpperCase() === 'AES-128' && batch.key?.uri) {
      const keyRes = await fetch(batch.key.uri, { signal });
      if (!keyRes.ok) throw new Error(`key HTTP ${keyRes.status}`);
      const kb = new Uint8Array(await keyRes.arrayBuffer());
      if (kb.length !== 16) throw new Error('Invalid AES key length');
      aesKeyBytes = kb;
    }

    const firstSeq = Array.isArray(batch.segIndices) && batch.segIndices.length ? Number(batch.segIndices[0]) : 0;
    const segBuffers = new Array(urls.length);
    for (let start = 0; start < urls.length; start += 3) {
      const slice = urls.slice(start, start + 3);
      await Promise.all(
        slice.map(async (segUrl, localIdx) => {
          const idx = start + localIdx;
          const res = await fetch(segUrl, { signal });
          if (!res.ok) throw new Error(`seg ${idx} HTTP ${res.status}`);
          let u8 = new Uint8Array(await res.arrayBuffer());
          if (!u8.length) throw new Error(`seg ${idx} empty`);
          if (aesKeyBytes) {
            const seqNo = Array.isArray(batch.segIndices) && batch.segIndices[idx] !== undefined ? Number(batch.segIndices[idx]) : firstSeq + idx;
            u8 = await decryptAes128Browser(u8, aesKeyBytes, batch.key?.iv || '', seqNo);
          }
          segBuffers[idx] = stripDisguisedPngHeaderBytes(u8);
        })
      );
    }

    const totalBytes = (initBytes ? initBytes.length : 0) + segBuffers.reduce((acc, b) => acc + b.length, 0);
    const merged = new Uint8Array(totalBytes);
    let pos = 0;
    if (initBytes) {
      merged.set(initBytes, pos);
      pos += initBytes.length;
    }
    for (const buf of segBuffers) {
      merged.set(buf, pos);
      pos += buf.length;
    }

    const upRes = await fetch(
      `${serverUrl}/api/watch/sessions/${encodeURIComponent(activeSess.sessionId)}/hls-relay?batchKey=${encodeURIComponent(batch.batchKey)}`,
      {
        method: 'POST',
        headers: {
          'Content-Type': 'application/octet-stream',
          'X-Session-Token': activeSess.token,
        },
        body: merged,
        signal,
      }
    );
    if (!upRes.ok) throw new Error(`hls-relay HTTP ${upRes.status}`);
    return await upRes.json();
  }

  async function uploadRelayBatchViaPhp(activeSess, serverUrl, batch, signal) {
    const res = await fetch('/api/aidub/hls-relay', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json',
        'X-CSRF-TOKEN': csrfToken(),
        'X-Session-Token': activeSess.token,
      },
      body: JSON.stringify({
        sessionId: activeSess.sessionId,
        serverUrl,
        batch,
      }),
      signal,
    });
    if (!res.ok) throw new Error(`PHP hls-relay HTTP ${res.status}`);
    return await res.json();
  }

  function pumpRelayQueue(targetSeekEpoch) {
    while (activeRelayWorkers < 2 && relayQueue.length > 0) {
      const item = relayQueue.shift();
      if (!item || !session || item.seekEpoch !== seekEpoch) continue;
      const batch = item.batch;
      const batchKey = String(batch.batchKey || '');
      if (!batchKey || uploadedBatchKeys.has(batchKey) || inFlightBatchKeys.has(batchKey)) continue;

      inFlightBatchKeys.add(batchKey);
      activeRelayWorkers += 1;

      (async () => {
        const activeSess = session;
        const signal = relayAbortController?.signal;
        if (!activeSess || targetSeekEpoch !== seekEpoch) return;
        const serverUrl = normalizeServerUrl(activeSess.serverUrl || movieSettings.serverUrl);

        let result = null;
        try {
          result = await uploadRelayBatchDirect(activeSess, serverUrl, batch, signal);
        } catch (err) {
          if (err?.name === 'AbortError' || !session || targetSeekEpoch !== seekEpoch) return;
          result = await uploadRelayBatchViaPhp(activeSess, serverUrl, batch, signal);
        }

        if (!session || session.sessionId !== activeSess.sessionId || targetSeekEpoch !== seekEpoch) return;

        uploadedBatchKeys.add(batchKey);
        if (result?.hlsRelay) {
          handleHlsRelayInstruction(result.hlsRelay, targetSeekEpoch);
        }
        if (batch.fastStart || cues.length === 0) {
          window.HsAiDubPollNow?.(200);
        }
      })()
        .catch(() => null)
        .finally(() => {
          inFlightBatchKeys.delete(batchKey);
          activeRelayWorkers = Math.max(0, activeRelayWorkers - 1);
          if (session && targetSeekEpoch === seekEpoch) {
            pumpRelayQueue(targetSeekEpoch);
          }
        });
    }
  }

  function handleHlsRelayInstruction(instruction, targetSeekEpoch = seekEpoch) {
    if (!instruction || !session || targetSeekEpoch !== seekEpoch) return;
    const activeSess = session;
    const serverUrl = normalizeServerUrl(activeSess.serverUrl || movieSettings.serverUrl);

    if (instruction.mode === 'playlist' && !submittedClientPlaylist && instruction.m3u8Url) {
      submittedClientPlaylist = true;
      fetch('/api/aidub/hls-playlist', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Accept: 'application/json',
          'X-CSRF-TOKEN': csrfToken(),
          'X-Session-Token': activeSess.token,
        },
        body: JSON.stringify({
          sessionId: activeSess.sessionId,
          serverUrl,
          m3u8Url: instruction.m3u8Url,
          referer: instruction.referer || '',
        }),
        signal: relayAbortController?.signal,
      })
        .then((r) => (r.ok ? r.json() : null))
        .then((data) => {
          if (data?.hlsRelay && session && targetSeekEpoch === seekEpoch) {
            handleHlsRelayInstruction(data.hlsRelay, targetSeekEpoch);
          }
        })
        .catch(() => null);
      return;
    }

    if (instruction.mode === 'segments' && Array.isArray(instruction.batches) && instruction.batches.length > 0) {
      const queuedKeys = new Set(relayQueue.map((q) => String(q.batch?.batchKey || '')));
      for (const batch of instruction.batches) {
        const key = String(batch?.batchKey || '');
        if (!key || uploadedBatchKeys.has(key) || inFlightBatchKeys.has(key) || queuedKeys.has(key)) continue;
        queuedKeys.add(key);
        relayQueue.push({ batch, seekEpoch: targetSeekEpoch });
      }
      relayQueue.sort((a, b) => {
        if (Boolean(a.batch.fastStart) !== Boolean(b.batch.fastStart)) {
          return a.batch.fastStart ? -1 : 1;
        }
        return Number(a.batch.startSec || 0) - Number(b.batch.startSec || 0);
      });
      pumpRelayQueue(targetSeekEpoch);
    }
  }

  function handleAudioRelayInstruction(instruction) {
    if (!instruction || !session) return;
    const activeSess = session;
    const mediaUrl = instruction.mediaUrl || activeStreamUrl;
    if (!mediaUrl || !mediaUrl.startsWith('http')) return;
    const hasSeek = instruction.seekSec !== undefined && instruction.seekSec !== null && Number(instruction.seekSec) >= 0;
    const key = hasSeek ? `win:${Math.floor(Number(instruction.seekSec))}` : 'stage1';
    if (uploadedAudioRelayKeys.has(key)) return;
    uploadedAudioRelayKeys.add(key);

    const serverUrl = normalizeServerUrl(activeSess.serverUrl || movieSettings.serverUrl);
    fetch('/api/aidub/audio-relay', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json',
        'X-CSRF-TOKEN': csrfToken(),
        'X-Session-Token': activeSess.token,
      },
      body: JSON.stringify({
        sessionId: activeSess.sessionId,
        serverUrl,
        mediaUrl,
        referer: instruction.referer || '',
        stage: hasSeek ? 'window' : '1',
        startByte: 0,
        endByte: hasSeek ? 1400000 : Math.max(380000, Number(instruction.stage1Bytes || 420000)),
      }),
      signal: relayAbortController?.signal,
    }).catch(() => {
      uploadedAudioRelayKeys.delete(key);
    });
  }

  function cueKey(c) {
    return `${c.start}:${c.end}`;
  }

  function buildAudioFetchUrl(rawAudioUrl, serverUrl) {
    const absUrl = rawAudioUrl.startsWith('http')
      ? rawAudioUrl
      : `${serverUrl}${rawAudioUrl.startsWith('/') ? '' : '/'}${rawAudioUrl}`;
    if (useProxyRelay) {
      return `/api/aidub/audio?server=${encodeURIComponent(serverUrl)}&path=${encodeURIComponent(absUrl)}`;
    }
    return absUrl;
  }

  async function fetchAudioBlobWithFallback(rawAudioUrl, serverUrl) {
    const absUrl = rawAudioUrl.startsWith('http')
      ? rawAudioUrl
      : `${serverUrl}${rawAudioUrl.startsWith('/') ? '' : '/'}${rawAudioUrl}`;
    if (!useProxyRelay) {
      try {
        const res = await fetch(absUrl);
        if (res.ok) return await res.blob();
      } catch {
        useProxyRelay = true;
      }
    }
    const relayRes = await fetch(`/api/aidub/audio?server=${encodeURIComponent(serverUrl)}&path=${encodeURIComponent(absUrl)}`);
    return relayRes.ok ? await relayRes.blob() : null;
  }

  async function prefetchAudio(incoming, curSec) {
    if (!movieSettings.dubEnabled || !session) return;
    const serverUrl = normalizeServerUrl(session.serverUrl || movieSettings.serverUrl);
    const upcoming = incoming
      .filter((c) => c.end > curSec - 0.5 && c.audioReady && !c.silentCue && c.audioUrl)
      .slice(0, 14);

    for (const c of upcoming) {
      const absUrl = c.audioUrl.startsWith('http') ? c.audioUrl : `${serverUrl}${c.audioUrl.startsWith('/') ? '' : '/'}${c.audioUrl}`;
      if (audioBlobs.has(absUrl) || fetchingAudio.has(absUrl)) continue;
      fetchingAudio.add(absUrl);
      fetchAudioBlobWithFallback(c.audioUrl, serverUrl)
        .then((blob) => {
          if (blob && session) {
            audioBlobs.set(absUrl, URL.createObjectURL(blob));
          }
        })
        .catch(() => null)
        .finally(() => fetchingAudio.delete(absUrl));
    }
  }

  async function fetchSegmentsHybrid(curSec) {
    if (!session) return null;
    const serverUrl = normalizeServerUrl(session.serverUrl || movieSettings.serverUrl);
    const commonParams = new URLSearchParams({
      from: String(curSec),
      fromTime: String(curSec),
      voice: movieSettings.voiceId || 'vieneu_thucdoan',
      emotionMode: movieSettings.emotionMode || 'off',
      targetSeconds: '120',
      includeAudio: movieSettings.dubEnabled ? 'true' : 'false',
      priority: '1',
      progressive: 'true',
    });

    if (!useProxyRelay) {
      try {
        const directRes = await fetch(`${serverUrl}/api/watch/sessions/${encodeURIComponent(session.sessionId)}/segments?${commonParams.toString()}`, {
          headers: { 'X-Session-Token': session.token },
        });
        if (directRes.ok) return await directRes.json();
      } catch {
        useProxyRelay = true;
      }
    }

    commonParams.set('sessionId', session.sessionId);
    commonParams.set('server', serverUrl);
    const proxyRes = await fetch(`/api/aidub/segments?${commonParams.toString()}`, {
      headers: { 'X-Session-Token': session.token },
    });
    return proxyRes.ok ? await proxyRes.json() : null;
  }

  function startLoops() {
    const serverUrl = normalizeServerUrl(session?.serverUrl || movieSettings.serverUrl);

    const poll = async () => {
      if (!session) return;
      clearTimeout(pollTimer);
      clearTimeout(immediatePollTimer);
      const video = document.getElementById('hs-video-player');
      const curSec = Math.max(0, (video?.currentTime || 0) - 0.5);
      let nextDelayMs = 1500;

      try {
        const data = await fetchSegmentsHybrid(curSec);
        if (data && session) {
          if (data.hlsRelay) handleHlsRelayInstruction(data.hlsRelay, seekEpoch);
          if (data.audioRelay) handleAudioRelayInstruction(data.audioRelay);

          if (Array.isArray(data.subtitles)) {
            const map = new Map(cues.map((c) => [cueKey(c), c]));
            for (const nc of data.subtitles) {
              map.set(cueKey(nc), nc);
            }
            cues = Array.from(map.values()).sort((a, b) => a.start - b.start);
            prefetchAudio(cues, curSec);
          }
          if (data.preparationError) {
            showStatus(`Suri AI: ${data.preparationError}`, 5000);
          } else if (data.stageText && data.preparing) {
            showStatus(data.stageText);
          } else if (!data.preparing && cues.length > 0) {
            showStatus('Suri AI đã sẵn sàng', 1800);
          }
          const bufferedAhead = Number(data.readyUntil || 0) - curSec;
          if (data.preparing || data.hlsRelay || data.audioRelay) {
            nextDelayMs = Math.max(450, Math.min(1200, Number(data.retryAfterMs || 700)));
          } else if (bufferedAhead >= 25) {
            nextDelayMs = Math.max(1800, Math.min(3000, Number(data.retryAfterMs || 2000)));
          } else if (Number.isFinite(data.retryAfterMs)) {
            nextDelayMs = Math.max(600, Math.min(2500, Number(data.retryAfterMs)));
          }
        }
      } catch {
        // retry on next tick
      }
      if (session) {
        pollTimer = setTimeout(poll, nextDelayMs);
      }
    };

    window.HsAiDubPollNow = (delayMs = 150) => {
      if (!session) return;
      clearTimeout(immediatePollTimer);
      immediatePollTimer = setTimeout(() => {
        if (session) poll();
      }, delayMs);
    };

    poll();

    heartbeatTimer = setInterval(() => {
      if (!session) return;
      if (useProxyRelay) {
        fetch('/api/aidub/heartbeat', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', 'X-CSRF-TOKEN': csrfToken(), 'X-Session-Token': session.token },
          body: JSON.stringify({ sessionId: session.sessionId, serverUrl }),
        }).catch(() => null);
      } else {
        fetch(`${serverUrl}/api/watch/sessions/${encodeURIComponent(session.sessionId)}/heartbeat`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', 'X-Session-Token': session.token },
          body: '{}',
        }).catch(() => {
          useProxyRelay = true;
        });
      }
    }, 25_000);

    tickTimer = setInterval(() => {
      const video = document.getElementById('hs-video-player');
      if (!video || (!movieSettings.dubEnabled && !movieSettings.subVisible)) return;

      const curSec = video.currentTime || 0;
      const effSec = curSec - (Number(movieSettings.syncDelayMs || 0) / 1000);

      // Handle seek jumps cleanly
      if (Math.abs(curSec - lastTickSec) > 3.0) {
        seekEpoch += 1;
        if (relayAbortController) {
          try {
            relayAbortController.abort();
          } catch {
            // ignore
          }
        }
        relayAbortController = new AbortController();
        relayQueue = [];
        inFlightBatchKeys.clear();
        activeRelayWorkers = 0;

        stopVoiceAudio();
        playedCueKeys.clear();
        cues.forEach((c) => {
          if (c.end <= effSec - 0.4) playedCueKeys.add(cueKey(c));
        });
        clearTimeout(pollTimer);
        window.HsAiDubPollNow?.(150);
      }
      lastTickSec = curSec;

      const activeSub = cues.find((c) => effSec >= c.start - 0.05 && effSec <= c.end + 0.1);
      setSubtitleText(activeSub ? (activeSub.textVi || activeSub.text || '') : '');

      if (!movieSettings.dubEnabled || video.paused || isSpeaking) return;

      const due = cues.find((c) => !playedCueKeys.has(cueKey(c)) && !c.silentCue && c.start <= effSec && effSec - c.start < 5);
      if (!due || !due.audioUrl) return;
      const absUrl = due.audioUrl.startsWith('http') ? due.audioUrl : `${serverUrl}${due.audioUrl.startsWith('/') ? '' : '/'}${due.audioUrl}`;
      const playableUrl = audioBlobs.get(absUrl) || (due.audioReady ? buildAudioFetchUrl(due.audioUrl, serverUrl) : null);
      if (!playableUrl) return;

      playedCueKeys.add(cueKey(due));
      if (!voicePlayer) voicePlayer = new Audio();
      voicePlayer.src = playableUrl;
      voicePlayer.playbackRate = Math.max(1.0, Math.min(1.3, video.playbackRate || 1.0));
      isSpeaking = true;
      voicePlayer.onended = () => { isSpeaking = false; };
      voicePlayer.onerror = () => { isSpeaking = false; };
      voicePlayer.play().catch(() => { isSpeaking = false; });
    }, 100);
  }

  function populateModalFromSettings() {
    document.getElementById('hs-ai-dub-enabled').checked = Boolean(movieSettings.dubEnabled);
    document.getElementById('hs-ai-sub-visible').checked = Boolean(movieSettings.subVisible);
    document.getElementById('hs-ai-ducking').checked = Boolean(movieSettings.duckingEnabled);
    document.getElementById('hs-ai-neon').checked = Boolean(movieSettings.neonText);
    document.getElementById('hs-ai-mask').checked = Boolean(movieSettings.maskHardsubBox);

    const slider = document.getElementById('hs-ai-orig-vol');
    if (slider) {
      slider.value = Number(movieSettings.originalVolumePercent ?? 60);
      updateSliderVisual(slider);
    }

    document.getElementById('hs-ai-emotion').value = movieSettings.emotionMode || 'off';
    document.getElementById('hs-ai-source-mode').value = movieSettings.sourceMode || 'auto';
    document.getElementById('hs-ai-delay').value = String(movieSettings.syncDelayMs || 0);
    document.getElementById('hs-ai-server').value = normalizeServerUrl(movieSettings.serverUrl);
    document.getElementById('hs-ai-file-name').textContent = inlineSubName ? `Đã nạp: ${inlineSubName} (${inlineSubCues.length} câu)` : '';

    syncFileUploadVisibility();
    renderAllCustomSelects();
    refreshVoicesDropdown();
  }

  function readModalToSettings() {
    const dub = document.getElementById('hs-ai-dub-enabled').checked;
    let sub = document.getElementById('hs-ai-sub-visible').checked;
    if (dub && !sub) sub = true;
    return {
      dubEnabled: dub,
      subVisible: sub,
      duckingEnabled: document.getElementById('hs-ai-ducking').checked,
      originalVolumePercent: Number(document.getElementById('hs-ai-orig-vol').value || 60),
      neonText: document.getElementById('hs-ai-neon').checked,
      maskHardsubBox: document.getElementById('hs-ai-mask').checked,
      voiceId: document.getElementById('hs-ai-voice').value || 'vieneu_thucdoan',
      emotionMode: document.getElementById('hs-ai-emotion').value || 'off',
      sourceMode: document.getElementById('hs-ai-source-mode').value || 'auto',
      syncDelayMs: Number(document.getElementById('hs-ai-delay').value || 0),
      serverUrl: normalizeServerUrl(document.getElementById('hs-ai-server').value),
    };
  }

  function onMediaChanged(context, streamUrl, streamType) {
    activeContext = context;
    activeStreamUrl = streamUrl || '';
    activeStreamType = streamType || 'm3u8';
    const movieKey = context?.skipMovieId || context?.movie?.slug || 'default';
    movieSettings = loadSettingsForMovie(movieKey);
    updateToolbarButton();
    applyVideoVolume();
    if (movieSettings.dubEnabled || movieSettings.subVisible) {
      startSession(false);
    } else {
      stopSession();
    }
  }

  onReady(() => {
    const volSlider = document.getElementById('hs-ai-orig-vol');
    updateSliderVisual(volSlider);
    renderAllCustomSelects();

    volSlider?.addEventListener('input', (e) => {
      updateSliderVisual(e.target);
    });

    document.getElementById('hs-ai-dub-enabled')?.addEventListener('change', (e) => {
      if (e.target.checked) {
        const subToggle = document.getElementById('hs-ai-sub-visible');
        if (subToggle) subToggle.checked = true;
      }
    });

    document.getElementById('hs-ai-source-mode')?.addEventListener('change', () => {
      syncFileUploadVisibility();
    });

    document.getElementById('hs-ai-reset-server')?.addEventListener('click', () => {
      const serverInput = document.getElementById('hs-ai-server');
      if (serverInput) serverInput.value = normalizeServerUrl('');
      refreshVoicesDropdown();
    });

    document.getElementById('hs-ai-sub-file')?.addEventListener('change', async (e) => {
      const file = e.target.files?.[0];
      if (!file) return;
      const text = await file.text();
      inlineSubCues = parseSubtitleText(text);
      inlineSubName = file.name;
      document.getElementById('hs-ai-file-name').textContent = `Đã nạp: ${file.name} (${inlineSubCues.length} câu)`;
      const modeSelect = document.getElementById('hs-ai-source-mode');
      if (modeSelect) {
        modeSelect.value = 'file';
        renderCustomSelect(modeSelect);
      }
      syncFileUploadVisibility();
    });

    document.getElementById('hs-aidub-form')?.addEventListener('submit', (e) => {
      e.preventDefault();
      closeAllCustomSelects();
      movieSettings = readModalToSettings();
      const movieKey = activeContext?.skipMovieId || activeContext?.movie?.slug || 'default';
      saveSettingsForMovie(movieKey, movieSettings);
      updateToolbarButton();
      applyVideoVolume();
      document.getElementById('hs-aidub-modal')?.classList.remove('is-open');
      if (movieSettings.dubEnabled || movieSettings.subVisible) {
        startSession(false);
      } else {
        stopSession();
      }
    });

    document.getElementById('hs-ai-rescan-btn')?.addEventListener('click', () => {
      closeAllCustomSelects();
      movieSettings = readModalToSettings();
      movieSettings.dubEnabled = true;
      movieSettings.subVisible = true;
      const movieKey = activeContext?.skipMovieId || activeContext?.movie?.slug || 'default';
      saveSettingsForMovie(movieKey, movieSettings);
      updateToolbarButton();
      document.getElementById('hs-aidub-modal')?.classList.remove('is-open');
      startSession(true);
    });

    document.addEventListener('click', (e) => {
      const t = e.target instanceof Element ? e.target : e.target?.parentElement;
      if (t?.closest('#hs-open-aidub-modal')) {
        closeAllCustomSelects();
        populateModalFromSettings();
        document.getElementById('hs-aidub-modal')?.classList.add('is-open');
        return;
      }
      if (!t?.closest('.hs-cselect')) {
        closeAllCustomSelects();
      }
    });
  });

  window.HsAiDub = {
    onMediaChanged,
    stop: stopSession,
  };
})();
