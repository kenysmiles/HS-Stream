<?php

declare(strict_types=1);

namespace App\Services\Providers;

use App\DTO\CatalogPageDto;
use App\DTO\EpisodeDto;
use App\DTO\MovieCardDto;
use App\DTO\MovieDetailDto;
use App\DTO\SearchFilterDto;
use App\DTO\ServerGroupDto;
use App\Services\Stream\HlsUrlSigner;
use App\Support\HsSyncKeyHelper;
use Illuminate\Http\Client\Pool;
use Illuminate\Http\Client\Response;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\Http;
use Throwable;

final class KKPhimProviderService
{
    public const PER_PAGE = 28;

    private const UPSTREAM_NEW_PER_PAGE = 24;

    public function __construct(
        private readonly DomainResolverService $domains,
        private readonly HlsUrlSigner $signer,
    ) {}

    public function getCatalog(string $type, int $page = 1, string $title = 'Phim mới cập nhật'): CatalogPageDto
    {
        $page = max(1, $page);
        $ttl = (int) config('hsstream.cache_ttl.catalog', 300);
        $cacheKey = "hs:kkphim:catalog:v2:{$type}:p{$page}";

        $cached = Cache::remember($cacheKey, $ttl, function () use ($type, $page, $title): array {
            if (in_array($type, ['new', 'phim-moi', 'phim-moi-cap-nhat'], true)) {
                return $this->fetchPagedNewCatalog($page, $title)->toArray();
            }

            $limit = self::PER_PAGE;
            $paths = match ($type) {
                'thuyet-minh', 'long-tieng', 'vietsub' => [
                    "/v1/api/danh-sach?page={$page}&limit={$limit}&sort_lang=".rawurlencode($type),
                ],
                default => [
                    '/v1/api/danh-sach/'.rawurlencode($type)."?page={$page}&limit={$limit}",
                ],
            };

            $root = $this->fetchJsonWithFailover($paths);

            return $this->mapCatalogResponse($root, $title, $page)->toArray();
        });

        return CatalogPageDto::fromArray(is_array($cached) ? $cached : []);
    }

    public function getByTaxonomy(string $kind, string $slug, int $page = 1, string $title = ''): CatalogPageDto
    {
        $page = max(1, $page);
        $ttl = (int) config('hsstream.cache_ttl.catalog', 300);
        $cacheKey = "hs:kkphim:tax:v2:{$kind}:{$slug}:p{$page}";

        $cached = Cache::remember($cacheKey, $ttl, function () use ($kind, $slug, $page, $title): array {
            $limit = self::PER_PAGE;
            $path = match ($kind) {
                'category' => '/v1/api/the-loai/'.rawurlencode($slug)."?page={$page}&limit={$limit}",
                'country' => '/v1/api/quoc-gia/'.rawurlencode($slug)."?page={$page}&limit={$limit}",
                'year' => '/v1/api/nam/'.rawurlencode($slug)."?page={$page}&limit={$limit}",
                default => "/v1/api/danh-sach?page={$page}&limit={$limit}",
            };

            $root = $this->fetchJsonWithFailover([$path]);
            $resolvedTitle = $title !== '' ? $title : (string) ($root['data']['titlePage'] ?? 'Danh sách phim');

            return $this->mapCatalogResponse($root, $resolvedTitle, $page)->toArray();
        });

        return CatalogPageDto::fromArray(is_array($cached) ? $cached : []);
    }

    public function search(SearchFilterDto $filter): CatalogPageDto
    {
        $page = max(1, $filter->page);
        $ttl = (int) config('hsstream.cache_ttl.search', 180);
        $sig = md5(json_encode([
            $filter->query,
            $filter->type,
            $filter->category,
            $filter->country,
            $filter->year,
            $filter->language,
            $filter->sortField,
            $filter->sortType,
            $page,
            self::PER_PAGE,
        ]));

        $cached = Cache::remember("hs:kkphim:search:v2:{$sig}", $ttl, function () use ($filter, $page): array {
            $query = trim($filter->query);
            $limit = self::PER_PAGE;
            if ($query === '') {
                $basePath = match (true) {
                    $filter->category !== '' => '/v1/api/the-loai/'.rawurlencode($filter->category),
                    $filter->country !== '' => '/v1/api/quoc-gia/'.rawurlencode($filter->country),
                    $filter->year !== '' => '/v1/api/nam/'.rawurlencode($filter->year),
                    $filter->type !== '' && $filter->type !== 'phim-moi' => '/v1/api/danh-sach/'.rawurlencode($filter->type),
                    default => '/v1/api/danh-sach/phim-moi-cap-nhat',
                };
                $params = array_filter([
                    'page' => $page,
                    'limit' => $limit,
                    'sort_field' => $filter->sortField !== '' ? $filter->sortField : null,
                    'sort_type' => $filter->sortType !== '' ? $filter->sortType : null,
                    'category' => $filter->category !== '' ? $filter->category : null,
                    'country' => $filter->country !== '' ? $filter->country : null,
                    'year' => $filter->year !== '' ? $filter->year : null,
                    'sort_lang' => $filter->language !== '' ? $filter->language : null,
                ], static fn ($v): bool => $v !== null);

                $root = $this->fetchJsonWithFailover([$basePath.'?'.http_build_query($params)]);

                return $this->mapCatalogResponse($root, 'Lọc phim KKPHIM', $page)->toArray();
            }

            $params = array_filter([
                'keyword' => $query,
                'page' => $page,
                'limit' => $limit,
                'sort_field' => $filter->sortField !== '' ? $filter->sortField : 'modified.time',
                'sort_type' => $filter->sortType !== '' ? $filter->sortType : 'desc',
                'category' => $filter->category !== '' ? $filter->category : null,
                'country' => $filter->country !== '' ? $filter->country : null,
                'year' => $filter->year !== '' ? $filter->year : null,
                'sort_lang' => $filter->language !== '' ? $filter->language : null,
            ], static fn ($v): bool => $v !== null);

            $root = $this->fetchJsonWithFailover(['/v1/api/tim-kiem?'.http_build_query($params)]);

            return $this->mapCatalogResponse($root, "KKPHIM • {$query}", $page)->toArray();
        });

        return CatalogPageDto::fromArray(is_array($cached) ? $cached : []);
    }

    public function getDetail(string $slug): ?MovieDetailDto
    {
        $cleanSlug = trim($slug);
        if ($cleanSlug === '') {
            return null;
        }
        $cacheKey = "hs:kkphim:detail:{$cleanSlug}";
        $cached = Cache::get($cacheKey);
        if (is_array($cached)) {
            return MovieDetailDto::fromArray($cached);
        }

        $encoded = rawurlencode($cleanSlug);
        $root = $this->fetchJsonWithFailover([
            "/v1/api/phim/{$encoded}",
            "/phim/{$encoded}",
        ]);

        if ($root === null) {
            return null;
        }

        $detail = $this->parseDetail($root, $cleanSlug);
        if ($detail !== null) {
            $ttl = (int) config('hsstream.cache_ttl.detail', 900);
            Cache::put($cacheKey, $detail->toArray(), $ttl);
        }

        return $detail;
    }

    public function findMatchingSlugByTitle(string $title, ?int $year = null): ?string
    {
        $cleanTitle = trim($title);
        if ($cleanTitle === '') {
            return null;
        }
        $root = $this->fetchJsonWithFailover([
            '/v1/api/tim-kiem?'.http_build_query(['keyword' => $cleanTitle, 'page' => 1, 'limit' => 10]),
        ], timeoutSec: 3);
        if ($root === null) {
            return null;
        }

        $items = $this->extractItems($root);
        $target = HsSyncKeyHelper::normalizeTitleForMatch($cleanTitle);
        if ($target === '') {
            return null;
        }

        $exactMatches = [];
        foreach ($items as $item) {
            $name = HsSyncKeyHelper::normalizeTitleForMatch((string) ($item['name'] ?? ''));
            $orig = HsSyncKeyHelper::normalizeTitleForMatch((string) ($item['origin_name'] ?? $item['original_name'] ?? ''));
            if ($name === $target || $orig === $target) {
                $exactMatches[] = $item;
            }
        }

        if ($exactMatches === []) {
            return null;
        }

        if ($year !== null && $year > 0) {
            foreach ($exactMatches as $m) {
                if ((int) ($m['year'] ?? 0) === $year && ! empty($m['slug'])) {
                    return (string) $m['slug'];
                }
            }
        }

        return ! empty($exactMatches[0]['slug']) ? (string) $exactMatches[0]['slug'] : null;
    }

    private function fetchPagedNewCatalog(int $page, string $title): CatalogPageDto
    {
        $origin = $this->domains->candidateOrigins('kkphim', (string) config('hsstream.providers.kkphim.origin', 'https://phimapi.com'))[0]
            ?? 'https://phimapi.com';

        $startOffset = ($page - 1) * self::PER_PAGE;
        $startUpPage = intdiv($startOffset, self::UPSTREAM_NEW_PER_PAGE) + 1;
        $endUpPage = intdiv($startOffset + self::PER_PAGE - 1, self::UPSTREAM_NEW_PER_PAGE) + 1;
        $upPages = range($startUpPage, $endUpPage);

        $responses = Http::pool(function (Pool $pool) use ($origin, $upPages): void {
            foreach ($upPages as $p) {
                $pool->as((string) $p)
                    ->connectTimeout(2)
                    ->timeout(5)
                    ->withHeaders([
                        'Accept' => 'application/json, text/plain, */*',
                        'User-Agent' => 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) HSStreamWeb/1.0',
                        'Referer' => 'https://www.kkphim.com/',
                    ])
                    ->get("{$origin}/danh-sach/phim-moi-cap-nhat?page={$p}");
            }
        });

        $combinedItems = [];
        $totalItems = 0;
        foreach ($upPages as $p) {
            $resp = $responses[(string) $p] ?? null;
            if (! $resp instanceof Response || ! $resp->successful()) {
                continue;
            }
            $decoded = json_decode(ltrim(trim($resp->body()), "\xEF\xBB\xBF"), true);
            if (! is_array($decoded)) {
                continue;
            }
            foreach ($this->extractItems($decoded) as $item) {
                $combinedItems[] = $item;
            }
            if (! empty($decoded['pagination']['totalItems'])) {
                $totalItems = (int) $decoded['pagination']['totalItems'];
            }
        }

        if ($combinedItems === []) {
            $fallback = $this->fetchJsonWithFailover(["/v1/api/danh-sach?page={$page}&limit=".self::PER_PAGE]);

            return $this->mapCatalogResponse($fallback, $title, $page);
        }

        $localOffset = $startOffset - (($startUpPage - 1) * self::UPSTREAM_NEW_PER_PAGE);
        $sliced = array_slice($combinedItems, max(0, $localOffset), self::PER_PAGE);
        $syntheticRoot = [
            'items' => $sliced,
            'pagination' => [
                'currentPage' => $page,
                'totalItems' => $totalItems,
                'totalItemsPerPage' => self::PER_PAGE,
                'totalPages' => $totalItems > 0 ? (int) ceil($totalItems / self::PER_PAGE) : ($page + 1),
            ],
        ];

        return $this->mapCatalogResponse($syntheticRoot, $title, $page);
    }

    /**
     * @param  array<string, mixed>  $root
     */
    private function parseDetail(array $root, string $fallbackSlug): ?MovieDetailDto
    {
        $data = is_array($root['data'] ?? null) ? $root['data'] : $root;
        $movie = $data['item'] ?? ($root['movie'] ?? ($root['item'] ?? null));
        if (! is_array($movie)) {
            return null;
        }

        $slug = (string) ($movie['slug'] ?? $fallbackSlug);
        $mediaId = (string) ($movie['_id'] ?? $slug);
        $title = (string) ($movie['name'] ?? 'Không rõ tên');
        $originalTitle = (string) ($movie['origin_name'] ?? $movie['original_name'] ?? '');
        $typeRaw = (string) ($movie['type'] ?? '');
        $tmdbType = (string) ($movie['tmdb']['type'] ?? '');
        $isSeries = $typeRaw !== 'single' && $tmdbType !== 'movie';
        $tvType = $typeRaw === 'hoathinh' ? 'Anime' : ($isSeries ? 'TvSeries' : 'Movie');

        $rawEpisodes = $movie['episodes'] ?? ($data['episodes'] ?? ($root['episodes'] ?? []));
        if (! is_array($rawEpisodes)) {
            $rawEpisodes = [];
        }

        $referer = (string) config('hsstream.providers.kkphim.playback_referer', 'https://www.kkphim.com/');
        $servers = [];

        foreach ($rawEpisodes as $serverIdx => $server) {
            if (! is_array($server)) {
                continue;
            }
            $serverName = trim((string) ($server['server_name'] ?? ('Máy chủ '.($serverIdx + 1))));
            $dubStatus = HsSyncKeyHelper::normalizeDubStatus($serverName);
            $rawItems = $server['server_data'] ?? ($server['items'] ?? []);
            if (! is_array($rawItems)) {
                continue;
            }

            $episodes = [];
            foreach ($rawItems as $epIdx => $row) {
                if (! is_array($row)) {
                    continue;
                }
                $rawM3u8 = trim((string) ($row['link_m3u8'] ?? $row['m3u8'] ?? ''));
                $embedUrl = trim((string) ($row['link_embed'] ?? $row['embed'] ?? ''));
                if ($rawM3u8 === '' && $embedUrl === '') {
                    continue;
                }

                $epName = trim((string) ($row['name'] ?? ('Tập '.($epIdx + 1))));
                $epSlug = trim((string) ($row['slug'] ?? ('tap-'.($epIdx + 1))));
                $epNum = HsSyncKeyHelper::extractEpisodeNumber($epName, $epIdx + 1);
                $signedM3u8 = $rawM3u8 !== '' ? $this->signer->signUrl($rawM3u8, $referer, false) : null;

                $episodes[] = new EpisodeDto(
                    id: $epSlug,
                    slug: $epSlug,
                    name: $epName,
                    number: $epNum,
                    streamUrl: $signedM3u8,
                    embedUrl: $embedUrl !== '' ? $embedUrl : null,
                    sourceUrl: null,
                    serverName: $serverName,
                    dubStatus: $dubStatus,
                );
            }

            if ($episodes === []) {
                continue;
            }

            $servers[] = new ServerGroupDto(
                id: 'kkphim-'.$serverIdx,
                name: 'KKPHIM • '.$serverName,
                provider: 'kkphim',
                dubStatus: $dubStatus,
                audioLabel: HsSyncKeyHelper::audioLabel($dubStatus),
                isDirectHls: $episodes[0]->streamUrl !== null,
                episodes: $episodes,
            );
        }

        $origin = (string) config('hsstream.providers.kkphim.origin', 'https://phimapi.com');
        $poster = $this->normalizeImageUrl($movie['poster_url'] ?? null)
            ?? $this->normalizeImageUrl($movie['thumb_url'] ?? null)
            ?? '';
        $backdrop = $this->normalizeImageUrl($movie['thumb_url'] ?? null)
            ?? $poster;

        $tmdbVote = $movie['tmdb']['vote_average'] ?? null;
        $imdbRating = is_numeric($tmdbVote) && (float) $tmdbVote > 0
            ? number_format((float) $tmdbVote, 1)
            : '';

        return new MovieDetailDto(
            slug: $slug,
            mediaId: $mediaId,
            settingsId: $slug,
            provider: 'kkphim',
            providerId: HsSyncKeyHelper::providerId('kkphim'),
            apiName: 'KKPHIM',
            mediaUrl: $origin.'/phim/'.rawurlencode($slug),
            title: $title,
            originalTitle: $originalTitle,
            posterUrl: $poster,
            backdropUrl: $backdrop,
            plot: strip_tags((string) ($movie['content'] ?? $movie['description'] ?? '')),
            year: ! empty($movie['year']) ? (int) $movie['year'] : null,
            duration: (string) ($movie['time'] ?? ''),
            quality: strtoupper((string) ($movie['quality'] ?? 'FHD')),
            episodeCurrent: (string) ($movie['episode_current'] ?? ''),
            imdbRating: $imdbRating,
            ageRating: '',
            countries: $this->extractNameList($movie['country'] ?? []),
            categories: $this->extractNameList($movie['category'] ?? []),
            directors: $this->extractStringArray($movie['director'] ?? []),
            actors: $this->extractStringArray($movie['actor'] ?? []),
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

        $rawItems = $this->extractItems($root);
        $cards = [];
        foreach ($rawItems as $movie) {
            $slug = trim((string) ($movie['slug'] ?? ''));
            if ($slug === '') {
                continue;
            }
            $name = trim((string) ($movie['name'] ?? 'Không rõ tên'));
            $orig = trim((string) ($movie['origin_name'] ?? $movie['original_name'] ?? ''));
            $poster = $this->normalizeImageUrl($movie['poster_url'] ?? null)
                ?? $this->normalizeImageUrl($movie['thumb_url'] ?? null)
                ?? '';
            $thumb = $this->normalizeImageUrl($movie['thumb_url'] ?? null)
                ?? $poster;
            $type = (string) ($movie['type'] ?? '');
            $tmdbType = (string) ($movie['tmdb']['type'] ?? '');
            $tvType = ($type === 'single' || $tmdbType === 'movie') ? 'Movie' : ($type === 'hoathinh' ? 'Anime' : 'TvSeries');

            $langRaw = mb_strtolower((string) ($movie['lang'] ?? ''), 'UTF-8');
            $langBadges = [];
            if ($langRaw === '' || str_contains($langRaw, 'vietsub') || str_contains($langRaw, 'phụ đề')) {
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
                provider: 'kkphim',
                providerLabel: 'KKPHIM',
                providerId: HsSyncKeyHelper::providerId('kkphim'),
                title: $name,
                originalTitle: $orig,
                posterUrl: $poster,
                thumbUrl: $thumb,
                year: ! empty($movie['year']) ? (int) $movie['year'] : null,
                quality: strtoupper(trim((string) ($movie['quality'] ?? 'FHD')) ?: 'FHD'),
                episodeBadge: trim((string) ($movie['episode_current'] ?? '')),
                langBadges: $langBadges,
                tvType: $tvType,
                categories: $this->extractNameList($movie['category'] ?? []),
            );
        }

        $pagination = $root['data']['params']['pagination'] ?? ($root['pagination'] ?? []);
        $currentPage = (int) ($pagination['currentPage'] ?? $page);
        $totalPages = (int) ($pagination['totalPages'] ?? 0);
        $totalItems = (int) ($pagination['totalItems'] ?? 0);
        $perPage = max(1, (int) ($pagination['totalItemsPerPage'] ?? self::PER_PAGE));
        if ($totalPages <= 0 && $totalItems > 0) {
            $totalPages = (int) ceil($totalItems / $perPage);
        }
        $hasNext = $totalPages > 0 ? ($currentPage < $totalPages) : (count($cards) >= self::PER_PAGE);

        return new CatalogPageDto(
            title: $title,
            items: $cards,
            currentPage: $currentPage,
            totalPages: max(1, $totalPages),
            hasNext: $hasNext,
            totalItems: $totalItems > 0 ? $totalItems : count($cards),
        );
    }

    /**
     * @param  array<string, mixed>  $root
     * @return array<int, array<string, mixed>>
     */
    private function extractItems(array $root): array
    {
        $items = $root['data']['items'] ?? ($root['items'] ?? []);

        return is_array($items) ? array_values(array_filter($items, 'is_array')) : [];
    }

    /**
     * @param  array<int, string>  $paths
     * @return ?array<string, mixed>
     */
    private function fetchJsonWithFailover(array $paths, int $timeoutSec = 5): ?array
    {
        $defaultOrigin = (string) config('hsstream.providers.kkphim.origin', 'https://phimapi.com');
        $origins = $this->domains->candidateOrigins('kkphim', $defaultOrigin);

        foreach ($origins as $origin) {
            foreach ($paths as $path) {
                try {
                    $resp = Http::connectTimeout(2)
                        ->timeout($timeoutSec)
                        ->withHeaders([
                            'Accept' => 'application/json, text/plain, */*',
                            'User-Agent' => 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) HSStreamWeb/1.0',
                            'Referer' => 'https://www.kkphim.com/',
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
        }

        return null;
    }

    private function normalizeImageUrl(mixed $value): ?string
    {
        if (! is_string($value)) {
            return null;
        }
        $path = trim($value);
        if ($path === '') {
            return null;
        }
        if (str_starts_with(strtolower($path), 'http')) {
            return $path;
        }
        $imgBase = (string) config('hsstream.providers.kkphim.image_base', 'https://phimimg.com');

        return $imgBase.'/'.ltrim($path, '/');
    }

    /**
     * @return array<int, string>
     */
    private function extractNameList(mixed $raw): array
    {
        if (! is_array($raw)) {
            return [];
        }
        $out = [];
        foreach ($raw as $item) {
            if (is_array($item) && ! empty($item['name']) && is_string($item['name'])) {
                $out[] = trim($item['name']);
            } elseif (is_string($item) && trim($item) !== '') {
                $out[] = trim($item);
            }
        }

        return $out;
    }

    /**
     * @return array<int, string>
     */
    private function extractStringArray(mixed $raw): array
    {
        if (! is_array($raw)) {
            return [];
        }
        $out = [];
        foreach ($raw as $item) {
            if (is_string($item) && trim($item) !== '') {
                $out[] = trim($item);
            }
        }

        return $out;
    }
}
