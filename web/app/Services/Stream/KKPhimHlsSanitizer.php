<?php

declare(strict_types=1);

namespace App\Services\Stream;

/**
 * Exact PHP port of KKPhimHlsSanitizer.kt with web HLS URL rewriting:
 * - Strips spliced full-screen ad pods (/v9/<hash>/segment_*.ts, adjump, ads)
 *   while preserving real movie segments under convertv\d+/.
 * - Master playlists rewrite child .m3u8 links to the signed Laravel proxy
 *   so child media playlists are also ad-sanitized.
 * - Media playlists rewrite relative .ts/.m4s/.aac/key URIs to absolute CDN URLs
 *   when $proxySegments = false (KKPHIM), or signed /api/stream/seg.ts when
 *   $proxySegments = true (YANHH3D CORS-blocked PNG-disguised MPEG-TS segments).
 */
final class KKPhimHlsSanitizer
{
    private const MIN_PRIMARY_MOVIE_DURATION_SEC = 120.0;

    private const MAX_AD_POD_DURATION_SEC = 120.0;

    private const MAX_AD_POD_DURATION_RATIO = 0.25;

    public function __construct(
        private readonly HlsUrlSigner $signer,
    ) {}

    public function sanitizePlaylist(
        string $playlistText,
        string $playlistUrl,
        string $referer = '',
        bool $proxySegments = false,
    ): string {
        $trimmed = ltrim($playlistText, "\xEF\xBB\xBF \t\r\n");
        if (! str_starts_with($trimmed, '#EXTM3U')) {
            return $playlistText;
        }

        if (str_contains($trimmed, '#EXT-X-STREAM-INF')) {
            return $this->rewriteMasterPlaylist($playlistText, $playlistUrl, $referer, $proxySegments);
        }

        $lines = preg_split('/\r?\n/', $playlistText) ?: [];
        if (! str_contains($trimmed, '#EXT-X-DISCONTINUITY')) {
            return $this->absolutizeMediaPlaylist($lines, $playlistUrl, $proxySegments);
        }

        $headerLines = [];
        $sections = [];
        $footerLines = [];
        $currentSegments = [];
        $pendingTags = [];
        $pendingDuration = 0.0;
        $seenAnySegmentOrDiscontinuity = false;
        $sawDiscontinuityBeforeCurrent = false;

        $flushSection = static function () use (&$currentSegments, &$sections, &$sawDiscontinuityBeforeCurrent): void {
            if ($currentSegments !== []) {
                $sections[] = [
                    'hadLeadingDiscontinuity' => $sawDiscontinuityBeforeCurrent,
                    'segments' => $currentSegments,
                ];
                $currentSegments = [];
            }
        };

        foreach ($lines as $rawLine) {
            $line = trim($rawLine);
            if ($line === '') {
                continue;
            }

            if ($line === '#EXT-X-DISCONTINUITY') {
                $flushSection();
                $pendingTags = [];
                $pendingDuration = 0.0;
                $seenAnySegmentOrDiscontinuity = true;
                $sawDiscontinuityBeforeCurrent = true;

                continue;
            }

            if ($line === '#EXT-X-ENDLIST') {
                $flushSection();
                $footerLines[] = $line;

                continue;
            }

            if (stripos($line, '#EXTINF:') === 0) {
                $seenAnySegmentOrDiscontinuity = true;
                $pendingDuration = $this->parseExtInfDuration($line);
                $pendingTags[] = $line;

                continue;
            }

            if (str_starts_with($line, '#')) {
                if (! $seenAnySegmentOrDiscontinuity && $this->isPlaylistHeaderTag($line)) {
                    $headerLines[] = $line;
                } else {
                    $pendingTags[] = $this->absolutizeTagUri($line, $playlistUrl, $proxySegments);
                }

                continue;
            }

            $seenAnySegmentOrDiscontinuity = true;
            $resolvedUrl = $this->resolveUrl($playlistUrl, $line);
            $exactDir = $this->exactDirectoryKey($resolvedUrl);
            $logicalRoot = $this->normalizeMovieRootDir($exactDir);
            $outputUri = $proxySegments ? $this->signer->signSegmentUrl($resolvedUrl, $playlistUrl) : $resolvedUrl;

            $currentSegments[] = [
                'tags' => $pendingTags,
                'uriLine' => $outputUri,
                'durationSec' => $pendingDuration,
                'exactDirKey' => $exactDir,
                'logicalRootKey' => $logicalRoot,
            ];
            $pendingTags = [];
            $pendingDuration = 0.0;
        }
        $flushSection();

        if (count($sections) <= 1) {
            return $this->absolutizeMediaPlaylist($lines, $playlistUrl, $proxySegments);
        }

        $durationByLogicalRoot = [];
        $totalDuration = 0.0;
        foreach ($sections as $section) {
            foreach ($section['segments'] as $seg) {
                $totalDuration += $seg['durationSec'];
                if ($seg['logicalRootKey'] !== '') {
                    $durationByLogicalRoot[$seg['logicalRootKey']] =
                        ($durationByLogicalRoot[$seg['logicalRootKey']] ?? 0.0) + $seg['durationSec'];
                }
            }
        }

        if ($durationByLogicalRoot === []) {
            return $this->absolutizeMediaPlaylist($lines, $playlistUrl, $proxySegments);
        }

        arsort($durationByLogicalRoot);
        $dominantRootKey = (string) array_key_first($durationByLogicalRoot);
        $dominantRootDuration = (float) $durationByLogicalRoot[$dominantRootKey];
        if ($dominantRootDuration < self::MIN_PRIMARY_MOVIE_DURATION_SEC) {
            return $this->absolutizeMediaPlaylist($lines, $playlistUrl, $proxySegments);
        }

        $removedAnyAdSection = false;
        $keptSections = [];
        $removedBetweenPrevAndCurrent = false;

        foreach ($sections as $section) {
            if ($this->isSplicedAdSection($section['segments'], $dominantRootKey, $totalDuration)) {
                $removedAnyAdSection = true;
                $removedBetweenPrevAndCurrent = true;
            } else {
                $keptSections[] = [
                    'section' => $section,
                    'hadRemovedAdImmediatelyBefore' => $removedBetweenPrevAndCurrent,
                ];
                $removedBetweenPrevAndCurrent = false;
            }
        }

        if (! $removedAnyAdSection || $keptSections === []) {
            return $this->absolutizeMediaPlaylist($lines, $playlistUrl, $proxySegments);
        }

        $out = [];
        foreach ($headerLines as $h) {
            $out[] = $h;
        }

        foreach ($keptSections as $index => $kept) {
            if ($index > 0) {
                $prevSegments = $keptSections[$index - 1]['section']['segments'];
                $prevDir = $prevSegments[count($prevSegments) - 1]['exactDirKey'];
                $currDir = $kept['section']['segments'][0]['exactDirKey'];
                $needsDiscontinuity = $kept['hadRemovedAdImmediatelyBefore']
                    ? ($prevDir !== $currDir)
                    : $kept['section']['hadLeadingDiscontinuity'];
                if ($needsDiscontinuity) {
                    $out[] = '#EXT-X-DISCONTINUITY';
                }
            }

            foreach ($kept['section']['segments'] as $seg) {
                foreach ($seg['tags'] as $tag) {
                    $out[] = $tag;
                }
                $out[] = $seg['uriLine'];
            }
        }

        foreach ($footerLines as $f) {
            $out[] = $f;
        }

        return implode("\n", $out)."\n";
    }

    /**
     * Picks the best variant <= 720p from a master playlist for Suri AI Dubbing (OCR/ASR),
     * matching HsAiHlsRelayHelper.pickBestVariantUri().
     */
    public function pickBestAiDubVariantUrl(string $masterText, string $baseUrl): ?string
    {
        $lines = preg_split('/\r?\n/', $masterText) ?: [];
        $variants = [];
        $pendingHeight = 0;
        $pendingBandwidth = 0;

        foreach ($lines as $rawLine) {
            $line = trim($rawLine);
            if ($line === '') {
                continue;
            }
            if (stripos($line, '#EXT-X-STREAM-INF') === 0) {
                $pendingBandwidth = preg_match('/BANDWIDTH=(\d+)/i', $line, $m) === 1 ? (int) $m[1] : 0;
                $pendingHeight = preg_match('/RESOLUTION=\d+x(\d+)/i', $line, $m) === 1 ? (int) $m[1] : 0;
            } elseif (! str_starts_with($line, '#')) {
                $variants[] = [
                    'url' => $this->resolveUrl($baseUrl, $line),
                    'height' => $pendingHeight,
                    'bandwidth' => $pendingBandwidth,
                ];
                $pendingHeight = 0;
                $pendingBandwidth = 0;
            }
        }

        if ($variants === []) {
            return null;
        }

        $capped = array_values(array_filter(
            $variants,
            static fn (array $v): bool => $v['height'] <= 0 || $v['height'] <= 720
        ));

        if ($capped !== []) {
            usort($capped, static fn (array $a, array $b): int => [$b['height'], $b['bandwidth']] <=> [$a['height'], $a['bandwidth']]);

            return $capped[0]['url'];
        }

        usort($variants, static fn (array $a, array $b): int => [$a['height'], $b['bandwidth']] <=> [$b['height'], $a['bandwidth']]);

        return $variants[0]['url'];
    }

    /**
     * @param  array<int, string>  $lines
     */
    private function absolutizeMediaPlaylist(array $lines, string $playlistUrl, bool $proxySegments): string
    {
        $out = [];
        foreach ($lines as $rawLine) {
            $line = trim($rawLine);
            if ($line === '') {
                continue;
            }
            if (str_starts_with($line, '#')) {
                $out[] = $this->absolutizeTagUri($line, $playlistUrl, $proxySegments);
            } else {
                $resolved = $this->resolveUrl($playlistUrl, $line);
                $out[] = $proxySegments ? $this->signer->signSegmentUrl($resolved, $playlistUrl) : $resolved;
            }
        }

        return implode("\n", $out)."\n";
    }

    private function rewriteMasterPlaylist(string $playlistText, string $playlistUrl, string $referer, bool $proxySegments): string
    {
        $lines = preg_split('/\r?\n/', $playlistText) ?: [];
        $out = [];

        foreach ($lines as $rawLine) {
            $line = trim($rawLine);
            if ($line === '') {
                continue;
            }
            if (str_starts_with($line, '#')) {
                $out[] = preg_replace_callback(
                    '/URI="([^"]+)"/i',
                    function (array $m) use ($playlistUrl, $referer, $proxySegments): string {
                        $resolved = $this->resolveUrl($playlistUrl, $m[1]);
                        if (str_contains(strtolower($resolved), '.m3u8')) {
                            $resolved = $this->signer->signUrl($resolved, $referer, $proxySegments);
                        } elseif ($proxySegments) {
                            $resolved = $this->signer->signSegmentUrl($resolved, $playlistUrl);
                        }

                        return 'URI="'.$resolved.'"';
                    },
                    $line
                ) ?? $line;

                continue;
            }

            $resolved = $this->resolveUrl($playlistUrl, $line);
            $out[] = $this->signer->signUrl($resolved, $referer, $proxySegments);
        }

        return implode("\n", $out)."\n";
    }

    private function absolutizeTagUri(string $line, string $playlistUrl, bool $proxySegments): string
    {
        if (! str_contains($line, 'URI="')) {
            return $line;
        }

        return preg_replace_callback(
            '/URI="([^"]+)"/i',
            function (array $m) use ($playlistUrl, $proxySegments): string {
                $resolved = $this->resolveUrl($playlistUrl, $m[1]);
                if ($proxySegments) {
                    $resolved = $this->signer->signSegmentUrl($resolved, $playlistUrl);
                }

                return 'URI="'.$resolved.'"';
            },
            $line
        ) ?? $line;
    }

    /**
     * @param  array<int, array{tags: array<int, string>, uriLine: string, durationSec: float, exactDirKey: string, logicalRootKey: string}>  $segments
     */
    private function isSplicedAdSection(array $segments, string $dominantRootKey, float $totalDuration): bool
    {
        $sectionDuration = 0.0;
        foreach ($segments as $seg) {
            $sectionDuration += $seg['durationSec'];
        }
        if ($sectionDuration <= 0.0 || $sectionDuration > self::MAX_AD_POD_DURATION_SEC) {
            return false;
        }
        if ($totalDuration > 0.0 && ($sectionDuration / $totalDuration) > self::MAX_AD_POD_DURATION_RATIO) {
            return false;
        }

        $allOutsideDominantRoot = true;
        foreach ($segments as $seg) {
            if ($seg['logicalRootKey'] === '' || str_starts_with($seg['logicalRootKey'], $dominantRootKey)) {
                $allOutsideDominantRoot = false;
                break;
            }
        }
        if ($allOutsideDominantRoot) {
            return true;
        }

        foreach ($segments as $seg) {
            if (preg_match('/(?:^|\/)(?:adjump|ads?|v\d+\/[0-9a-f]{16,})\//i', $seg['uriLine']) !== 1) {
                return false;
            }
        }

        return true;
    }

    private function isPlaylistHeaderTag(string $line): bool
    {
        $upper = strtoupper($line);

        return $upper === '#EXTM3U'
            || str_starts_with($upper, '#EXT-X-VERSION:')
            || str_starts_with($upper, '#EXT-X-TARGETDURATION:')
            || str_starts_with($upper, '#EXT-X-MEDIA-SEQUENCE:')
            || str_starts_with($upper, '#EXT-X-PLAYLIST-TYPE:')
            || str_starts_with($upper, '#EXT-X-INDEPENDENT-SEGMENTS')
            || str_starts_with($upper, '#EXT-X-ALLOW-CACHE:');
    }

    private function parseExtInfDuration(string $line): float
    {
        $afterColon = substr($line, strpos($line, ':') + 1);
        $raw = trim(explode(',', $afterColon)[0] ?? '0');

        return max(0.0, (float) $raw);
    }

    private function exactDirectoryKey(string $resolvedUrl): string
    {
        $parts = parse_url($resolvedUrl);
        if (! is_array($parts) || empty($parts['scheme']) || empty($parts['host'])) {
            return '';
        }
        $path = (string) ($parts['path'] ?? '/');
        $slash = strrpos($path, '/');
        $dir = $slash !== false ? substr($path, 0, $slash + 1) : '/';

        return strtolower($parts['scheme'].'://'.$parts['host']).$dir;
    }

    private function normalizeMovieRootDir(string $exactDirKey): string
    {
        return preg_replace('/\/convertv\d+\/$/i', '/', $exactDirKey) ?? $exactDirKey;
    }

    public function resolveUrl(string $baseUrl, string $relative): string
    {
        $relative = trim($relative);
        if ($relative === '' || preg_match('#^https?://#i', $relative) === 1) {
            return $relative;
        }
        if (str_starts_with($relative, '//')) {
            $scheme = parse_url($baseUrl, PHP_URL_SCHEME) ?: 'https';

            return $scheme.':'.$relative;
        }

        $base = parse_url($baseUrl);
        if (! is_array($base) || empty($base['scheme']) || empty($base['host'])) {
            return $relative;
        }

        $origin = $base['scheme'].'://'.$base['host'].(isset($base['port']) ? ':'.$base['port'] : '');
        if (str_starts_with($relative, '/')) {
            return $origin.$relative;
        }

        $basePath = (string) ($base['path'] ?? '/');
        $dir = str_contains($basePath, '/') ? substr($basePath, 0, strrpos($basePath, '/') + 1) : '/';

        $combined = $dir.$relative;
        $segments = [];
        foreach (explode('/', $combined) as $seg) {
            if ($seg === '' || $seg === '.') {
                continue;
            }
            if ($seg === '..') {
                array_pop($segments);
            } else {
                $segments[] = $seg;
            }
        }

        return $origin.'/'.implode('/', $segments);
    }
}
