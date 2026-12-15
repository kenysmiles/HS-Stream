@php
    $cssVer = file_exists(public_path('assets/css/rophim.css')) ? filemtime(public_path('assets/css/rophim.css')) : time();
    $spaVer = file_exists(public_path('assets/js/spa.js')) ? filemtime(public_path('assets/js/spa.js')) : time();
    $authVer = file_exists(public_path('assets/js/auth-sync.js')) ? filemtime(public_path('assets/js/auth-sync.js')) : time();
    $hoverVer = file_exists(public_path('assets/js/hover-card.js')) ? filemtime(public_path('assets/js/hover-card.js')) : time();
    $aiDubVer = file_exists(public_path('assets/js/ai-dub.js')) ? filemtime(public_path('assets/js/ai-dub.js')) : time();
    $playerVer = file_exists(public_path('assets/js/player.js')) ? filemtime(public_path('assets/js/player.js')) : time();
@endphp
<!DOCTYPE html>
<html lang="vi">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="csrf-token" content="{{ csrf_token() }}">
    <title>{{ $pageTitle ?? 'HS Stream - Xem Phim Online 4K' }}</title>
    <link rel="icon" type="image/png" href="{{ asset('assets/images/favicon.png') }}?v=2">
    <link rel="shortcut icon" href="{{ asset('favicon.ico') }}?v=2">
    <link rel="apple-touch-icon" href="{{ asset('assets/images/hs-logo.png') }}?v=2">
    <link rel="preconnect" href="https://fonts.googleapis.com">
    <link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
    <link href="https://fonts.googleapis.com/css2?family=Be+Vietnam+Pro:wght@400;500;600;700;800;900&display=swap" rel="stylesheet">
    <link rel="stylesheet" href="{{ asset('assets/css/rophim.css') }}?v={{ $cssVer }}">
</head>
<body data-page="{{ $pageKey ?? 'home' }}">
    <div id="hs-progress-bar" class="hs-progress-bar"></div>

    @include('partials.header')

    <main id="spa-root">
        @include($contentView, $contentData ?? [])
    </main>

    @include('partials.footer')

    {{-- Floating Hover Preview Popup (RoPhim style) --}}
    <div id="hs-hover-popup" class="hs-hover-popup" aria-hidden="true"></div>

    {{-- Toast Notification --}}
    <div id="hs-toast" class="hs-toast" role="status" aria-live="polite"></div>

    {{-- Account & TV Pairing Modal --}}
    <div id="hs-auth-modal" class="hs-modal-backdrop" role="dialog" aria-modal="true">
        <div class="hs-modal">
            <div class="hs-modal-head">
                <h3 id="hs-auth-modal-title">Tài khoản HS Stream</h3>
                <button type="button" data-close-modal="hs-auth-modal" aria-label="Đóng">&times;</button>
            </div>
            <div id="hs-auth-guest-view">
                <div class="hs-tabs" style="margin-bottom: 14px;">
                    <button type="button" class="is-active" data-auth-tab="login">Đăng nhập</button>
                    <button type="button" data-auth-tab="register">Đăng ký</button>
                </div>
                <form id="hs-auth-form">
                    <div class="hs-field">
                        <label for="hs-auth-email">Email</label>
                        <input id="hs-auth-email" type="email" autocomplete="email" required placeholder="email@example.com">
                    </div>
                    <div class="hs-field">
                        <label for="hs-auth-password">Mật khẩu</label>
                        <input id="hs-auth-password" type="password" autocomplete="current-password" required minlength="6" placeholder="Ít nhất 6 ký tự">
                    </div>
                    <div style="display: flex; justify-content: flex-end; margin: -4px 0 8px;">
                        <button type="button" id="hs-forgot-pass-btn" style="background: none; border: 0; color: var(--gold); font-size: 12px; font-weight: 600; cursor: pointer; padding: 2px 0;">
                            Quên mật khẩu?
                        </button>
                    </div>
                    <p id="hs-auth-error" style="color: #f87171; background: rgba(239,68,68,0.12); border: 1px solid rgba(239,68,68,0.35); border-radius: 8px; padding: 8px 10px; font-size: 12px; margin: 4px 0 10px; display: none; line-height: 1.45;"></p>
                    <button type="submit" id="hs-auth-submit" class="hs-btn-primary">Đăng nhập</button>
                </form>
                <button type="button" id="hs-google-login-btn" class="hs-btn-google">
                    <svg width="16" height="16" viewBox="0 0 24 24" aria-hidden="true">
                        <path fill="#EA4335" d="M12 10.2v3.9h5.5c-.24 1.25-.96 2.3-2.04 3.01l3.3 2.56c1.92-1.77 3.04-4.38 3.04-7.47 0-.72-.06-1.41-.19-2.08H12Z"/>
                        <path fill="#34A853" d="M12 22c2.75 0 5.06-.91 6.75-2.47l-3.3-2.56c-.91.61-2.08.98-3.45.98-2.65 0-4.9-1.79-5.7-4.2H2.89v2.64C4.57 19.72 8.01 22 12 22Z"/>
                        <path fill="#4A90E2" d="M6.3 13.75a5.9 5.9 0 0 1 0-3.5V7.61H2.89a9.99 9.99 0 0 0 0 8.78l3.41-2.64Z"/>
                        <path fill="#FBBC05" d="M12 6.05c1.5 0 2.84.52 3.9 1.53l2.92-2.92C17.05 2.99 14.74 2 12 2 8.01 2 4.57 4.28 2.89 7.61l3.41 2.64c.8-2.41 3.05-4.2 5.7-4.2Z"/>
                    </svg>
                    <span>Đăng nhập nhanh bằng Google</span>
                </button>
                <p style="margin: 12px 0 0; font-size: 12px; color: var(--text-muted); text-align: center;">
                    Dùng chung tài khoản Firebase/Supabase với app HS Stream trên Android &amp; TV.
                </p>
            </div>

            <div id="hs-auth-signed-view" style="display: none;">
                <p style="margin: 0 0 12px; font-size: 13px; color: var(--text-secondary);">
                    Đang đăng nhập: <strong id="hs-account-label" style="color: var(--gold);"></strong>
                </p>
                <div style="padding: 14px; border-radius: 10px; background: var(--bg-body); border: 1px solid var(--border-subtle); margin-bottom: 14px;">
                    <div style="font-weight: 700; font-size: 13px; margin-bottom: 8px;">Ghép nối TV / Android Box (Mã 6 số)</div>
                    <form id="hs-pairing-form" style="display: flex; gap: 8px;">
                        <input id="hs-pairing-code" type="text" maxlength="6" pattern="\d{6}" placeholder="Nhập mã 6 số" style="flex:1; height:38px; padding:0 12px; border-radius:8px; background:var(--bg-surface); border:1px solid var(--border-subtle); color:#fff;">
                        <button type="submit" class="hs-btn-primary" style="width: auto; padding: 0 16px; margin-top: 0; height: 38px;">Ghép</button>
                    </form>
                </div>
                <div id="hs-linked-devices-box" style="margin-bottom: 14px; font-size: 12px; color: var(--text-muted);"></div>
                <button type="button" id="hs-logout-btn" class="hs-btn-google" style="border-color: rgba(239,68,68,0.4); color: #fca5a5;">Đăng xuất</button>
            </div>
        </div>
    </div>

    {{-- Skip Intro & Ad Skip Modal --}}
    <div id="hs-skip-modal" class="hs-modal-backdrop" role="dialog" aria-modal="true">
        <div class="hs-modal">
            <div class="hs-modal-head">
                <h3>Cài đặt Bỏ qua Giới thiệu &amp; Quảng cáo</h3>
                <button type="button" data-close-modal="hs-skip-modal" aria-label="Đóng">&times;</button>
            </div>
            <form id="hs-skip-form">
                <div class="hs-field-row">
                    <div class="hs-field">
                        <label for="hs-skip-start">Giây bắt đầu Intro</label>
                        <input id="hs-skip-start" type="number" min="0" max="3600" value="0">
                    </div>
                    <div class="hs-field">
                        <label for="hs-skip-end">Giây kết thúc Intro</label>
                        <input id="hs-skip-end" type="number" min="0" max="3600" value="90">
                    </div>
                </div>
                <label class="hs-check-row">
                    <input id="hs-skip-auto-check" type="checkbox" checked>
                    <span>Tự động bỏ qua phần giới thiệu khi tới mốc</span>
                </label>
                <div class="hs-field" style="margin-top: 12px;">
                    <label for="hs-skip-ad-sec">Số giây tua khi bấm "Bỏ qua quảng cáo"</label>
                    <input id="hs-skip-ad-sec" type="number" min="0" max="600" value="30">
                    <div class="hs-preset-chips" id="hs-ad-presets">
                        <button type="button" data-ad-preset="15">15s</button>
                        <button type="button" data-ad-preset="30">30s</button>
                        <button type="button" data-ad-preset="45">45s</button>
                        <button type="button" data-ad-preset="60">60s</button>
                        <button type="button" data-ad-preset="85">85s</button>
                        <button type="button" data-ad-preset="90">90s</button>
                    </div>
                </div>
                <button type="submit" class="hs-btn-primary">Lưu &amp; Đồng bộ tài khoản</button>
            </form>
        </div>
    </div>

    {{-- Suri AI Dubbing & Translation Modal --}}
    <div id="hs-aidub-modal" class="hs-modal-backdrop" role="dialog" aria-modal="true" aria-labelledby="hs-aidub-title">
        <div class="hs-modal hs-modal-wide hs-aidub-dialog">
            <div class="hs-modal-head hs-aidub-head">
                <div class="hs-aidub-title-wrap">
                    <span class="hs-aidub-icon" aria-hidden="true">🎙️</span>
                    <div>
                        <h3 id="hs-aidub-title">Suri AI Dịch &amp; Lồng Tiếng</h3>
                        <p class="hs-aidub-sub">Thuyết minh AI thời gian thực • Đồng bộ từng câu thoại</p>
                    </div>
                </div>
                <div class="hs-aidub-head-right">
                    <span id="hs-ai-conn-badge" class="hs-ai-conn-badge">Đang kiểm tra...</span>
                    <button type="button" data-close-modal="hs-aidub-modal" class="hs-aidub-close" aria-label="Đóng">&times;</button>
                </div>
            </div>

            <form id="hs-aidub-form" class="hs-aidub-form">
                <div class="hs-ai-switch-grid">
                    <label class="hs-ai-switch-card" for="hs-ai-dub-enabled">
                        <div class="hs-ai-switch-text">
                            <strong>Bật Thuyết minh AI</strong>
                            <span>Đọc lồng tiếng tự động (Lưu riêng phim này)</span>
                        </div>
                        <span class="hs-switch-ui">
                            <input id="hs-ai-dub-enabled" type="checkbox">
                            <span class="hs-switch-track"></span>
                        </span>
                    </label>

                    <label class="hs-ai-switch-card" for="hs-ai-sub-visible">
                        <div class="hs-ai-switch-text">
                            <strong>Phụ đề Vietsub AI</strong>
                            <span>Hiển thị phụ đề tiếng Việt trên video</span>
                        </div>
                        <span class="hs-switch-ui">
                            <input id="hs-ai-sub-visible" type="checkbox">
                            <span class="hs-switch-track"></span>
                        </span>
                    </label>
                </div>

                <div class="hs-ai-chip-grid">
                    <label class="hs-ai-chip" for="hs-ai-ducking">
                        <input id="hs-ai-ducking" type="checkbox" checked>
                        <span>🔉 Hạ tiếng gốc</span>
                    </label>
                    <label class="hs-ai-chip" for="hs-ai-neon">
                        <input id="hs-ai-neon" type="checkbox" checked>
                        <span>✨ Chữ sáng Neon</span>
                    </label>
                    <label class="hs-ai-chip" for="hs-ai-mask">
                        <input id="hs-ai-mask" type="checkbox" checked>
                        <span>🎞️ Che sub cũ trên phim</span>
                    </label>
                </div>

                <div class="hs-ai-slider-card">
                    <div class="hs-ai-slider-head">
                        <label for="hs-ai-orig-vol">Âm lượng phim gốc khi AI đọc thoại</label>
                        <strong id="hs-ai-orig-vol-val" class="hs-ai-vol-badge">60%</strong>
                    </div>
                    <input id="hs-ai-orig-vol" class="hs-ai-range" type="range" min="0" max="100" step="5" value="60">
                </div>

                <div class="hs-field">
                    <label for="hs-ai-voice">Giọng đọc AI</label>
                    <select id="hs-ai-voice" data-hs-select="voice"></select>
                </div>

                <div class="hs-field-row">
                    <div class="hs-field">
                        <label for="hs-ai-emotion">Biểu cảm giọng đọc</label>
                        <select id="hs-ai-emotion" data-hs-select="standard">
                            <option value="off">Tắt (Mặc định - Đều giọng)</option>
                            <option value="mild">Nhẹ (Thuyết minh mượt)</option>
                            <option value="full">Đầy đủ (Biểu cảm rõ)</option>
                        </select>
                    </div>
                    <div class="hs-field">
                        <label for="hs-ai-delay">Tinh chỉnh đồng bộ (Khớp miệng)</label>
                        <select id="hs-ai-delay" data-hs-select="standard">
                            <option value="-2000">-2.0s (Đọc sớm 2 giây)</option>
                            <option value="-1000">-1.0s</option>
                            <option value="-500">-0.5s</option>
                            <option value="-250">-0.25s</option>
                            <option value="0" selected>+0.0s (Chuẩn gốc)</option>
                            <option value="250">+0.25s</option>
                            <option value="500">+0.5s</option>
                            <option value="1000">+1.0s</option>
                            <option value="2000">+2.0s (Đọc trễ 2 giây)</option>
                        </select>
                    </div>
                </div>

                <div class="hs-field">
                    <label for="hs-ai-source-mode">Nguồn quét dịch</label>
                    <select id="hs-ai-source-mode" data-hs-select="standard">
                        <option value="auto">Tự động (Ưu tiên OCR → Âm thanh)</option>
                        <option value="ocr">Quét chữ Vietsub trên màn hình (OCR)</option>
                        <option value="audio">AI nghe âm thanh video để dịch</option>
                        <option value="file">Nạp file phụ đề rời (.srt / .vtt / .ass)</option>
                    </select>
                </div>

                <div class="hs-field hs-ai-file-drop" id="hs-ai-file-wrap">
                    <label for="hs-ai-sub-file">Nạp file phụ đề từ máy (.srt / .vtt / .ass)</label>
                    <input id="hs-ai-sub-file" type="file" accept=".srt,.vtt,.ass,.ssa">
                    <small id="hs-ai-file-name"></small>
                </div>

                <div class="hs-field hs-ai-server-field">
                    <label for="hs-ai-server">Server Suri AI (Hugging Face Space)</label>
                    <div class="hs-ai-server-row">
                        <input id="hs-ai-server" type="url" value="{{ config('hsstream.aidub.default_server_url') }}">
                        <button type="button" id="hs-ai-reset-server" class="hs-btn-mini" title="Khôi phục server mặc định">Mặc định</button>
                    </div>
                </div>

                <div class="hs-modal-actions">
                    <button type="button" id="hs-ai-rescan-btn" class="hs-btn-google" style="margin-top: 0;">↻ Quét &amp; Dịch lại</button>
                    <button type="submit" class="hs-btn-primary" style="margin-top: 0;">Áp dụng ngay</button>
                </div>
            </form>
        </div>
    </div>

    <script>
        window.HS_CONFIG = {!! json_encode([
            'firebase' => config('hsstream.firebase'),
            'aidub' => config('hsstream.aidub'),
            'csrfToken' => csrf_token(),
        ], JSON_UNESCAPED_UNICODE | JSON_HEX_TAG | JSON_HEX_APOS | JSON_HEX_AMP | JSON_HEX_QUOT) !!};
    </script>
    <script src="https://cdn.jsdelivr.net/npm/hls.js@1.5.18/dist/hls.min.js" defer></script>
    <script src="https://www.gstatic.com/firebasejs/10.14.1/firebase-app-compat.js" defer></script>
    <script src="https://www.gstatic.com/firebasejs/10.14.1/firebase-auth-compat.js" defer></script>
    <script src="{{ asset('assets/js/spa.js') }}?v={{ $spaVer }}" defer></script>
    <script src="{{ asset('assets/js/auth-sync.js') }}?v={{ $authVer }}" defer></script>
    <script src="{{ asset('assets/js/hover-card.js') }}?v={{ $hoverVer }}" defer></script>
    <script src="{{ asset('assets/js/ai-dub.js') }}?v={{ $aiDubVer }}" defer></script>
    <script src="{{ asset('assets/js/player.js') }}?v={{ $playerVer }}" defer></script>
</body>
</html>
