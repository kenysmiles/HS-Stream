<?php

declare(strict_types=1);

namespace App\Services\Providers;

final class YanHH3DPlaybackHelper
{
    private const TS_PACKET_SIZE = 188;

    private const TS_SYNC_BYTE = "\x47";

    public static function findTsSyncOffset(string $bytes): int
    {
        $limit = strlen($bytes);
        if ($limit < self::TS_PACKET_SIZE * 2) {
            return -1;
        }
        $maxStart = $limit - self::TS_PACKET_SIZE;
        for ($offset = 0; $offset < $maxStart; $offset++) {
            if ($bytes[$offset] !== self::TS_SYNC_BYTE) {
                continue;
            }
            if ($bytes[$offset + self::TS_PACKET_SIZE] !== self::TS_SYNC_BYTE) {
                continue;
            }
            if ($offset + self::TS_PACKET_SIZE * 2 < $limit && $bytes[$offset + self::TS_PACKET_SIZE * 2] !== self::TS_SYNC_BYTE) {
                continue;
            }

            return $offset;
        }

        return -1;
    }

    public static function isHlsPlaylist(string $bytes): bool
    {
        $trimmed = ltrim($bytes, "\xEF\xBB\xBF \t\r\n");

        return str_starts_with($trimmed, '#EXTM3U');
    }

    public static function isStandardHlsPlaylist(string $bytes): bool
    {
        return self::isHlsPlaylist($bytes) && stripos($bytes, '#ENC-AESGCM') === false;
    }

    public static function inferLinkType(string $url): ?string
    {
        $path = strtolower(explode('#', explode('?', $url)[0])[0]);
        if (str_ends_with($path, '.m3u8') || str_contains($path, '.m3u8/') || str_ends_with($path, '/stream-plain') || str_ends_with($path, '/stream')) {
            return 'm3u8';
        }
        if (str_ends_with($path, '.mpd')) {
            return 'dash';
        }
        if (str_ends_with($path, '.mp4') || str_ends_with($path, '.mkv') || str_ends_with($path, '.webm')) {
            return 'video';
        }

        return null;
    }

    public static function originOf(string $url): ?string
    {
        $parts = parse_url(trim($url));
        if (! is_array($parts)) {
            return null;
        }
        $scheme = strtolower((string) ($parts['scheme'] ?? ''));
        $host = strtolower((string) ($parts['host'] ?? ''));
        if ($scheme !== 'https' || $host === '' || ! empty($parts['user']) || ! empty($parts['pass'])) {
            return null;
        }
        if (! self::isProviderHost($host)) {
            return null;
        }
        $port = isset($parts['port']) && (int) $parts['port'] !== 443 ? ':'.$parts['port'] : '';

        return 'https://'.$host.$port;
    }

    public static function isProviderHost(string $host): bool
    {
        $domain = str_starts_with($host, 'www.') ? substr($host, 4) : $host;

        return str_starts_with($domain, 'yanhh3d.') && str_contains($domain, '.');
    }

    public static function matchesUrl(?string $url): bool
    {
        if ($url === null || trim($url) === '') {
            return false;
        }
        $host = strtolower((string) parse_url(trim($url), PHP_URL_HOST));

        return $host !== '' && self::isProviderHost($host);
    }

    public static function rewriteToActiveDomain(string $url, string $activeDomain): string
    {
        $activeOrigin = self::originOf($activeDomain);
        if ($activeOrigin === null) {
            return $url;
        }

        $parts = parse_url(trim($url));
        if (! is_array($parts)) {
            return $url;
        }
        if (empty($parts['host']) && empty($parts['scheme'])) {
            return self::resolveRelativeUrl($activeOrigin.'/', $url);
        }
        if (! self::matchesUrl($url)) {
            return $url;
        }

        $path = (string) ($parts['path'] ?? '/');
        if ($path === '') {
            $path = '/';
        }
        $query = isset($parts['query']) && $parts['query'] !== '' ? '?'.$parts['query'] : '';
        $fragment = isset($parts['fragment']) && $parts['fragment'] !== '' ? '#'.$parts['fragment'] : '';

        return $activeOrigin.$path.$query.$fragment;
    }

    public static function resolveRelativeUrl(string $baseUrl, string $relative): string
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

        return $origin.$dir.ltrim($relative, './');
    }
}
