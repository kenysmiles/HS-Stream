<?php

declare(strict_types=1);

namespace App\Services\Providers;

use App\DTO\CatalogPageDto;
use App\DTO\EpisodeDto;
use App\DTO\MovieCardDto;
use App\DTO\MovieDetailDto;
use App\DTO\ServerGroupDto;
use App\Services\Stream\HlsUrlSigner;
use App\Support\HsSyncKeyHelper;
use Illuminate\Http\Client\Pool;
use Illuminate\Http\Client\Response;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\Http;
use Throwable;

final class YanHH3DProviderService
{
    public const PER_PAGE = 28;

    private const UPSTREAM_PER_PAGE = 24;

    private const USER_AGENT = 'Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36';

    public function __construct(
        private readonly DomainResolverService $domains,
        private readonly YanHH3DHtmlParser $parser,
        private readonly HlsUrlSigner $signer,
    ) {}

    public function getCatalog(int $page = 1): CatalogPageDto
    {
        $page = max(1, $page);
        $ttl = (int) config('hsstream.cache_ttl.catalog', 300);

        $cached = Cache::remember("hs:yanhh3d:catalog:v2:p{$page}", $ttl, function () use ($page): array {
            $origin = $this->domains->resolveActiveYanHH3DOrigin();
            $startOffset = ($page - 1) * self::PER_PAGE;
            $startUpPage = intdiv($startOffset, self::UPSTREAM_PER_PAGE) + 1;
            $endUpPage = intdiv($startOffset + self::PER_PAGE - 1, self::UPSTREAM_PER_PAGE) + 1;
            $upPages = range($startUpPage, $endUpPage);

            $responses = Http::pool(function (Pool $pool) use ($origin, $upPages): void {
                foreach ($upPages as $p) {
                    $pool->as((string) $p)
                        ->connectTimeout(2)
                        ->timeout(5)
                        ->withHeaders([
                            'User-Agent' => self::USER_AGENT,
                            'Accept' => 'text/html,application/xhtml+xml',
                            'Referer' => $origin.'/',
                        ])
                        ->get($origin.'/moi-cap-nhat?page='.$p);
                }
            });

            $allItems = [];
            $hasNext = false;
            $seen = [];
            foreach ($upPages as $p) {
                $resp = $responses[(string) $p] ?? null;
                if (! $resp instanceof Response || ! $resp->successful()) {
                    continue;
                }
                $parsed = $this->parser->parseCatalog($resp->body(), $origin);
                foreach ($parsed['items'] as $item) {
                    if (! isset($seen[$item['url']])) {
                        $seen[$item['url']] = true;
                        $allItems[] = $item;
                    }
                }
                $hasNext = $parsed['hasNext'];
            }

            if ($allItems === []) {
                $this->domains->forgetYanHH3DOrigin();
                $origin = $this->domains->resolveActiveYanHH3DOrigin();
                $html = $this->fetchHtml($origin.'/moi-cap-nhat?page='.$startUpPage, $origin.'/');
                if ($html !== null) {
                    $parsed = $this->parser->parseCatalog($html, $origin);
                    $allItems = $parsed['items'];
                    $hasNext = $parsed['hasNext'];
                }
            }

            $localOffset = $startOffset - (($startUpPage - 1) * self::UPSTREAM_PER_PAGE);
            $sliced = array_slice($allItems, max(0, $localOffset), self::PER_PAGE);
            $hasMoreInCurrent = ($localOffset + self::PER_PAGE) < count($allItems);
            $badges = $this->fetchEpisodeTextBadges();

            return (new CatalogPageDto(
                title: 'Hoạt Hình 3D • YANHH3D',
                items: $this->mapCatalogItems($sliced, $badges),
                currentPage: $page,
                totalPages: ($hasNext || $hasMoreInCurrent) ? $page + 1 : $page,
                hasNext: $hasNext || $hasMoreInCurrent,
                totalItems: count($sliced),
            ))->toArray();
        });

        return CatalogPageDto::fromArray(is_array($cached) ? $cached : []);
    }

    public function search(string $query, int $page = 1): CatalogPageDto
    {
        $page = max(1, $page);
        $trimmed = trim($query);
        if ($trimmed === '') {
            return $this->getCatalog($page);
        }

        $ttl = (int) config('hsstream.cache_ttl.search', 180);
        $key = 'hs:yanhh3d:search:v2:'.md5($trimmed.'|p'.$page);

        $cached = Cache::remember($key, $ttl, function () use ($trimmed, $page): array {
            $origin = $this->domains->resolveActiveYanHH3DOrigin();
            $startOffset = ($page - 1) * self::PER_PAGE;
            $startUpPage = intdiv($startOffset, self::UPSTREAM_PER_PAGE) + 1;
            $endUpPage = intdiv($startOffset + self::PER_PAGE - 1, self::UPSTREAM_PER_PAGE) + 1;
            $upPages = range($startUpPage, $endUpPage);

            $responses = Http::pool(function (Pool $pool) use ($origin, $trimmed, $upPages): void {
                foreach ($upPages as $p) {
                    $pool->as((string) $p)
                        ->connectTimeout(2)
                        ->timeout(5)
                        ->withHeaders([
                            'User-Agent' => self::USER_AGENT,
                            'Accept' => 'text/html,application/xhtml+xml',
                            'Referer' => $origin.'/',
                        ])
                        ->get($origin.'/search?keysearch='.rawurlencode($trimmed).'&page='.$p);
                }
            });

            $allItems = [];
            $hasNext = false;
            $seen = [];
            foreach ($upPages as $p) {
                $resp = $responses[(string) $p] ?? null;
                if (! $resp instanceof Response || ! $resp->successful()) {
                    continue;
                }
                $parsed = $this->parser->parseCatalog($resp->body(), $origin);
                foreach ($parsed['items'] as $item) {
                    if (! isset($seen[$item['url']])) {
                        $seen[$item['url']] = true;
                        $allItems[] = $item;
                    }
                }
                $hasNext = $parsed['hasNext'];
            }

            $localOffset = $startOffset - (($startUpPage - 1) * self::UPSTREAM_PER_PAGE);
            $sliced = array_slice($allItems, max(0, $localOffset), self::PER_PAGE);
            $hasMoreInCurrent = ($localOffset + self::PER_PAGE) < count($allItems);
            $badges = $this->fetchEpisodeTextBadges();

            return (new CatalogPageDto(
                title: "YANHH3D • Tìm kiếm: {$trimmed}",
                items: $this->mapCatalogItems($sliced, $badges),
                currentPage: $page,
                totalPages: ($hasNext || $hasMoreInCurrent) ? $page + 1 : $page,
                hasNext: $hasNext || $hasMoreInCurrent,
                totalItems: count($sliced),
            ))->toArray();
        });

        return CatalogPageDto::fromArray(is_array($cached) ? $cached : []);
    }

    public function getDetail(string $slug): ?MovieDetailDto
    {
        $cleanSlug = trim($slug);
        if ($cleanSlug === '') {
            return null;
        }
        $cacheKey = "hs:yanhh3d:detail:{$cleanSlug}";
        $cached = Cache::get($cacheKey);
        if (is_array($cached)) {
            return MovieDetailDto::fromArray($cached);
        }

        $origin = $this->domains->resolveActiveYanHH3DOrigin();
        $detailUrl = $origin.'/'.rawurlencode($cleanSlug);
        $html = $this->fetchHtml($detailUrl, $origin.'/');
        if ($html === null) {
            return null;
        }

        $details = $this->parser->parseDetails($html, $origin);
        if ($details['title'] === '') {
            return null;
        }

        $episodesByGroup = [];
        if ($details['watchUrl'] !== null) {
            $watchUrl = YanHH3DPlaybackHelper::rewriteToActiveDomain($details['watchUrl'], $origin);
            $epHtml = $this->fetchHtml($watchUrl, $detailUrl);
            if ($epHtml !== null) {
                $epPage = $this->parser->parseEpisodePage($epHtml, $origin);
                foreach ($epPage['episodes'] as $idx => $ep) {
                    $dubStatus = HsSyncKeyHelper::normalizeDubStatus($ep['group']);
                    $epSlug = trim(basename((string) parse_url($ep['url'], PHP_URL_PATH)));
                    if ($epSlug === '') {
                        $epSlug = 'tap-'.($ep['number'] ?? ($idx + 1));
                    }
                    $episodesByGroup[$dubStatus]['label'] = $ep['group'];
                    $episodesByGroup[$dubStatus]['items'][] = new EpisodeDto(
                        id: $epSlug,
                        slug: $epSlug,
                        name: $ep['name'],
                        number: $ep['number'] ?? ($idx + 1),
                        streamUrl: null,
                        embedUrl: null,
                        sourceUrl: $ep['url'],
                        serverName: $ep['group'],
                        dubStatus: $dubStatus,
                    );
                }
            }
        }

        $servers = [];
        foreach ($episodesByGroup as $dubStatus => $groupData) {
            $servers[] = new ServerGroupDto(
                id: 'yanhh3d-'.$dubStatus,
                name: 'YANHH3D • '.$groupData['label'],
                provider: 'yanhh3d',
                dubStatus: $dubStatus,
                audioLabel: HsSyncKeyHelper::audioLabel($dubStatus),
                isDirectHls: true,
                episodes: $groupData['items'],
            );
        }

        $detail = new MovieDetailDto(
            slug: $cleanSlug,
            mediaId: $cleanSlug,
            settingsId: $cleanSlug,
            provider: 'yanhh3d',
            providerId: HsSyncKeyHelper::providerId('yanhh3d'),
            apiName: 'YANHH3D',
            mediaUrl: $detailUrl,
            title: $details['title'],
            originalTitle: '',
            posterUrl: $details['posterUrl'] ?? '',
            backdropUrl: $details['posterUrl'] ?? '',
            plot: $details['plot'] ?? '',
            year: null,
            duration: '',
            quality: '4K',
            episodeCurrent: '',
            imdbRating: '',
            ageRating: '',
            countries: ['Trung Quốc'],
            categories: ['Hoạt Hình 3D', 'Tiên Hiệp'],
            directors: [],
            actors: [],
            tvType: 'Anime',
            isSeries: true,
            servers: $servers,
        );

        $ttl = (int) config('hsstream.cache_ttl.detail', 900);
        Cache::put($cacheKey, $detail->toArray(), $ttl);

        return $detail;
    }

    /**
     * @return ?array<int, array<string, mixed>>
     */
    public function getCachedEpisodeSources(string $episodeUrl): ?array
    {
        $cached = Cache::get('hs:yanhh3d:sources:v2:'.md5($episodeUrl));

        return is_array($cached) ? $cached : null;
    }

    /**
     * Resolves playable sources for a YANHH3D episode URL concurrently using Http::pool()
     * and signs HLS manifests with proxySegments=true so 4K/4K-/1080/1080- stream without CORS errors.
     *
     * @return array<int, array{name: string, serverKey: string, quality: int, type: string, url: string, rawUrl: string, wrapperUrl: string, proxyUrl: string}>
     */
    public function resolveEpisodeSources(string $episodeUrl): array
    {
        $cacheKey = 'hs:yanhh3d:sources:v2:'.md5($episodeUrl);
        $cached = Cache::get($cacheKey);
        if (is_array($cached) && $cached !== []) {
            return $cached;
        }

        $origin = $this->domains->resolveActiveYanHH3DOrigin();
        $targetUrl = YanHH3DPlaybackHelper::rewriteToActiveDomain($episodeUrl, $origin);
        $html = $this->fetchHtml($targetUrl, $origin.'/');
        if ($html === null) {
            return [];
        }

        $parsed = $this->parser->parseEpisodePage($html, $origin);
        $sourcesList = $parsed['sources'];
        if ($sourcesList === []) {
            return [];
        }

        $distinctWrappers = array_values(array_unique(array_column($sourcesList, 'url')));
        $wrapperResponses = Http::pool(function (Pool $pool) use ($distinctWrappers, $targetUrl): void {
            foreach ($distinctWrappers as $idx => $wrapperUrl) {
                $pool->as((string) $idx)
                    ->connectTimeout(2)
                    ->timeout(5)
                    ->withHeaders([
                        'User-Agent' => self::USER_AGENT,
                        'Accept' => '*/*',
                        'Referer' => $targetUrl,
                    ])
                    ->get($wrapperUrl);
            }
        });

        $candidatesByWrapper = [];
        $candidateCheckQueue = [];
        foreach ($distinctWrappers as $idx => $wrapperUrl) {
            $resp = $wrapperResponses[(string) $idx] ?? null;
            if (! $resp instanceof Response || ! $resp->successful()) {
                $candidatesByWrapper[$wrapperUrl] = [];

                continue;
            }

            $effectiveUrl = (string) $resp->effectiveUri() ?: $wrapperUrl;
            $contentType = strtolower($resp->header('Content-Type'));
            $body = $resp->body();

            if (str_starts_with($contentType, 'video/') && YanHH3DPlaybackHelper::inferLinkType($effectiveUrl) === 'video') {
                $candidatesByWrapper[$wrapperUrl] = [['url' => $effectiveUrl, 'referer' => $targetUrl]];

                continue;
            }
            if (YanHH3DPlaybackHelper::isStandardHlsPlaylist($body)) {
                $candidatesByWrapper[$wrapperUrl] = [['url' => $effectiveUrl, 'referer' => $targetUrl]];

                continue;
            }

            $parsedUrls = $this->parser->parsePlayerSources($body, $effectiveUrl);
            $candidatesByWrapper[$wrapperUrl] = [];
            foreach ($parsedUrls as $candidate) {
                if (YanHH3DPlaybackHelper::inferLinkType($candidate) === 'video') {
                    $candidatesByWrapper[$wrapperUrl][] = ['url' => $candidate, 'referer' => $effectiveUrl];
                } else {
                    $candidateCheckQueue[] = [
                        'wrapperUrl' => $wrapperUrl,
                        'candidate' => $candidate,
                        'referer' => $effectiveUrl,
                    ];
                }
            }
        }

        if ($candidateCheckQueue !== []) {
            $checkResponses = Http::pool(function (Pool $pool) use ($candidateCheckQueue): void {
                foreach ($candidateCheckQueue as $idx => $entry) {
                    $pool->as((string) $idx)
                        ->connectTimeout(2)
                        ->timeout(4)
                        ->withHeaders([
                            'User-Agent' => self::USER_AGENT,
                            'Accept' => '*/*',
                            'Referer' => $entry['referer'],
                        ])
                        ->get($entry['candidate']);
                }
            });

            foreach ($candidateCheckQueue as $idx => $entry) {
                $resp = $checkResponses[(string) $idx] ?? null;
                if ($resp instanceof Response && $resp->successful()) {
                    if (YanHH3DPlaybackHelper::isStandardHlsPlaylist(substr($resp->body(), 0, 8192))) {
                        $candidatesByWrapper[$entry['wrapperUrl']][] = [
                            'url' => $entry['candidate'],
                            'referer' => $entry['referer'],
                        ];
                    }
                }
            }
        }

        $proxyBase = (string) config('hsstream.providers.yanhh3d.proxy_endpoint', '');
        $resolvedSources = [];

        foreach ($sourcesList as $source) {
            $wrapperUrl = $source['url'];
            $serverName = $source['name'];
            $serverKey = $source['serverKey'];
            $quality = $this->qualityScore($serverName);
            $proxyUrl = $proxyBase !== ''
                ? $proxyBase.'?url='.rawurlencode($targetUrl).'&sv='.rawurlencode($serverKey)
                : '';

            $directCandidates = $candidatesByWrapper[$wrapperUrl] ?? [];
            if ($directCandidates !== []) {
                foreach ($directCandidates as $item) {
                    $candidate = $item['url'];
                    $mediaReferer = $item['referer'];
                    $linkType = YanHH3DPlaybackHelper::inferLinkType($candidate) ?? 'm3u8';
                    $resolvedSources[] = [
                        'name' => $serverName,
                        'serverKey' => $serverKey,
                        'quality' => $quality,
                        'type' => $linkType,
                        'url' => $linkType === 'm3u8'
                            ? $this->signer->signUrl($candidate, $mediaReferer, true)
                            : $candidate,
                        'rawUrl' => $candidate,
                        'wrapperUrl' => $wrapperUrl,
                        'proxyUrl' => $proxyUrl,
                    ];
                }

                continue;
            }

            $inferred = YanHH3DPlaybackHelper::inferLinkType($wrapperUrl);
            if ($inferred === 'video') {
                $resolvedSources[] = [
                    'name' => $serverName,
                    'serverKey' => $serverKey,
                    'quality' => $quality,
                    'type' => 'video',
                    'url' => $wrapperUrl,
                    'rawUrl' => $wrapperUrl,
                    'wrapperUrl' => $wrapperUrl,
                    'proxyUrl' => $proxyUrl,
                ];
            } else {
                $resolvedSources[] = [
                    'name' => $serverName,
                    'serverKey' => $serverKey,
                    'quality' => $quality,
                    'type' => 'embed',
                    'url' => $wrapperUrl,
                    'rawUrl' => $wrapperUrl,
                    'wrapperUrl' => $wrapperUrl,
                    'proxyUrl' => $proxyUrl,
                ];
            }
        }

        usort($resolvedSources, function (array $a, array $b): int {
            $aPlayable = ($a['type'] === 'm3u8' || $a['type'] === 'video') ? 1 : 0;
            $bPlayable = ($b['type'] === 'm3u8' || $b['type'] === 'video') ? 1 : 0;
            if ($aPlayable !== $bPlayable) {
                return $bPlayable <=> $aPlayable;
            }
            if ($a['quality'] !== $b['quality']) {
                return $b['quality'] <=> $a['quality'];
            }
            $aDash = str_ends_with($a['name'], '-') ? 1 : 0;
            $bDash = str_ends_with($b['name'], '-') ? 1 : 0;

            return $aDash <=> $bDash;
        });

        if ($resolvedSources !== []) {
            Cache::put($cacheKey, $resolvedSources, 600);
        }

        return $resolvedSources;
    }

    private function qualityScore(string $label): int
    {
        $lower = strtolower($label);
        if (str_contains($lower, '4k') || str_contains($lower, '2160')) {
            return 2160;
        }
        if (str_contains($lower, '1080')) {
            return 1080;
        }
        if (str_contains($lower, '720') || str_contains($lower, 'hd')) {
            return 720;
        }

        return 480;
    }

    /**
     * @param  array<int, array{title: string, url: string, posterUrl: ?string, badge: ?string}>  $items
     * @param  array<string, string>  $badgesByCompactTitle
     * @return array<int, MovieCardDto>
     */
    private function mapCatalogItems(array $items, array $badgesByCompactTitle): array
    {
        $cards = [];
        foreach ($items as $item) {
            $path = (string) parse_url($item['url'], PHP_URL_PATH);
            $slug = trim(basename($path));
            if ($slug === '') {
                continue;
            }
            $compactTitle = HsSyncKeyHelper::normalizeKeyCompact($item['title']);
            $badge = $badgesByCompactTitle[$compactTitle] ?? ($item['badge'] ?? 'Mới');
            $quality = stripos($badge, '4K') !== false ? '4K' : 'FHD';

            $cards[] = new MovieCardDto(
                slug: $slug,
                provider: 'yanhh3d',
                providerLabel: 'YANHH3D',
                providerId: HsSyncKeyHelper::providerId('yanhh3d'),
                title: $item['title'],
                originalTitle: 'Hoạt Hình 3D Trung Quốc',
                posterUrl: $item['posterUrl'] ?? '',
                thumbUrl: $item['posterUrl'] ?? '',
                year: null,
                quality: $quality,
                episodeBadge: $badge,
                langBadges: ['T.Minh', 'P.Đề'],
                tvType: 'Anime',
                categories: ['Hoạt Hình 3D', 'Tiên Hiệp'],
            );
        }

        return $cards;
    }

    /**
     * @return array<string, string>
     */
    private function fetchEpisodeTextBadges(): array
    {
        $ttl = (int) config('hsstream.cache_ttl.yanhh3d_badges', 900);

        return Cache::remember('hs:yanhh3d:supabase_badges', $ttl, function (): array {
            $supabaseUrl = (string) config('hsstream.supabase.url');
            $publishableKey = (string) config('hsstream.supabase.publishable_key');
            if ($supabaseUrl === '' || $publishableKey === '') {
                return [];
            }

            try {
                $resp = Http::connectTimeout(2)
                    ->timeout(3)
                    ->withHeaders([
                        'apikey' => $publishableKey,
                        'Accept' => 'application/json',
                    ])
                    ->get($supabaseUrl.'/rest/v1/movies', [
                        'source' => 'eq.yanhh3d',
                        'ep_text' => 'not.is.null',
                        'select' => 'title,ep_text',
                        'order' => 'updated_at.desc.nullslast',
                        'limit' => '1000',
                    ]);

                if (! $resp->successful()) {
                    return [];
                }
                $rows = $resp->json();
                if (! is_array($rows)) {
                    return [];
                }

                $map = [];
                foreach ($rows as $row) {
                    if (! is_array($row)) {
                        continue;
                    }
                    $title = trim((string) ($row['title'] ?? ''));
                    $epText = trim((string) ($row['ep_text'] ?? ''));
                    $key = HsSyncKeyHelper::normalizeKeyCompact($title);
                    if ($key !== '' && $epText !== '' && ! isset($map[$key])) {
                        $map[$key] = $epText;
                    }
                }

                return $map;
            } catch (Throwable) {
                return [];
            }
        });
    }

    private function fetchHtml(string $url, string $referer): ?string
    {
        try {
            $resp = Http::connectTimeout(2)
                ->timeout(6)
                ->withHeaders([
                    'User-Agent' => self::USER_AGENT,
                    'Accept' => 'text/html,application/xhtml+xml',
                    'Referer' => $referer,
                ])
                ->get($url);

            return $resp->successful() ? $resp->body() : null;
        } catch (Throwable) {
            return null;
        }
    }
}
