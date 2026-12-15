@php
    $categories = config('hsstream.categories', []);
    $countries = config('hsstream.countries', []);
@endphp
<header id="hs-header" class="hs-header">
    <div class="hs-header-inner">
        <a href="/phimhay" class="hs-brand" data-spa>
            <img src="{{ asset('assets/images/hs-logo.png') }}" alt="HS Stream" class="hs-brand-logo">
            <span class="hs-brand-text">
                <strong>HS Stream</strong>
                <span>PhimHay 4K</span>
            </span>
        </a>

        <div class="hs-search-wrap">
            <form action="/tim-kiem" method="GET" class="hs-search-form" id="hs-header-search-form">
                <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                    <circle cx="11" cy="11" r="8"></circle>
                    <path d="m21 21-4.3-4.3"></path>
                </svg>
                <input
                    id="hs-search-input"
                    type="search"
                    name="q"
                    value="{{ request('q', '') }}"
                    placeholder="Tìm kiếm phim, hoạt hình 3D..."
                    autocomplete="off"
                >
            </form>
            <div id="hs-search-dropdown" class="hs-search-dropdown"></div>
        </div>

        <nav class="hs-nav" aria-label="Điều hướng chính">
            <div class="hs-nav-item">
                <a href="/phimhay" data-spa>Phim Hay</a>
            </div>
            <div class="hs-nav-item">
                <a href="/danh-sach/phim-bo" data-spa>Phim Bộ</a>
            </div>
            <div class="hs-nav-item">
                <a href="/danh-sach/phim-le" data-spa>Phim Lẻ</a>
            </div>
            <div class="hs-nav-item">
                <a href="/danh-sach/yanhh3d" data-spa>Hoạt Hình 3D</a>
            </div>
            <div class="hs-nav-item">
                <button type="button">Nguồn phim ▾</button>
                <div class="hs-mega-menu">
                    <div class="hs-mega-box hs-mega-narrow">
                        <a href="/danh-sach/phim-moi" data-spa>Kho KKPHIM (HLS Sạch QC)</a>
                        <a href="/danh-sach/yanhh3d" data-spa>Kho YANHH3D (4K / 1080)</a>
                        <a href="/danh-sach/nguonc" data-spa>Kho Nguồn C (Gộp HLS)</a>
                        <a href="/danh-sach/thuyet-minh" data-spa>Phim Thuyết Minh</a>
                        <a href="/danh-sach/long-tieng" data-spa>Phim Lồng Tiếng</a>
                    </div>
                </div>
            </div>
            <div class="hs-nav-item">
                <button type="button">Thể loại ▾</button>
                <div class="hs-mega-menu">
                    <div class="hs-mega-box">
                        @foreach($categories as $cat)
                            <a href="/the-loai/{{ $cat['slug'] }}" data-spa>{{ $cat['name'] }}</a>
                        @endforeach
                    </div>
                </div>
            </div>
            <div class="hs-nav-item">
                <button type="button">Quốc gia ▾</button>
                <div class="hs-mega-menu">
                    <div class="hs-mega-box">
                        @foreach($countries as $country)
                            <a href="/quoc-gia/{{ $country['slug'] }}" data-spa>{{ $country['name'] }}</a>
                        @endforeach
                    </div>
                </div>
            </div>
            <div class="hs-nav-item">
                <a href="/loc-phim" data-spa>Lọc phim</a>
            </div>
            <div class="hs-nav-item">
                <a href="/tu-phim" data-spa>Tủ phim</a>
            </div>
        </nav>

        <div class="hs-header-actions">
            <button type="button" id="hs-member-btn" class="hs-member-btn">
                <span id="hs-member-label">Thành viên</span>
            </button>
            <button type="button" id="hs-mobile-toggle" class="hs-mobile-toggle" aria-label="Menu">☰</button>
        </div>
    </div>
</header>

<div id="hs-mobile-drawer" class="hs-mobile-drawer">
    <div class="hs-drawer-links">
        <a href="/phimhay" data-spa>Phim Hay (Trang chủ)</a>
        <a href="/danh-sach/phim-bo" data-spa>Phim Bộ</a>
        <a href="/danh-sach/phim-le" data-spa>Phim Lẻ</a>
        <a href="/danh-sach/yanhh3d" data-spa>Kho YANHH3D (Hoạt Hình 3D 4K)</a>
        <a href="/danh-sach/phim-moi" data-spa>Kho KKPHIM (Mới Cập Nhật)</a>
        <a href="/danh-sach/nguonc" data-spa>Kho Nguồn C (Gộp HLS)</a>
        <a href="/danh-sach/thuyet-minh" data-spa>Phim Thuyết Minh</a>
        <a href="/danh-sach/long-tieng" data-spa>Phim Lồng Tiếng</a>
        <a href="/loc-phim" data-spa>Lọc phim nâng cao</a>
        <a href="/tu-phim" data-spa>Tủ phim &amp; Lịch sử</a>
    </div>
</div>
