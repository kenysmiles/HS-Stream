<?php

declare(strict_types=1);

namespace App\Services\Providers;

use App\DTO\CatalogPageDto;
use App\DTO\MovieCardDto;
use App\DTO\MovieDetailDto;
use App\DTO\SearchFilterDto;
use App\DTO\ServerGroupDto;
use App\Support\HsSyncKeyHelper;
use Illuminate\Http\Client\Pool;
use Illuminate\Http\Client\Response;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\Http;
use Throwable;

final class MovieAggregatorService
{
    public function __construct(
        private readonly KKPhimProviderService $kkphim,
        private readonly NguonCProviderService $nguonc,
        private readonly YanHH3DProviderService $yanhh3d,
    ) {}

    /**
     * @return array<string, mixed>
     */
    public function getHomeData(): array
    {
        $ttl = (int) config('hsstream.cache_ttl.catalog', 300);

        $raw = Cache::remember('hs:home:dashboard:v3', $ttl, function (): array {
            $newCatalog = $this->safeCatalog(fn () => $this->kkphim->getCatalog('new', 1, 'Phim mới cập nhật'));
            $phimBo = $this->safeCatalog(fn () => $this->kkphim->getCatalog('phim-bo', 1, 'Phim Bộ Mới Nhất'));
            $phimLe = $this->safeCatalog(fn () => $this->kkphim->getCatalog('phim-le', 1, 'Phim Lẻ Chiếu Rạp'));
            $thuyetMinh = $this->safeCatalog(fn () => $this->kkphim->getCatalog('thuyet-minh', 1, 'Phim Thuyết Minh & Lồng Tiếng'));
            $yanhh3d = $this->safeCatalog(fn () => $this->yanhh3d->getCatalog(1));
            $nguonc = $this->safeCatalog(fn () => $this->nguonc->getCatalog('new', 1, 'Tuyển Tập Nguồn C'));

            $heroCards = array_slice($newCatalog->items, 0, 6);
            $topHeroSlugs = array_map(static fn (MovieCardDto $c): string => $c->slug, array_slice($heroCards, 0, 3));
            $kkOrigin = rtrim((string) config('hsstream.providers.kkphim.origin', 'https://phimapi.com'), '/');

            $heroDetailsBySlug = [];
            if ($topHeroSlugs !== []) {
                try {
                    $responses = Http::pool(function (Pool $pool) use ($kkOrigin, $topHeroSlugs): void {
                        foreach ($topHeroSlugs as $slug) {
                            $pool->as($slug)
                                ->connectTimeout(2)
                                ->timeout(3)
                                ->withHeaders(['Accept' => 'application/json'])
                                ->get("{$kkOrigin}/v1/api/phim/".rawurlencode($slug));
                        }
                    });
                    foreach ($topHeroSlugs as $slug) {
                        $resp = $responses[$slug] ?? null;
                        if ($resp instanceof Response && $resp->successful()) {
                            $json = $resp->json();
                            if (is_array($json)) {
                                $movie = $json['data']['item'] ?? ($json['movie'] ?? null);
                                if (is_array($movie)) {
                                    $heroDetailsBySlug[$slug] = $movie;
                                }
                            }
                        }
                    }
                } catch (Throwable) {
                    $heroDetailsBySlug = [];
                }
            }

            $heroSlides = [];
            foreach ($heroCards as $card) {
                $detailMovie = $heroDetailsBySlug[$card->slug] ?? null;
                $backdrop = $card->thumbUrl !== '' ? $card->thumbUrl : $card->posterUrl;
                $plot = 'Thưởng thức chất lượng FHD/4K siêu mượt, cắt sạch quảng cáo giữa phim và đồng bộ tiến độ cùng ứng dụng HS Stream.';
                $imdb = '8.2';
                $categories = ['Chính Kịch', 'Hành Động', 'Tâm Lý'];
                $duration = '';

                if (is_array($detailMovie)) {
                    $thumbRaw = trim((string) ($detailMovie['thumb_url'] ?? ''));
                    if ($thumbRaw !== '') {
                        $backdrop = str_starts_with(strtolower($thumbRaw), 'http')
                            ? $thumbRaw
                            : rtrim((string) config('hsstream.providers.kkphim.image_base', 'https://phimimg.com'), '/').'/'.ltrim($thumbRaw, '/');
                    }
                    $rawPlot = trim(strip_tags((string) ($detailMovie['content'] ?? $detailMovie['description'] ?? '')));
                    if ($rawPlot !== '') {
                        $plot = $rawPlot;
                    }
                    $vote = $detailMovie['tmdb']['vote_average'] ?? null;
                    if (is_numeric($vote) && (float) $vote > 0) {
                        $imdb = number_format((float) $vote, 1);
                    }
                    if (! empty($detailMovie['category']) && is_array($detailMovie['category'])) {
                        $cats = [];
                        foreach ($detailMovie['category'] as $cat) {
                            if (is_array($cat) && ! empty($cat['name'])) {
                                $cats[] = (string) $cat['name'];
                            }
                        }
                        if ($cats !== []) {
                            $categories = array_slice($cats, 0, 4);
                        }
                    }
                    $duration = (string) ($detailMovie['time'] ?? '');
                }

                $heroSlides[] = [
                    'card' => $card->toArray(),
                    'backdrop' => $backdrop,
                    'plot' => $plot,
                    'imdb' => $imdb,
                    'categories' => $categories,
                    'duration' => $duration,
                ];
            }

            $mapCards = static fn (array $cards): array => array_map(
                static fn (MovieCardDto $card): array => $card->toArray(),
                $cards
            );

            return [
                'heroSlides' => $heroSlides,
                'top10Series' => $mapCards(array_slice($phimBo->items, 0, 10)),
                'newlyUpdated' => $mapCards(array_slice($newCatalog->items, 0, 14)),
                'yanhh3dItems' => $mapCards(array_slice($yanhh3d->items, 0, 14)),
                'thuyetMinhItems' => $mapCards(array_slice($thuyetMinh->items, 0, 14)),
                'phimLeItems' => $mapCards(array_slice($phimLe->items, 0, 14)),
                'nguoncItems' => $mapCards(array_slice($nguonc->items, 0, 14)),
            ];
        });

        $hydrateCards = static fn (array $rows): array => array_map(
            static fn (array $row): MovieCardDto => MovieCardDto::fromArray($row),
            array_filter($rows, 'is_array')
        );

        $heroSlides = [];
        foreach ((array) ($raw['heroSlides'] ?? []) as $slide) {
            if (! is_array($slide) || ! is_array($slide['card'] ?? null)) {
                continue;
            }
            $slide['card'] = MovieCardDto::fromArray($slide['card']);
            $heroSlides[] = $slide;
        }

        return [
            'heroSlides' => $heroSlides,
            'top10Series' => $hydrateCards((array) ($raw['top10Series'] ?? [])),
            'newlyUpdated' => $hydrateCards((array) ($raw['newlyUpdated'] ?? [])),
            'yanhh3dItems' => $hydrateCards((array) ($raw['yanhh3dItems'] ?? [])),
            'thuyetMinhItems' => $hydrateCards((array) ($raw['thuyetMinhItems'] ?? [])),
            'phimLeItems' => $hydrateCards((array) ($raw['phimLeItems'] ?? [])),
            'nguoncItems' => $hydrateCards((array) ($raw['nguoncItems'] ?? [])),
        ];
    }

    public function getCatalog(string $type, int $page = 1): CatalogPageDto
    {
        return match ($type) {
            'yanhh3d', 'hoat-hinh-3d' => $this->yanhh3d->getCatalog($page),
            'nguonc' => $this->nguonc->getCatalog('new', $page, 'Nguồn C • Phim Mới Cập Nhật'),
            'phim-bo' => $this->kkphim->getCatalog('phim-bo', $page, 'Phim Bộ Mới Nhất'),
            'phim-le' => $this->kkphim->getCatalog('phim-le', $page, 'Phim Lẻ Tuyển Chọn'),
            'hoat-hinh' => $this->kkphim->getCatalog('hoat-hinh', $page, 'Phim Hoạt Hình'),
            'tv-shows' => $this->kkphim->getCatalog('tv-shows', $page, 'TV Shows'),
            'thuyet-minh' => $this->kkphim->getCatalog('thuyet-minh', $page, 'Phim Thuyết Minh'),
            'long-tieng' => $this->kkphim->getCatalog('long-tieng', $page, 'Phim Lồng Tiếng'),
            default => $this->kkphim->getCatalog('new', $page, 'Phim Mới Cập Nhật'),
        };
    }

    public function getByTaxonomy(string $kind, string $slug, int $page = 1, string $label = ''): CatalogPageDto
    {
        $catalog = $this->kkphim->getByTaxonomy($kind, $slug, $page, $label);
        if ($catalog->items !== []) {
            return $catalog;
        }

        return $this->nguonc->getByTaxonomy($kind, $slug, $page, $label);
    }

    public function search(SearchFilterDto $filter): CatalogPageDto
    {
        if ($filter->provider === 'yanhh3d') {
            return $this->yanhh3d->search($filter->query, $filter->page);
        }
        if ($filter->provider === 'nguonc') {
            return $this->nguonc->search($filter);
        }

        return $this->kkphim->search($filter);
    }

    /**
     * Searches all 3 providers for grouped display on `/tim-kiem`.
     *
     * @return array<string, CatalogPageDto>
     */
    public function searchGrouped(SearchFilterDto $filter): array
    {
        return [
            'kkphim' => $this->safeCatalog(fn () => $this->kkphim->search($filter)),
            'yanhh3d' => $this->safeCatalog(fn () => $this->yanhh3d->search($filter->query, $filter->page)),
            'nguonc' => $this->safeCatalog(fn () => $this->nguonc->search($filter)),
        ];
    }

    /**
     * @return array{
     *   groups: array<int, array{provider: string, label: string, searchUrl: string, items: array<int, array<string, mixed>>}>,
     *   items: array<int, MovieCardDto>
     * }
     */
    public function quickSuggestGrouped(string $query): array
    {
        $trimmed = trim($query);
        if (mb_strlen($trimmed, 'UTF-8') < 2) {
            return ['groups' => [], 'items' => []];
        }

        $filter = new SearchFilterDto(query: $trimmed, provider: 'all', page: 1);
        $kk = $this->safeCatalog(fn () => $this->kkphim->search($filter));
        $yan = $this->safeCatalog(fn () => $this->yanhh3d->search($trimmed, 1));
        $nc = $this->safeCatalog(fn () => $this->nguonc->search($filter));

        $kkItems = array_slice($kk->items, 0, 4);
        $yanItems = array_slice($yan->items, 0, 4);
        $ncItems = array_slice($nc->items, 0, 4);

        $groups = [];
        if ($kkItems !== []) {
            $groups[] = [
                'provider' => 'kkphim',
                'label' => 'Kho KKPHIM',
                'searchUrl' => '/tim-kiem?'.http_build_query(['q' => $trimmed, 'provider' => 'kkphim']),
                'items' => array_map(static fn (MovieCardDto $c): array => $c->toArray(), $kkItems),
            ];
        }
        if ($yanItems !== []) {
            $groups[] = [
                'provider' => 'yanhh3d',
                'label' => 'Kho YANHH3D • Hoạt Hình 3D',
                'searchUrl' => '/tim-kiem?'.http_build_query(['q' => $trimmed, 'provider' => 'yanhh3d']),
                'items' => array_map(static fn (MovieCardDto $c): array => $c->toArray(), $yanItems),
            ];
        }
        if ($ncItems !== []) {
            $groups[] = [
                'provider' => 'nguonc',
                'label' => 'Kho NGUỒN C',
                'searchUrl' => '/tim-kiem?'.http_build_query(['q' => $trimmed, 'provider' => 'nguonc']),
                'items' => array_map(static fn (MovieCardDto $c): array => $c->toArray(), $ncItems),
            ];
        }

        return [
            'groups' => $groups,
            'items' => array_slice(array_merge($kkItems, $yanItems, $ncItems), 0, 10),
        ];
    }

    /**
     * Loads detail and performs KKPHIM <-> NGUONC cross-provider server merging,
     * caching the merged DTO array for fast Detail <-> Watch navigation.
     */
    public function getDetailWithMergedServers(string $provider, string $slug): ?MovieDetailDto
    {
        $normProvider = HsSyncKeyHelper::providerSlug($provider);
        $cacheKey = "hs:merged_detail:v2:{$normProvider}:{$slug}";
        $cached = Cache::get($cacheKey);
        if (is_array($cached)) {
            return MovieDetailDto::fromArray($cached);
        }

        if ($normProvider === 'yanhh3d') {
            $detail = $this->yanhh3d->getDetail($slug);
            if ($detail !== null) {
                Cache::put($cacheKey, $detail->toArray(), 1200);
            }

            return $detail;
        }

        $primary = $normProvider === 'nguonc'
            ? $this->nguonc->getDetail($slug)
            : $this->kkphim->getDetail($slug);

        if ($primary === null) {
            return null;
        }

        $siblingDetail = $this->resolveSiblingDetail($normProvider, $primary);
        if ($siblingDetail !== null && $siblingDetail->servers !== []) {
            $mergedServers = array_merge($primary->servers, $siblingDetail->servers);
            usort($mergedServers, static function (ServerGroupDto $a, ServerGroupDto $b): int {
                if ($a->isDirectHls !== $b->isDirectHls) {
                    return $a->isDirectHls ? -1 : 1;
                }

                return 0;
            });

            $primary = new MovieDetailDto(
                slug: $primary->slug,
                mediaId: $primary->mediaId,
                settingsId: $primary->settingsId,
                provider: $primary->provider,
                providerId: $primary->providerId,
                apiName: $primary->apiName,
                mediaUrl: $primary->mediaUrl,
                title: $primary->title,
                originalTitle: $primary->originalTitle,
                posterUrl: $primary->posterUrl,
                backdropUrl: $primary->backdropUrl,
                plot: $primary->plot,
                year: $primary->year,
                duration: $primary->duration,
                quality: $primary->quality,
                episodeCurrent: $primary->episodeCurrent,
                imdbRating: $primary->imdbRating,
                ageRating: $primary->ageRating,
                countries: $primary->countries,
                categories: $primary->categories,
                directors: $primary->directors,
                actors: $primary->actors,
                tvType: $primary->tvType,
                isSeries: $primary->isSeries,
                servers: array_values($mergedServers),
            );
        }

        Cache::put($cacheKey, $primary->toArray(), 1200);

        return $primary;
    }

    /**
     * @return array<int, MovieCardDto>
     */
    public function getRecommendations(MovieDetailDto $detail): array
    {
        $cachedHome = Cache::get('hs:home:dashboard:v3');
        if (is_array($cachedHome)) {
            $bucketKey = match (true) {
                $detail->provider === 'yanhh3d' => 'yanhh3dItems',
                $detail->isSeries => 'top10Series',
                default => 'phimLeItems',
            };
            $rawRows = (array) ($cachedHome[$bucketKey] ?? []);
            if ($rawRows !== []) {
                $cards = [];
                foreach ($rawRows as $row) {
                    if (is_array($row) && ($row['slug'] ?? '') !== $detail->slug) {
                        $cards[] = MovieCardDto::fromArray($row);
                    }
                }
                if ($cards !== []) {
                    return array_slice($cards, 0, 14);
                }
            }
        }

        $catalog = $detail->provider === 'yanhh3d'
            ? $this->safeCatalog(fn () => $this->yanhh3d->getCatalog(1))
            : $this->safeCatalog(fn () => $this->kkphim->getCatalog($detail->isSeries ? 'phim-bo' : 'phim-le', 1));

        return array_values(array_filter(
            array_slice($catalog->items, 0, 14),
            static fn (MovieCardDto $item): bool => $item->slug !== $detail->slug
        ));
    }

    private function resolveSiblingDetail(string $primaryProvider, MovieDetailDto $primary): ?MovieDetailDto
    {
        try {
            $sibling = $primaryProvider === 'nguonc' ? $this->kkphim : $this->nguonc;
            $candidate = $sibling->getDetail($primary->slug);
            if ($candidate !== null && ($primary->title === '' || HsSyncKeyHelper::titlesMatch($primary->title, $candidate->title))) {
                return $candidate;
            }

            // Only perform title search fallback when originating from NguonC to avoid extra latency on KKPHIM
            if ($primaryProvider === 'nguonc') {
                $matchedSlug = $sibling->findMatchingSlugByTitle($primary->title, $primary->year);
                if ($matchedSlug !== null && $matchedSlug !== '') {
                    return $sibling->getDetail($matchedSlug);
                }
            }
        } catch (Throwable) {
            return null;
        }

        return null;
    }

    private function safeCatalog(callable $fn): CatalogPageDto
    {
        try {
            return $fn();
        } catch (Throwable) {
            return new CatalogPageDto('Danh sách phim', [], 1, 1, false, 0);
        }
    }
}
