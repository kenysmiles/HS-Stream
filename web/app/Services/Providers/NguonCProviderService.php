<?php

declare(strict_types=1);

namespace App\Services\Providers;

use App\DTO\CatalogPageDto;
use App\DTO\EpisodeDto;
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

final class NguonCProviderService
{
    public const PER_PAGE = 28;

    private const UPSTREAM_PER_PAGE = 10;

    public function __construct(
        private readonly DomainResolverService $domains,
    ) {}

    public function getCatalog(string $type, int $page = 1, string $title = 'Nguồn C • Mới cập nhật'): CatalogPageDto
    {
        $page = max(1, $page);
        $ttl = (int) config('hsstream.cache_ttl.catalog', 300);

        $cached = Cache::remember("hs:nguonc:catalog:v2:{$type}:p{$page}", $ttl, function () use ($type, $page, $title): array {
            $basePath = match ($type) {
                'new', 'phim-moi', 'phim-moi-cap-nhat' => '/api/films/phim-moi-cap-nhat',
                'thuyet-minh', 'long-tieng', 'vietsub' => '/api/films/ngon-ngu/'.rawurlencode($type),
                default => '/api/films/danh-sach/'.rawurlencode($type),
            };

            return $this->fetchPaged28($basePath, $page, $title)->toArray();
        });

        return CatalogPageDto::fromArray(is_array($cached) ? $cached : []);
    }

    public function getByTaxonomy(string $kind, string $slug, int $page = 1, string $title = ''): CatalogPageDto
    {
        $page = max(1, $page);
        $ttl = (int) config('hsstream.cache_ttl.catalog', 300);

        $cached = Cache::remember("hs:nguonc:tax:v2:{$kind}:{$slug}:p{$page}", $ttl, function () use ($kind, $slug, $page, $title): array {
            $basePath = match ($kind) {
                'category' => '/api/films/the-loai/'.rawurlencode($slug),
                'country' => '/api/films/quoc-gia/'.rawurlencode($slug),
                'year' => '/api/films/nam-phat-hanh/'.rawurlencode($slug),
                default => '/api/films/phim-moi-cap-nhat',
            };

            $resolvedTitle = $title !== '' ? $title : 'Danh sách Nguồn C';

            return $this->fetchPaged28($basePath, $page, $resolvedTitle)->toArray();
        });

        return CatalogPageDto::fromArray(is_array($cached) ? $cached : []);
    }

    public function search(SearchFilterDto $filter): CatalogPageDto
    {
        $page = max(1, $filter->page);
        $ttl = (int) config('hsstream.cache_ttl.search', 180);
        $sig = md5(json_encode([
            $filter->query,
            $filter->category,
            $filter->country,
            $filter->year,
            $filter->language,
            $filter->sortField,
            $filter->sortType,
            $page,
            self::PER_PAGE,
        ]));

        $cached = Cache::remember("hs:nguonc:search:v2:{$sig}", $ttl, function () use ($filter, $page): array {
            $query = trim($filter->query);
            if ($query === '') {
                $basePath = match (true) {
                    $filter->category !== '' => '/api/films/the-loai/'.rawurlencode($filter->category),
                    $filter->country !== '' => '/api/films/quoc-gia/'.rawurlencode($filter->country),
                    $filter->year !== '' => '/api/films/nam-phat-hanh/'.rawurlencode($filter->year),
                    $filter->language !== '' => '/api/films/ngon-ngu/'.rawurlencode($filter->language),
                    default => '/api/films/phim-moi-cap-nhat',
                };

                return $this->fetchPaged28($basePath, $page, 'Lọc phim NGUỒN C')->toArray();
            }

            return $this->fetchPaged28('/api/films/search', $page, "NGUỒN C • {$query}", ['keyword' => $query])->toArray();
        });

        return CatalogPageDto::fromArray(is_array($cached) ? $cached : []);
    }

    public function getDetail(string $slug): ?MovieDetailDto
    {
        $cleanSlug = trim($slug);
        if ($cleanSlug === '') {
            return null;
        }
        $cacheKey = "hs:nguonc:detail:{$cleanSlug}";
        $cached = Cache::get($cacheKey);
        if (is_array($cached)) {
            return MovieDetailDto::fromArray($cached);
        }

        $root = $this->fetchJson('/api/film/'.rawurlencode($cleanSlug));
        if ($root === null || empty($root['movie']) || ! is_array($root['movie'])) {
            return null;
        }

        $detail = $this->parseDetail($root['movie'], $cleanSlug);
        $ttl = (int) config('hsstream.cache_ttl.detail', 900);
        Cache::put($cacheKey, $detail->toArray(), $ttl);

        return $detail;
    }

    public function findMatchingSlugByTitle(string $title, ?int $year = null): ?string
    {
        $cleanTitle = trim($title);
        if ($cleanTitle === '') {
            return null;
        }
        $root = $this->fetchJson('/api/films/search?keyword='.rawurlencode($cleanTitle).'&page=1', timeoutSec: 3);
        if ($root === null || ! is_array($root['items'] ?? null)) {
            return null;
        }

        $target = HsSyncKeyHelper::normalizeTitleForMatch($cleanTitle);
        if ($target === '') {
            return null;
        }

        $exact = [];
        foreach ($root['items'] as $item) {
            if (! is_array($item)) {
                continue;
            }
            $name = HsSyncKeyHelper::normalizeTitleForMatch((string) ($item['name'] ?? ''));
            $orig = HsSyncKeyHelper::normalizeTitleForMatch((string) ($item['original_name'] ?? ''));
            if ($name === $target || $orig === $target) {
                $exact[] = $item;
            }
        }

        if ($exact === []) {
            return null;
        }
        if ($year !== null && $year > 0) {
            foreach ($exact as $m) {
                if ((int) ($m['year'] ?? 0) === $year && ! empty($m['slug'])) {
                    return (string) $m['slug'];
                }
            }
        }

        return ! empty($exact[0]['slug']) ? (string) $exact[0]['slug'] : null;
    }

    /**
     * Fetches up to 3 upstream 10-item pages concurrently via Http::pool()
     * and slices an exact 28-item page for consistent pagination.
     *
     * @param  array<string, string|int>  $extraQuery
     */
    private function fetchPaged28(string $basePath, int $page, string $title, array $extraQuery = []): CatalogPageDto
    {
        $defaultOrigin = (string) config('hsstream.providers.nguonc.origin', 'https://phim.nguonc.com');
        $origin = $this->domains->candidateOrigins('nguonc', $defaultOrigin)[0] ?? $defaultOrigin;

        $startOffset = ($page - 1) * self::PER_PAGE;
        $startUpPage = intdiv($startOffset, self::UPSTREAM_PER_PAGE) + 1;
        $endUpPage = intdiv($startOffset + self::PER_PAGE - 1, self::UPSTREAM_PER_PAGE) + 1;
        $upPages = range($startUpPage, $endUpPage);

        $responses = Http::pool(function (Pool $pool) use ($origin, $basePath, $upPages, $extraQuery): void {
            foreach ($upPages as $p) {
                $query = http_build_query(array_merge($extraQuery, ['page' => $p]));
                $pool->as((string) $p)
                    ->connectTimeout(2)
                    ->timeout(5)
                    ->withHeaders([
                        'Accept' => 'application/json, text/plain, */*',
                        'User-Agent' => 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) HSStreamWeb/1.0',
                        'Referer' => $origin.'/',
                    ])
                    ->get("{$origin}{$basePath}?{$query}");
            }
        });

        $combinedItems = [];
        $seenSlugs = [];
        $totalItems = 0;
        $catName = '';
        foreach ($upPages as $p) {
            $resp = $responses[(string) $p] ?? null;
            if (! $resp instanceof Response || ! $resp->successful()) {
                continue;
            }
            $decoded = json_decode(ltrim(trim($resp->body()), "\xEF\xBB\xBF"), true);
            if (! is_array($decoded)) {
                continue;
            }
            $upstreamTotalPages = (int) ($decoded['paginate']['total_page'] ?? 0);
            if ($upstreamTotalPages > 0 && $p > $upstreamTotalPages) {
                continue;
            }
            if ($catName === '' && ! empty($decoded['cat']['name']) && is_string($decoded['cat']['name'])) {
                $catName = trim($decoded['cat']['name']);
            }
            if (! empty($decoded['paginate']['total_items'])) {
                $totalItems = (int) $decoded['paginate']['total_items'];
            }
            if (is_array($decoded['items'] ?? null)) {
                foreach ($decoded['items'] as $item) {
                    if (! is_array($item)) {
                        continue;
                    }
                    $itemSlug = (string) ($item['slug'] ?? '');
                    if ($itemSlug !== '') {
                        if (isset($seenSlugs[$itemSlug])) {
                            continue;
                        }
                        $seenSlugs[$itemSlug] = true;
                    }
                    $combinedItems[] = $item;
                }
            }
        }

        $localOffset = $startOffset - (($startUpPage - 1) * self::UPSTREAM_PER_PAGE);
        $sliced = array_slice($combinedItems, max(0, $localOffset), self::PER_PAGE);
        $totalPages = $totalItems > 0 ? max(1, (int) ceil($totalItems / self::PER_PAGE)) : ($page + (count($sliced) >= self::PER_PAGE ? 1 : 0));

        $syntheticRoot = [
            'items' => $sliced,
            'paginate' => [
                'current_page' => $page,
                'total_page' => $totalPages,
                'total_items' => $totalItems,
            ],
        ];

        $resolvedTitle = ($title === 'Danh sách Nguồn C' && $catName !== '') ? $catName : $title;

        return $this->mapCatalogResponse($syntheticRoot, $resolvedTitle, $page);
    }

    /**
     * @param  array<string, mixed>  $movie
     */
    private function parseDetail(array $movie, string $fallbackSlug): MovieDetailDto
    {
        $slug = (string) ($movie['slug'] ?? $fallbackSlug);
        $mediaId = (string) ($movie['id'] ?? $movie['_id'] ?? $slug);
        $title = (string) ($movie['name'] ?? 'Không rõ tên');
        $originalTitle = (string) ($movie['original_name'] ?? '');

        $tmdbType = (string) ($movie['tmdb']['type'] ?? '');
        $currentEp = (string) ($movie['current_episode'] ?? '');
        $totalEps = (int) ($movie['total_episodes'] ?? 0);
        $isMovie = $tmdbType === 'movie' || ($totalEps === 1 && strcasecmp(trim($currentEp), 'full') === 0);
        $isSeries = ! $isMovie;
        $tvType = $isSeries ? 'TvSeries' : 'Movie';

        $rawEpisodes = is_array($movie['episodes'] ?? null) ? $movie['episodes'] : [];
        $servers = [];
        foreach ($rawEpisodes as $serverIdx => $server) {
            if (! is_array($server)) {
                continue;
            }
            $serverName = trim((string) ($server['server_name'] ?? ('Nguồn C #'.($serverIdx + 1))));
            $dubStatus = HsSyncKeyHelper::normalizeDubStatus($serverName);
            $items = is_array($server['items'] ?? null) ? $server['items'] : [];
            $episodes = [];

            foreach ($items as $epIdx => $row) {
                if (! is_array($row)) {
                    continue;
                }
                $m3u8 = trim((string) ($row['m3u8'] ?? ''));
                $embed = trim((string) ($row['embed'] ?? ''));
                if ($m3u8 === '' && $embed === '') {
                    continue;
                }

                $epName = trim((string) ($row['name'] ?? ('Tập '.($epIdx + 1))));
                $epSlug = trim((string) ($row['slug'] ?? ('tap-'.($epIdx + 1))));
                $epNum = HsSyncKeyHelper::extractEpisodeNumber($epName, $epIdx + 1);

                $episodes[] = new EpisodeDto(
                    id: $epSlug,
                    slug: $epSlug,
                    name: $epName,
                    number: $epNum,
                    streamUrl: $m3u8 !== '' ? $m3u8 : null,
                    embedUrl: $embed !== '' ? $embed : null,
                    sourceUrl: null,
                    serverName: $serverName,
                    dubStatus: $dubStatus,
                );
            }

            if ($episodes === []) {
                continue;
            }

            $servers[] = new ServerGroupDto(
                id: 'nguonc-'.$serverIdx,
                name: 'NGUONC • '.$serverName,
                provider: 'nguonc',
                dubStatus: $dubStatus,
                audioLabel: HsSyncKeyHelper::audioLabel($dubStatus),
                isDirectHls: $episodes[0]->streamUrl !== null,
                episodes: $episodes,
            );
        }

        $countries = [];
        $categories = [];
        $year = null;
        if (is_array($movie['category'] ?? null)) {
            foreach ($movie['category'] as $group) {
                if (! is_array($group)) {
                    continue;
                }
                $groupName = mb_strtolower((string) ($group['group']['name'] ?? ''), 'UTF-8');
                $list = is_array($group['list'] ?? null) ? $group['list'] : [];
                foreach ($list as $entry) {
                    $val = trim((string) ($entry['name'] ?? ''));
                    if ($val === '') {
                        continue;
                    }
                    if (str_contains($groupName, 'quốc gia')) {
                        $countries[] = $val;
                    } elseif (str_contains($groupName, 'năm')) {
                        if (is_numeric($val)) {
                            $year = (int) $val;
                        }
                    } else {
                        $categories[] = $val;
                    }
                }
            }
        }

        $origin = (string) config('hsstream.providers.nguonc.origin', 'https://phim.nguonc.com');
        $poster = trim((string) ($movie['thumb_url'] ?? $movie['poster_url'] ?? ''));
        $backdrop = trim((string) ($movie['poster_url'] ?? $movie['thumb_url'] ?? ''));

        $directors = array_values(array_filter(array_map('trim', explode(',', (string) ($movie['director'] ?? '')))));
        $actors = array_values(array_filter(array_map('trim', explode(',', (string) ($movie['casts'] ?? '')))));

        return new MovieDetailDto(
            slug: $slug,
            mediaId: $mediaId,
            settingsId: $slug,
            provider: 'nguonc',
            providerId: HsSyncKeyHelper::providerId('nguonc'),
            apiName: 'NGUONC',
            mediaUrl: $origin.'/phim/'.rawurlencode($slug),
            title: $title,
            originalTitle: $originalTitle,
            posterUrl: $poster,
            backdropUrl: $backdrop !== '' ? $backdrop : $poster,
            plot: strip_tags((string) ($movie['description'] ?? '')),
            year: $year,
            duration: (string) ($movie['time'] ?? ''),
            quality: strtoupper((string) ($movie['quality'] ?? 'HD')),
            episodeCurrent: $currentEp,
            imdbRating: '',
            ageRating: '',
            countries: $countries,
            categories: $categories,
            directors: $directors,
            actors: $actors,
            tvType: $tvType,
            isSeries: $isSeries,
            servers: $servers,
        );
    }

    /**
     * @param  ?array<string, mixed>  $root
     */
    private function mapCatalogResponse(?array $root, string $title, int $page): CatalogPageDto
    {
        if ($root === null) {
            return new CatalogPageDto($title, [], $page, 1, false, 0);
        }

        $rawItems = is_array($root['items'] ?? null) ? $root['items'] : [];
        $cards = [];
        foreach ($rawItems as $movie) {
            if (! is_array($movie)) {
                continue;
            }
            $slug = trim((string) ($movie['slug'] ?? ''));
            if ($slug === '') {
                continue;
            }
            $name = trim((string) ($movie['name'] ?? 'Không rõ tên'));
            $orig = trim((string) ($movie['original_name'] ?? ''));
            $poster = trim((string) ($movie['thumb_url'] ?? $movie['poster_url'] ?? ''));
            $thumb = trim((string) ($movie['poster_url'] ?? $movie['thumb_url'] ?? ''));
            $totalEps = (int) ($movie['total_episodes'] ?? 0);
            $currentEp = trim((string) ($movie['current_episode'] ?? ''));
            $tvType = ($totalEps === 1 && strcasecmp($currentEp, 'full') === 0) ? 'Movie' : 'TvSeries';

            $langRaw = mb_strtolower((string) ($movie['language'] ?? ''), 'UTF-8');
            $langBadges = [];
            if ($langRaw === '' || str_contains($langRaw, 'vietsub')) {
                $langBadges[] = 'P.Đề';
            }
            if (str_contains($langRaw, 'thuyết minh')) {
                $langBadges[] = 'T.Minh';
            }
            if (str_contains($langRaw, 'lồng tiếng')) {
                $langBadges[] = 'L.Tiếng';
            }
            if ($langBadges === []) {
                $langBadges[] = 'P.Đề';
            }

            $cards[] = new MovieCardDto(
                slug: $slug,
                provider: 'nguonc',
                providerLabel: 'NGUONC',
                providerId: HsSyncKeyHelper::providerId('nguonc'),
                title: $name,
                originalTitle: $orig,
                posterUrl: $poster,
                thumbUrl: $thumb !== '' ? $thumb : $poster,
                year: ! empty($movie['year']) ? (int) $movie['year'] : null,
                quality: strtoupper(trim((string) ($movie['quality'] ?? 'FHD')) ?: 'FHD'),
                episodeBadge: $currentEp,
                langBadges: $langBadges,
                tvType: $tvType,
                categories: [],
            );
        }

        $paginate = is_array($root['paginate'] ?? null) ? $root['paginate'] : [];
        $currentPage = (int) ($paginate['current_page'] ?? $page);
        $totalPages = max(1, (int) ($paginate['total_page'] ?? 1));
        $totalItems = (int) ($paginate['total_items'] ?? count($cards));

        return new CatalogPageDto(
            title: $title,
            items: $cards,
            currentPage: $currentPage,
            totalPages: $totalPages,
            hasNext: $currentPage < $totalPages,
            totalItems: $totalItems,
        );
    }

    /**
     * @return ?array<string, mixed>
     */
    private function fetchJson(string $path, int $timeoutSec = 5): ?array
    {
        $defaultOrigin = (string) config('hsstream.providers.nguonc.origin', 'https://phim.nguonc.com');
        $origins = $this->domains->candidateOrigins('nguonc', $defaultOrigin);

        foreach ($origins as $origin) {
            try {
                $resp = Http::connectTimeout(2)
                    ->timeout($timeoutSec)
                    ->withHeaders([
                        'Accept' => 'application/json, text/plain, */*',
                        'User-Agent' => 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) HSStreamWeb/1.0',
                        'Referer' => $origin.'/',
                    ])
                    ->get($origin.$path);

                if (! $resp->successful()) {
                    continue;
                }
                $body = ltrim(trim($resp->body()), "\xEF\xBB\xBF");
                if (! str_starts_with($body, '{')) {
                    continue;
                }
                $decoded = json_decode($body, true);
                if (is_array($decoded)) {
                    return $decoded;
                }
            } catch (Throwable) {
                continue;
            }
        }

        return null;
    }
}
