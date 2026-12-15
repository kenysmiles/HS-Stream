<?php

declare(strict_types=1);

namespace App\Services\Stream;

final class HlsUrlSigner
{
    public function signUrl(string $url, string $referer = '', bool $proxySegments = false): string
    {
        $segFlag = $proxySegments ? '1' : '0';
        $sig = $this->signature('hls', $url, $referer, $segFlag);

        return '/api/stream/hls.m3u8?'.http_build_query([
            'u' => $url,
            'r' => $referer,
            'seg' => $segFlag,
            'sig' => $sig,
        ]);
    }

    public function verify(string $url, string $referer, string $signature, bool $proxySegments = false): bool
    {
        if ($url === '' || $signature === '') {
            return false;
        }
        $segFlag = $proxySegments ? '1' : '0';
        $expected = $this->signature('hls', $url, $referer, $segFlag);

        return hash_equals($expected, $signature);
    }

    public function signSegmentUrl(string $url, string $referer = ''): string
    {
        $sig = $this->signature('seg', $url, $referer, '1');

        return '/api/stream/seg.ts?'.http_build_query([
            'u' => $url,
            'r' => $referer,
            'sig' => $sig,
        ]);
    }

    public function verifySegment(string $url, string $referer, string $signature): bool
    {
        if ($url === '' || $signature === '') {
            return false;
        }
        $expected = $this->signature('seg', $url, $referer, '1');

        return hash_equals($expected, $signature);
    }

    public function isSafePublicUrl(string $url): bool
    {
        $parts = parse_url(trim($url));
        if (! is_array($parts)) {
            return false;
        }
        $scheme = strtolower((string) ($parts['scheme'] ?? ''));
        $host = strtolower((string) ($parts['host'] ?? ''));
        if (! in_array($scheme, ['http', 'https'], true) || $host === '') {
            return false;
        }
        if ($host === 'localhost' || str_ends_with($host, '.local') || str_ends_with($host, '.internal')) {
            return false;
        }
        if (filter_var($host, FILTER_VALIDATE_IP) !== false) {
            return filter_var($host, FILTER_VALIDATE_IP, FILTER_FLAG_NO_PRIV_RANGE | FILTER_FLAG_NO_RES_RANGE) !== false;
        }

        $resolvedIp = @gethostbyname($host);
        if ($resolvedIp !== $host && filter_var($resolvedIp, FILTER_VALIDATE_IP) !== false) {
            return filter_var($resolvedIp, FILTER_VALIDATE_IP, FILTER_FLAG_NO_PRIV_RANGE | FILTER_FLAG_NO_RES_RANGE) !== false;
        }

        return true;
    }

    private function signature(string $scope, string $url, string $referer, string $segFlag): string
    {
        $key = (string) config('app.key');

        return hash_hmac('sha256', $scope.'|'.$url.'|'.$referer.'|'.$segFlag, $key);
    }
}
