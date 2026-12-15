{{-- Hero Spotlight --}}
@if(!empty($heroSlides))
<section class="hs-hero" id="hs-hero">
    @foreach($heroSlides as $idx => $slide)
        @php /** @var \App\DTO\MovieCardDto $card */ $card = $slide['card']; @endphp
        <div class="hs-hero-slide {{ $idx === 0 ? 'is-active' : '' }}" data-hero-slide="{{ $idx }}">
            <img src="{{ $slide['backdrop'] }}" alt="{{ $card->title }}" class="hs-hero-bg">
            <div class="hs-hero-content-wrap">
                <div class="hs-hero-info">
                    <h1 class="hs-hero-title">{{ $card->title }}</h1>
                    @if($card->originalTitle !== '')
                        <p class="hs-hero-orig">{{ $card->originalTitle }}</p>
                    @endif
                    <div class="hs-meta-pills">
                        <span class="hs-pill is-imdb">IMDb {{ $slide['imdb'] }}</span>
                        <span class="hs-pill is-quality">{{ $card->quality }}</span>
                        @if($card->year !== null)
                            <span class="hs-pill">{{ $card->year }}</span>
                        @endif
                        @if($card->episodeBadge !== '')
                            <span class="hs-pill">{{ $card->episodeBadge }}</span>
                        @endif
                        @if(!empty($slide['duration']))
                            <span class="hs-pill">{{ $slide['duration'] }}</span>
                        @endif
                    </div>
                    <div class="hs-genre-pills">
                        @foreach($slide['categories'] as $cat)
                            <span>{{ $cat }}</span>
                        @endforeach
                    </div>
                    <p class="hs-hero-plot">{{ $slide['plot'] }}</p>
                    <div class="hs-hero-actions">
                        <a href="{{ $card->watchUrl() }}" class="hs-play-circle" aria-label="Xem ngay {{ $card->title }}" data-spa>
                            <svg viewBox="0 0 24 24" fill="currentColor"><path d="M8 5v14l11-7z"/></svg>
                        </a>
                        <div class="hs-action-capsule">
                            <button type="button" data-fav-card="{{ json_encode($card->toArray(), JSON_UNESCAPED_UNICODE) }}">
                                ♥ Yêu thích
                            </button>
                            <a href="{{ $card->detailUrl() }}" data-spa>ⓘ Chi tiết</a>
                        </div>
                    </div>
                </div>
            </div>
        </div>
    @endforeach

    <div class="hs-hero-thumbs">
        @foreach($heroSlides as $idx => $slide)
            @php $card = $slide['card']; @endphp
            <button type="button" class="hs-hero-thumb {{ $idx === 0 ? 'is-active' : '' }}" data-hero-trigger="{{ $idx }}" aria-label="{{ $card->title }}">
                <img src="{{ $card->thumbUrl !== '' ? $card->thumbUrl : $card->posterUrl }}" alt="{{ $card->title }}">
            </button>
        @endforeach
    </div>
</section>
@endif

<div class="hs-container">
    {{-- Topic Pills ("Bạn đang quan tâm gì?") --}}
    <section class="hs-section">
        <div class="hs-section-head">
            <h2 class="hs-section-title">Bạn đang quan tâm gì?</h2>
        </div>
        <div class="hs-topics-grid">
            <a href="/danh-sach/phim-bo" class="hs-topic-card topic-1" data-spa>
                <strong>Phim Bộ Hot</strong>
                <span>Xem chủ đề ›</span>
            </a>
            <a href="/danh-sach/yanhh3d" class="hs-topic-card topic-2" data-spa>
                <strong>Hoạt Hình 3D</strong>
                <span>YANHH3D 4K ›</span>
            </a>
            <a href="/danh-sach/thuyet-minh" class="hs-topic-card topic-3" data-spa>
                <strong>Thuyết Minh</strong>
                <span>Nghe giọng Việt ›</span>
            </a>
            <a href="/danh-sach/phim-le" class="hs-topic-card topic-4" data-spa>
                <strong>Chiếu Rạp</strong>
                <span>Phim lẻ hay ›</span>
            </a>
            <a href="/danh-sach/long-tieng" class="hs-topic-card topic-5" data-spa>
                <strong>Lồng Tiếng</strong>
                <span>Trọn bộ cực nét ›</span>
            </a>
            <a href="/the-loai/co-trang" class="hs-topic-card topic-6" data-spa>
                <strong>Cổ Trang</strong>
                <span>Tiên hiệp - Kiếm hiệp ›</span>
            </a>
        </div>
    </section>

    {{-- Synced Continue Watching Row (hydrated from LocalStorage + Supabase by auth-sync.js) --}}
    <section class="hs-section" id="hs-continue-section" style="display: none;">
        <div class="hs-section-head">
            <h2 class="hs-section-title">Xem Tiếp Của Bạn</h2>
            <a href="/tu-phim" class="hs-section-more" data-spa>Quản lý tủ phim ›</a>
        </div>
        <div class="hs-carousel-wrap">
            <div class="hs-row-scroll" id="hs-continue-row"></div>
        </div>
    </section>

    {{-- Top 10 Phim Bộ Hôm Nay --}}
    @if(!empty($top10Series))
    <section class="hs-section">
        <div class="hs-section-head">
            <h2 class="hs-section-title">Top 10 Phim Bộ Hôm Nay</h2>
            <a href="/danh-sach/phim-bo" class="hs-section-more" data-spa>Xem tất cả ›</a>
        </div>
        <div class="hs-top10-row">
            @foreach($top10Series as $idx => $card)
                <div class="hs-top10-item">
                    <span class="hs-rank-num">{{ $idx + 1 }}</span>
                    @include('partials.movie-card', ['card' => $card])
                </div>
            @endforeach
        </div>
    </section>
    @endif

    {{-- Phim Mới Cập Nhật --}}
    @if(!empty($newlyUpdated))
    <section class="hs-section">
        <div class="hs-section-head">
            <h2 class="hs-section-title">Phim Mới Cập Nhật</h2>
            <a href="/danh-sach/phim-moi" class="hs-section-more" data-spa>Xem tất cả ›</a>
        </div>
        <div class="hs-carousel-wrap">
            <button type="button" class="hs-scroll-btn prev" data-scroll-dir="-1">‹</button>
            <div class="hs-row-scroll">
                @foreach($newlyUpdated as $card)
                    @include('partials.movie-card', ['card' => $card])
                @endforeach
            </div>
            <button type="button" class="hs-scroll-btn next" data-scroll-dir="1">›</button>
        </div>
    </section>
    @endif

    {{-- Hoạt Hình 3D YANHH3D --}}
    @if(!empty($yanhh3dItems))
    <section class="hs-section">
        <div class="hs-section-head">
            <h2 class="hs-section-title">Hoạt Hình 3D Trung Quốc • YANHH3D</h2>
            <a href="/danh-sach/yanhh3d" class="hs-section-more" data-spa>Xem tất cả ›</a>
        </div>
        <div class="hs-carousel-wrap">
            <button type="button" class="hs-scroll-btn prev" data-scroll-dir="-1">‹</button>
            <div class="hs-row-scroll">
                @foreach($yanhh3dItems as $card)
                    @include('partials.movie-card', ['card' => $card])
                @endforeach
            </div>
            <button type="button" class="hs-scroll-btn next" data-scroll-dir="1">›</button>
        </div>
    </section>
    @endif

    {{-- Phim Thuyết Minh & Lồng Tiếng --}}
    @if(!empty($thuyetMinhItems))
    <section class="hs-section">
        <div class="hs-section-head">
            <h2 class="hs-section-title">Phim Thuyết Minh &amp; Lồng Tiếng</h2>
            <a href="/danh-sach/thuyet-minh" class="hs-section-more" data-spa>Xem tất cả ›</a>
        </div>
        <div class="hs-carousel-wrap">
            <button type="button" class="hs-scroll-btn prev" data-scroll-dir="-1">‹</button>
            <div class="hs-row-scroll">
                @foreach($thuyetMinhItems as $card)
                    @include('partials.movie-card', ['card' => $card])
                @endforeach
            </div>
            <button type="button" class="hs-scroll-btn next" data-scroll-dir="1">›</button>
        </div>
    </section>
    @endif

    {{-- Phim Lẻ Chiếu Rạp --}}
    @if(!empty($phimLeItems))
    <section class="hs-section">
        <div class="hs-section-head">
            <h2 class="hs-section-title">Phim Lẻ Chiếu Rạp Tuyển Chọn</h2>
            <a href="/danh-sach/phim-le" class="hs-section-more" data-spa>Xem tất cả ›</a>
        </div>
        <div class="hs-carousel-wrap">
            <button type="button" class="hs-scroll-btn prev" data-scroll-dir="-1">‹</button>
            <div class="hs-row-scroll">
                @foreach($phimLeItems as $card)
                    @include('partials.movie-card', ['card' => $card])
                @endforeach
            </div>
            <button type="button" class="hs-scroll-btn next" data-scroll-dir="1">›</button>
        </div>
    </section>
    @endif

    {{-- Tuyển Tập Nguồn C --}}
    @if(!empty($nguoncItems))
    <section class="hs-section">
        <div class="hs-section-head">
            <h2 class="hs-section-title">Tuyển Tập Nguồn C (Gộp HLS Thông Minh)</h2>
            <a href="/danh-sach/nguonc" class="hs-section-more" data-spa>Xem tất cả ›</a>
        </div>
        <div class="hs-carousel-wrap">
            <button type="button" class="hs-scroll-btn prev" data-scroll-dir="-1">‹</button>
            <div class="hs-row-scroll">
                @foreach($nguoncItems as $card)
                    @include('partials.movie-card', ['card' => $card])
                @endforeach
            </div>
            <button type="button" class="hs-scroll-btn next" data-scroll-dir="1">›</button>
        </div>
    </section>
    @endif
</div>
