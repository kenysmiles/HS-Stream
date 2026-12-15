<?php

declare(strict_types=1);

namespace App\Services\Providers;

use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\Http;
use Throwable;

final class DomainResolverService
{
    public function __construct(
        private readonly YanHH3DHtmlParser $yanParser,
    ) {}

    /**
     * @return array<int, string>
     */
    public function candidateOrigins(string $providerId, string $defaultOrigin): array
    {
        $ttl = (int) config('hsstream.cache_ttl.domains', 21600);

        return Cache::remember("hs:domains:{$providerId}", $ttl, function () use ($providerId, $defaultOrigin): array {
            $remote = $this->fetchSupabaseDomains($providerId);
            $merged = array_merge($remote, [$defaultOrigin]);
            if ($providerId === 'yanhh3d') {
                $merged = array_merge($merged, (array) config('hsstream.providers.yanhh3d.fallback_domains', []));
            }

            $unique = [];
            foreach ($merged as $origin) {
                $norm = rtrim(trim((string) $origin), '/');
                if ($norm !== '' && str_starts_with($norm, 'https://') && ! in_array($norm, $unique, true)) {
                    $unique[] = $norm;
                }
            }

            return $unique;
        });
    }

    public function resolveActiveYanHH3DOrigin(): string
    {
        $ttl = (int) config('hsstream.cache_ttl.domains', 21600);

        return (string) Cache::remember('hs:yanhh3d:active_origin', $ttl, function (): string {
            $default = (string) config('hsstream.providers.yanhh3d.default_origin', 'https://yanhh3d.you');
            $candidates = [];

            $shortUrl = (string) config('hsstream.providers.yanhh3d.short_link', 'https://bit.ly/yanhh3d');
            if ($shortOrigin = $this->resolveShortLink($shortUrl)) {
                $candidates[] = $shortOrigin;
            }

            foreach ($this->candidateOrigins('yanhh3d', $default) as $origin) {
                if (! in_array($origin, $candidates, true)) {
                    $candidates[] = $origin;
                }
            }

            foreach ($candidates as $origin) {
                try {
                    $resp = Http::timeout(4)
                        ->withHeaders([
                            'User-Agent' => 'Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36',
                            'Accept' => 'text/html,application/xhtml+xml',
                        ])
                        ->get($origin.'/moi-cap-nhat?page=1');

                    if ($resp->successful()) {
                        $finalUrl = (string) $resp->effectiveUri();
                        $resolvedOrigin = YanHH3DPlaybackHelper::originOf($finalUrl) ?? $origin;
                        $catalog = $this->yanParser->parseCatalog($resp->body(), $resolvedOrigin);
                        if ($catalog['items'] !== []) {
                            return $resolvedOrigin;
                        }
                    }
                } catch (Throwable) {
                    continue;
                }
            }

            return $default;
        });
    }

    public function forgetYanHH3DOrigin(): void
    {
        Cache::forget('hs:yanhh3d:active_origin');
    }

    /**
     * @return array<int, string>
     */
    private function fetchSupabaseDomains(string $providerId): array
    {
        $supabaseUrl = (string) config('hsstream.supabase.url');
        $publishableKey = (string) config('hsstream.supabase.publishable_key');
        if ($supabaseUrl === '' || $publishableKey === '') {
            return [];
        }

        try {
            $resp = Http::timeout(3)
                ->withHeaders([
                    'apikey' => $publishableKey,
                    'Accept' => 'application/json',
                ])
                ->get($supabaseUrl.'/rest/v1/hs_provider_domains', [
                    'provider_id' => 'eq.'.$providerId,
                    'select' => 'domains',
                    'limit' => '1',
                ]);

            if (! $resp->successful()) {
                return [];
            }

            $json = $resp->json();
            if (! is_array($json) || empty($json[0]['domains']) || ! is_array($json[0]['domains'])) {
                return [];
            }

            return array_values(array_filter($json[0]['domains'], static fn ($v): bool => is_string($v) && $v !== ''));
        } catch (Throwable) {
            return [];
        }
    }

    private function resolveShortLink(string $url): ?string
    {
        try {
            $resp = Http::timeout(4)
                ->withOptions(['allow_redirects' => false])
                ->get($url);

            $location = $resp->header('Location');
            if ($location !== '') {
                return YanHH3DPlaybackHelper::originOf($location);
            }
        } catch (Throwable) {
            return null;
        }

        return null;
    }
}
