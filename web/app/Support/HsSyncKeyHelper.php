<?php

declare(strict_types=1);

namespace App\Support;

use Normalizer;

final class HsSyncKeyHelper
{
    private const PREFIX = 'builtin://hs-stream/';

    public static function providerId(string $provider): string
    {
        $clean = strtolower(trim($provider));
        if (str_starts_with($clean, self::PREFIX)) {
            return $clean;
        }

        return match ($clean) {
            'yanhh3d', 'yanhh3dprovider' => self::PREFIX.'yanhh3d',
            'nguonc', 'nguoncprovider' => self::PREFIX.'nguonc',
            default => self::PREFIX.'kkphim',
        };
    }

    public static function providerSlug(string $providerOrId): string
    {
        $clean = strtolower(trim($providerOrId));
        $clean = str_replace(self::PREFIX, '', $clean);

        return match ($clean) {
            'yanhh3d', 'yanhh3dprovider' => 'yanhh3d',
            'nguonc', 'nguoncprovider' => 'nguonc',
            default => 'kkphim',
        };
    }

    public static function apiName(string $provider): string
    {
        return match (self::providerSlug($provider)) {
            'yanhh3d' => 'YANHH3D',
            'nguonc' => 'NGUONC',
            default => 'KKPHIM',
        };
    }

    public static function normalizeDubStatus(string $serverName): string
    {
        $lower = mb_strtolower($serverName, 'UTF-8');
        if (str_contains($lower, 'lồng tiếng') || str_contains($lower, 'long tieng')) {
            return 'long-tieng';
        }
        if (str_contains($lower, 'thuyết minh') || str_contains($lower, 'thuyet minh')) {
            return 'thuyet-minh';
        }

        return 'vietsub';
    }

    public static function audioLabel(string $dubStatus): string
    {
        return match ($dubStatus) {
            'long-tieng' => 'Lồng tiếng',
            'thuyet-minh' => 'Thuyết minh',
            default => 'Phụ đề',
        };
    }

    public static function shortBadgeFromServer(string $serverName): string
    {
        return match (self::normalizeDubStatus($serverName)) {
            'long-tieng' => 'L.Tiếng',
            'thuyet-minh' => 'T.Minh',
            default => 'P.Đề',
        };
    }

    public static function historyStableKey(string $providerId, string $mediaId, string $dubStatus): string
    {
        return $providerId.'|'.$mediaId.'|'.$dubStatus;
    }

    public static function bookmarkKey(string $providerId, string $slug): string
    {
        return $providerId.'|'.$slug;
    }

    public static function skipMovieId(string $providerId, string $slug): string
    {
        return $providerId.'|'.$slug;
    }

    public static function normalizeTitleForMatch(string $value): string
    {
        $trimmed = trim($value);
        if ($trimmed === '') {
            return '';
        }

        $decomposed = class_exists(Normalizer::class)
            ? Normalizer::normalize($trimmed, Normalizer::FORM_D)
            : $trimmed;
        if (! is_string($decomposed)) {
            $decomposed = $trimmed;
        }

        $stripped = preg_replace('/\p{Mn}+/u', '', $decomposed) ?? $decomposed;
        $folded = mb_strtolower(str_replace(['đ', 'Đ'], ['d', 'd'], $stripped), 'UTF-8');
        $clean = preg_replace('/[^a-z0-9\s]/', ' ', $folded) ?? $folded;
        $collapsed = preg_replace('/\s+/', ' ', $clean) ?? $clean;

        return trim($collapsed);
    }

    public static function normalizeKeyCompact(string $value): string
    {
        return str_replace(' ', '', self::normalizeTitleForMatch($value));
    }

    public static function titlesMatch(string $titleA, string $titleB): bool
    {
        $a = self::normalizeTitleForMatch($titleA);
        $b = self::normalizeTitleForMatch($titleB);

        return $a !== '' && $b !== '' && ($a === $b || str_contains($a, $b) || str_contains($b, $a));
    }

    public static function extractEpisodeNumber(?string $value, int $fallback): int
    {
        if ($value !== null && preg_match('/\d+/', $value, $matches) === 1) {
            return (int) $matches[0];
        }

        return $fallback;
    }
}
