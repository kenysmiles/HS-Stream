@php
    /** @var \App\DTO\MovieDetailDto $movie */
    /** @var ?\App\DTO\ServerGroupDto $activeServer */
    /** @var ?\App\DTO\EpisodeDto $activeEpisode */
    $moviePayload = json_encode($movie->toArray(), JSON_UNESCAPED_UNICODE);
    $watchJson = json_encode($watchContext, JSON_UNESCAPED_UNICODE | JSON_HEX_TAG | JSON_HEX_AMP);
@endphp
<section class="hs-watch-stage">
    <div class="hs-container">
        <div class="hs-watch-topbar">
            <a href="{{ $movie->detailUrl() }}" class="hs-watch-back" data-spa>
                ‹ Xem phim {{ $movie->title }}
                @if($activeEpisode !== null)
                    <span id="hs-watch-ep-label" style="color: var(--gold);">— {{ $activeEpisode->name }}</span>
                @else
                    <span id="hs-watch-ep-label" style="color: var(--gold);"></span>
                @endif
            </a>
            <span id="hs-player-mode-badge" style="font-size: 12px; color: var(--text-muted);">
                {{ $activeServer?->name ?? $movie->apiName }}
            </span>
        </div>

        <div class="hs-player-shell" id="hs-player-shell">
            <div class="hs-player-loading" id="hs-player-loading">Đang nạp luồng phát...</div>
            <div class="hs-ai-status-pill" id="hs-ai-status-pill"></div>
            <div class="hs-ai-subtitle-box" id="hs-ai-subtitle-box"></div>
            <video id="hs-video-player" controls playsinline preload="metadata" crossorigin="anonymous"></video>
            <iframe id="hs-iframe-player" allowfullscreen referrerpolicy="no-referrer" style="display: none;"></iframe>
            <button type="button" id="hs-skip-floating-btn" class="hs-skip-floating">Bỏ qua mở đầu ⏭</button>
        </div>

        <div class="hs-player-toolbar">
            <div class="hs-tb-group">
                <button type="button" class="hs-tb-btn" data-bookmark-toggle="favorite" data-movie-json="{{ $moviePayload }}">
                    ♥ Yêu thích
                </button>
                <button type="button" class="hs-tb-btn" data-bookmark-toggle="watching" data-movie-json="{{ $moviePayload }}">
                    + Thêm vào
                </button>
                <button type="button" id="hs-toggle-autoskip" class="hs-tb-btn is-on">
                    Bỏ qua giới thiệu <span class="hs-badge-state" id="hs-autoskip-state">ON</span>
                </button>
                <button type="button" id="hs-skip-ad-btn" class="hs-tb-btn" title="Tua nhanh bỏ qua đoạn quảng cáo">
                    ⏩ Bỏ qua QC <span class="hs-badge-state" id="hs-skip-ad-sec-label">+30s</span>
                </button>
                <button type="button" id="hs-open-skip-modal" class="hs-tb-btn">
                    ⚙ Cài Bỏ Qua
                </button>
                <button type="button" id="hs-open-aidub-modal" class="hs-tb-btn">
                    🎙 Thuyết minh AI <span class="hs-badge-state" id="hs-aidub-state">OFF</span>
                </button>
                <button type="button" id="hs-toggle-theater" class="hs-tb-btn">
                    Rạp phim <span class="hs-badge-state" id="hs-theater-state">OFF</span>
                </button>
                <button type="button" id="hs-toggle-autonext" class="hs-tb-btn is-on">
                    Chuyển tập <span class="hs-badge-state" id="hs-autonext-state">ON</span>
                </button>
            </div>
            <div class="hs-tb-group">
                <button type="button" id="hs-next-episode-btn" class="hs-tb-btn">Tập tiếp ⏭</button>
                <button type="button" class="hs-tb-btn" data-share-url="{{ url($movie->watchUrl($activeEpisode?->slug, $activeServerIndex)) }}">
                    ↗ Chia sẻ
                </button>
            </div>
        </div>
    </div>
</section>

<div class="hs-container">
    <section class="hs-section">
        <div class="hs-section-head">
            <h2 class="hs-section-title">Chọn Máy Chủ, Chất Lượng &amp; Ngôn Ngữ</h2>
        </div>

        @if($movie->servers === [])
            <p style="color: var(--text-muted);">Phim này hiện chưa có server phát.</p>
        @else
            <div class="hs-server-pills" id="hs-watch-servers">
                @foreach($movie->servers as $svIdx => $server)
                    <button
                        type="button"
                        class="hs-server-pill {{ $svIdx === $activeServerIndex ? 'is-active' : '' }}"
                        data-watch-server="{{ $svIdx }}"
                    >
                        <span>{{ $server->name }}</span>
                        @if($server->isDirectHls)
                            <span class="hs-tag-hls">HLS Sạch QC</span>
                        @else
                            <span class="hs-tag-embed">Embed</span>
                        @endif
                    </button>
                @endforeach
            </div>

            <div id="hs-quality-bar" class="hs-quality-bar" style="display: none;">
                <span class="hs-quality-label">Nguồn / Chất lượng:</span>
                <div id="hs-quality-list" style="display: flex; flex-wrap: wrap; gap: 6px;"></div>
            </div>

            @foreach($movie->servers as $svIdx => $server)
                <div class="hs-ep-grid" data-watch-ep-panel="{{ $svIdx }}" style="{{ $svIdx === $activeServerIndex ? '' : 'display:none;' }}">
                    @foreach($server->episodes as $ep)
                        @php
                            $isCurrent = $svIdx === $activeServerIndex && $activeEpisode !== null && $ep->slug === $activeEpisode->slug;
                        @endphp
                        <button
                            type="button"
                            class="hs-ep-btn {{ $isCurrent ? 'is-active' : '' }}"
                            data-watch-ep="{{ $ep->slug }}"
                            data-watch-sv="{{ $svIdx }}"
                        >
                            {{ $ep->name }}
                        </button>
                    @endforeach
                </div>
            @endforeach
        @endif
    </section>

    <section class="hs-section" style="display: grid; grid-template-columns: 120px minmax(0, 1fr); gap: 20px; background: var(--bg-surface); padding: 20px; border-radius: var(--radius-md); border: 1px solid var(--border-subtle);">
        <img src="{{ $movie->posterUrl !== '' ? $movie->posterUrl : $movie->backdropUrl }}" alt="{{ $movie->title }}" style="width: 120px; aspect-ratio: 2/3; object-fit: cover; border-radius: 10px;">
        <div>
            <h2 style="margin: 0 0 4px; font-size: 20px;">{{ $movie->title }}</h2>
            @if($movie->originalTitle !== '')
                <div style="color: var(--gold); font-size: 13px; margin-bottom: 10px;">{{ $movie->originalTitle }}</div>
            @endif
            <p style="margin: 0; color: var(--text-secondary); font-size: 13px;">{{ $movie->plot }}</p>
        </div>
    </section>

    @if(!empty($recommendations))
    <section class="hs-section">
        <div class="hs-section-head">
            <h2 class="hs-section-title">Có Thể Bạn Muốn Xem</h2>
        </div>
        <div class="hs-grid">
            @foreach(array_slice($recommendations, 0, 14) as $card)
                @include('partials.movie-card', ['card' => $card])
            @endforeach
        </div>
    </section>
    @endif
</div>

<script id="hs-watch-context" type="application/json">{!! $watchJson !!}</script>
