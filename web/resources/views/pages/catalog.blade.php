@php
    /** @var \App\DTO\CatalogPageDto $catalog */
    /** @var ?array<string, \App\DTO\CatalogPageDto> $groupedResults */
    /** @var \App\DTO\SearchFilterDto $filter */
    $categories = config('hsstream.categories', []);
    $countries = config('hsstream.countries', []);
    $years = config('hsstream.years', []);
    $languages = config('hsstream.languages', []);
@endphp
<div class="hs-container hs-page-offset">
    <section class="hs-section">
        <div class="hs-section-head">
            <h1 class="hs-section-title">
                @if($filter->query !== '')
                    Kết quả tìm kiếm: "{{ $filter->query }}"
                @else
                    {{ $catalog->title }}
                @endif
            </h1>
            <a href="/loc-phim" class="hs-section-more" data-spa>Bộ lọc nâng cao</a>
        </div>

        @if($showFilterBar ?? false)
        <form action="{{ $basePath ?? '/loc-phim' }}" method="GET" class="hs-filter-panel" data-spa-form>
            <div>
                <label for="f-q">Từ khóa</label>
                <input id="f-q" type="text" name="q" value="{{ $filter->query }}" placeholder="Tên phim...">
            </div>
            <div>
                <label for="f-provider">Nguồn phim</label>
                <select id="f-provider" name="provider">
                    <option value="all" {{ $filter->provider === 'all' ? 'selected' : '' }}>Tất cả nguồn (Chia theo nguồn)</option>
                    <option value="kkphim" {{ $filter->provider === 'kkphim' ? 'selected' : '' }}>KKPHIM (HLS Sạch QC)</option>
                    <option value="yanhh3d" {{ $filter->provider === 'yanhh3d' ? 'selected' : '' }}>YANHH3D (Hoạt hình 3D)</option>
                    <option value="nguonc" {{ $filter->provider === 'nguonc' ? 'selected' : '' }}>NGUỒN C</option>
                </select>
            </div>
            <div>
                <label for="f-cat">Thể loại</label>
                <select id="f-cat" name="category">
                    <option value="">Tất cả thể loại</option>
                    @foreach($categories as $cat)
                        <option value="{{ $cat['slug'] }}" {{ $filter->category === $cat['slug'] ? 'selected' : '' }}>{{ $cat['name'] }}</option>
                    @endforeach
                </select>
            </div>
            <div>
                <label for="f-country">Quốc gia</label>
                <select id="f-country" name="country">
                    <option value="">Tất cả quốc gia</option>
                    @foreach($countries as $country)
                        <option value="{{ $country['slug'] }}" {{ $filter->country === $country['slug'] ? 'selected' : '' }}>{{ $country['name'] }}</option>
                    @endforeach
                </select>
            </div>
            <div>
                <label for="f-year">Năm</label>
                <select id="f-year" name="year">
                    <option value="">Tất cả năm</option>
                    @foreach($years as $y)
                        <option value="{{ $y }}" {{ $filter->year === (string) $y ? 'selected' : '' }}>{{ $y }}</option>
                    @endforeach
                </select>
            </div>
            <div>
                <label for="f-lang">Ngôn ngữ</label>
                <select id="f-lang" name="language">
                    @foreach($languages as $lang)
                        <option value="{{ $lang['slug'] }}" {{ $filter->language === $lang['slug'] ? 'selected' : '' }}>{{ $lang['name'] }}</option>
                    @endforeach
                </select>
            </div>
            <button type="submit" class="hs-filter-submit">Lọc phim</button>
        </form>
        @endif

        @if(!empty($groupedResults))
            @php
                $kkCount = count($groupedResults['kkphim']->items ?? []);
                $yanCount = count($groupedResults['yanhh3d']->items ?? []);
                $ncCount = count($groupedResults['nguonc']->items ?? []);
                $totalFound = $kkCount + $yanCount + $ncCount;
                $sourceMeta = [
                    'kkphim' => ['label' => 'Kho KKPHIM (HLS Sạch QC)', 'catalog' => $groupedResults['kkphim']],
                    'yanhh3d' => ['label' => 'Kho YANHH3D • Hoạt Hình 3D (4K / 1080)', 'catalog' => $groupedResults['yanhh3d']],
                    'nguonc' => ['label' => 'Kho NGUỒN C (Gộp HLS)', 'catalog' => $groupedResults['nguonc']],
                ];
            @endphp

            <div class="hs-tabs" style="margin-bottom: 24px;">
                <a href="/tim-kiem?{{ http_build_query(['q' => $filter->query, 'provider' => 'all']) }}" class="is-active" data-spa>
                    Tất cả nguồn ({{ $totalFound }})
                </a>
                <a href="/tim-kiem?{{ http_build_query(['q' => $filter->query, 'provider' => 'kkphim']) }}" data-spa>
                    KKPHIM ({{ $kkCount }})
                </a>
                <a href="/tim-kiem?{{ http_build_query(['q' => $filter->query, 'provider' => 'yanhh3d']) }}" data-spa>
                    YANHH3D ({{ $yanCount }})
                </a>
                <a href="/tim-kiem?{{ http_build_query(['q' => $filter->query, 'provider' => 'nguonc']) }}" data-spa>
                    NGUỒN C ({{ $ncCount }})
                </a>
            </div>

            @if($totalFound === 0)
                <div style="padding: 48px 20px; text-align: center; background: var(--bg-surface); border-radius: var(--radius-md); color: var(--text-muted);">
                    Không tìm thấy phim phù hợp ở cả 3 nguồn KKPHIM, YANHH3D và NGUỒN C.
                </div>
            @else
                @foreach($sourceMeta as $provKey => $meta)
                    @if(!empty($meta['catalog']->items))
                        <div class="hs-section" style="padding-top: 6px;">
                            <div class="hs-section-head">
                                <h2 class="hs-section-title">{{ $meta['label'] }}</h2>
                                <a href="/tim-kiem?{{ http_build_query(['q' => $filter->query, 'provider' => $provKey]) }}" class="hs-section-more" data-spa>
                                    Xem trang nguồn này ›
                                </a>
                            </div>
                            <div class="hs-grid">
                                @foreach($meta['catalog']->items as $card)
                                    @include('partials.movie-card', ['card' => $card])
                                @endforeach
                            </div>
                        </div>
                    @endif
                @endforeach
            @endif
        @elseif($catalog->items === [])
            <div style="padding: 48px 20px; text-align: center; background: var(--bg-surface); border-radius: var(--radius-md); color: var(--text-muted);">
                Chưa tìm thấy phim phù hợp. Anh thử đổi từ khóa hoặc nguồn phim khác nhé.
            </div>
        @else
            @if($filter->query !== '')
                <div class="hs-tabs" style="margin-bottom: 20px;">
                    <a href="/tim-kiem?{{ http_build_query(['q' => $filter->query, 'provider' => 'all']) }}" class="{{ $filter->provider === 'all' ? 'is-active' : '' }}" data-spa>Tất cả nguồn</a>
                    <a href="/tim-kiem?{{ http_build_query(['q' => $filter->query, 'provider' => 'kkphim']) }}" class="{{ $filter->provider === 'kkphim' ? 'is-active' : '' }}" data-spa>KKPHIM</a>
                    <a href="/tim-kiem?{{ http_build_query(['q' => $filter->query, 'provider' => 'yanhh3d']) }}" class="{{ $filter->provider === 'yanhh3d' ? 'is-active' : '' }}" data-spa>YANHH3D</a>
                    <a href="/tim-kiem?{{ http_build_query(['q' => $filter->query, 'provider' => 'nguonc']) }}" class="{{ $filter->provider === 'nguonc' ? 'is-active' : '' }}" data-spa>NGUỒN C</a>
                </div>
            @endif

            <div class="hs-grid">
                @foreach($catalog->items as $card)
                    @include('partials.movie-card', ['card' => $card])
                @endforeach
            </div>

            @php
                $queryBase = request()->except('page');
                $prevUrl = $basePath . '?' . http_build_query(array_merge($queryBase, ['page' => max(1, $catalog->currentPage - 1)]));
                $nextUrl = $basePath . '?' . http_build_query(array_merge($queryBase, ['page' => $catalog->currentPage + 1]));
            @endphp
            <div class="hs-pagination">
                @if($catalog->currentPage > 1)
                    <a href="{{ $prevUrl }}" data-spa>‹ Trang trước</a>
                @endif
                <span class="is-current">Trang {{ $catalog->currentPage }}</span>
                @if($catalog->hasNext)
                    <a href="{{ $nextUrl }}" data-spa>Trang sau ›</a>
                @endif
            </div>
        @endif
    </section>
</div>
