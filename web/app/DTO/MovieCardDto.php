<?php

declare(strict_types=1);

namespace App\DTO;

final readonly class MovieCardDto
{
    /**
     * @param  array<int, string>  $langBadges
     * @param  array<int, string>  $categories
     */
    public function __construct(
        public string $slug,
        public string $provider,
        public string $providerLabel,
        public string $providerId,
        public string $title,
        public string $originalTitle,
        public string $posterUrl,
        public string $thumbUrl,
        public ?int $year = null,
        public string $quality = 'FHD',
        public string $episodeBadge = '',
        public array $langBadges = [],
        public string $tvType = 'TvSeries',
        public array $categories = [],
    ) {}

    public function detailUrl(): string
    {
        return '/phim/'.rawurlencode($this->provider).'/'.rawurlencode($this->slug);
    }

    public function watchUrl(): string
    {
        return '/xem-phim/'.rawurlencode($this->provider).'/'.rawurlencode($this->slug);
    }

    /**
     * @return array<string, mixed>
     */
    public function toArray(): array
    {
        return [
            'slug' => $this->slug,
            'provider' => $this->provider,
            'providerLabel' => $this->providerLabel,
            'providerId' => $this->providerId,
            'title' => $this->title,
            'originalTitle' => $this->originalTitle,
            'posterUrl' => $this->posterUrl,
            'thumbUrl' => $this->thumbUrl,
            'year' => $this->year,
            'quality' => $this->quality,
            'episodeBadge' => $this->episodeBadge,
            'langBadges' => $this->langBadges,
            'tvType' => $this->tvType,
            'categories' => $this->categories,
            'detailUrl' => $this->detailUrl(),
            'watchUrl' => $this->watchUrl(),
        ];
    }

    /**
     * @param  array<string, mixed>  $data
     */
    public static function fromArray(array $data): self
    {
        return new self(
            slug: (string) ($data['slug'] ?? ''),
            provider: (string) ($data['provider'] ?? 'kkphim'),
            providerLabel: (string) ($data['providerLabel'] ?? 'KKPHIM'),
            providerId: (string) ($data['providerId'] ?? 'builtin://hs-stream/kkphim'),
            title: (string) ($data['title'] ?? ''),
            originalTitle: (string) ($data['originalTitle'] ?? ''),
            posterUrl: (string) ($data['posterUrl'] ?? ''),
            thumbUrl: (string) ($data['thumbUrl'] ?? ''),
            year: isset($data['year']) && is_numeric($data['year']) ? (int) $data['year'] : null,
            quality: (string) ($data['quality'] ?? 'FHD'),
            episodeBadge: (string) ($data['episodeBadge'] ?? ''),
            langBadges: array_values(array_map('strval', (array) ($data['langBadges'] ?? []))),
            tvType: (string) ($data['tvType'] ?? 'TvSeries'),
            categories: array_values(array_map('strval', (array) ($data['categories'] ?? []))),
        );
    }
}
