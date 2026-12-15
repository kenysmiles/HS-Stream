@php
    /** @var \App\DTO\MovieDetailDto $movie */
    /** @var array<int, \App\DTO\MovieCardDto> $recommendations */
    $moviePayload = json_encode($movie->toArray(), JSON_UNESCAPED_UNICODE);
@endphp
<section class="hs-detail-hero">
    <img src="{{ $movie->backdropUrl !== '' ? $movie->backdropUrl : $movie->posterUrl }}" alt="{{ $movie->title }}" class="hs-detail-backdrop">
    <div class="hs-container">
        <div class="hs-detail-layout">
            <aside class="hs-detail-side">
                <img src="{{ $movie->posterUrl !== '' ? $movie->posterUrl : $movie->backdropUrl }}" alt="{{ $movie->title }}" class="hs-detail-poster">
                <h1>{{ $movie->title }}</h1>
                @if($movie->originalTitle !== '')
                    <div class="hs-detail-orig">{{ $movie->originalTitle }}</div>
                @endif
                <div class="hs-meta-pills">
                    @if($movie->imdbRating !== '')
                        <span class="hs-pill is-imdb">IMDb {{ $movie->imdbRating }}</span>
                    @endif
                    <span class="hs-pill is-quality">{{ $movie->quality }}</span>
                    @if($movie->year !== null)
                        <span class="hs-pill">{{ $movie->year }}</span>
                    @endif
                    @if($movie->episodeCurrent !== '')
                        <span class="hs-pill">{{ $movie->episodeCurrent }}</span>
                    @endif
                </div>
                <div class="hs-genre-pills" style="margin-top: 10px;">
                    @foreach($movie->categories as $cat)
                        <span>{{ $cat }}</span>
                    @endforeach
                </div>
                <div class="hs-detail-specs">
                    @if($movie->duration !== '')
                        <div><strong>Thời lượng:</strong> {{ $movie->duration }}</div>
                    @endif
                    @if($movie->countries !== [])
                        <div><strong>Quốc gia:</strong> {{ implode(', ', $movie->countries) }}</div>
                    @endif
                    @if($movie->directors !== [])
                        <div><strong>Đạo diễn:</strong> {{ implode(', ', $movie->directors) }}</div>
                    @endif
                    <div><strong>Nguồn gốc:</strong> {{ $movie->apiName }}</div>
                </div>
            </aside>

            <div class="hs-detail-main" data-tab-container>
                <div class="hs-detail-actions">
                    <a href="{{ $movie->watchUrl() }}" class="hs-watch-cta" data-spa>
                        <span>▶</span> Xem Ngay
                    </a>
                    <button type="button" class="hs-pill-btn" data-bookmark-toggle="favorite" data-movie-json="{{ $moviePayload }}">
                        ♥ Yêu thích
                    </button>
                    <button type="button" class="hs-pill-btn" data-bookmark-toggle="watching" data-movie-json="{{ $moviePayload }}">
                        + Thêm vào tủ
                    </button>
                    <button type="button" class="hs-pill-btn" data-share-url="{{ url($movie->detailUrl()) }}">
                        ↗ Chia sẻ
                    </button>
                </div>

                @if($movie->plot !== '')
                    <p style="margin: 0 0 22px; color: var(--text-secondary); line-height: 1.7;">{{ $movie->plot }}</p>
                @endif

                <div class="hs-tabs" data-tab-group>
                    <button type="button" class="is-active" data-tab-target="tab-episodes">Tập phim</button>
                    <button type="button" data-tab-target="tab-cast">Diễn viên</button>
                    <button type="button" data-tab-target="tab-related">Đề xuất</button>
                </div>

                <div id="tab-episodes" class="hs-tab-pane is-active">
                    @if($movie->servers === [])
                        <p style="color: var(--text-muted);">Hiện chưa có tập phim khả dụng cho phim này.</p>
                    @else
                        <div class="hs-server-pills" id="hs-detail-servers">
                            @foreach($movie->servers as $svIdx => $server)
                                <button
                                    type="button"
                                    class="hs-server-pill {{ $svIdx === 0 ? 'is-active' : '' }}"
                                    data-detail-server="{{ $svIdx }}"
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

                        @foreach($movie->servers as $svIdx => $server)
                            <div class="hs-ep-grid" data-detail-ep-panel="{{ $svIdx }}" style="{{ $svIdx === 0 ? '' : 'display:none;' }}">
                                @foreach($server->episodes as $ep)
                                    <a href="{{ $movie->watchUrl($ep->slug, $svIdx) }}" class="hs-ep-btn" data-spa>
                                        {{ $ep->name }}
                                    </a>
                                @endforeach
                            </div>
                        @endforeach
                    @endif
                </div>

                <div id="tab-cast" class="hs-tab-pane">
                    @if($movie->actors === [])
                        <p style="color: var(--text-muted);">Chưa có thông tin diễn viên cho phim này.</p>
                    @else
                        <div class="hs-genre-pills">
                            @foreach($movie->actors as $actor)
                                <span>{{ $actor }}</span>
                            @endforeach
                        </div>
                    @endif
                </div>

                <div id="tab-related" class="hs-tab-pane">
                    <div class="hs-grid">
                        @foreach(array_slice($recommendations, 0, 14) as $card)
                            @include('partials.movie-card', ['card' => $card])
                        @endforeach
                    </div>
                </div>
            </div>
        </div>
    </div>
</section>
