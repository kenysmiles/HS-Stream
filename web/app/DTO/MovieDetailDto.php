<?php

declare(strict_types=1);

namespace App\DTO;

final readonly class MovieDetailDto
{
    /**
     * @param  array<int, string>  $countries
     * @param  array<int, string>  $categories
     * @param  array<int, string>  $directors
     * @param  array<int, string>  $actors
     * @param  array<int, ServerGroupDto>  $servers
     */
    public function __construct(
        public string $slug,
        public string $mediaId,
        public string $settingsId,
        public string $provider,
        public string $providerId,
        public string $apiName,
        public string $mediaUrl,
        public string $title,
        public string $originalTitle,
        public string $posterUrl,
        public string $backdropUrl,
        public string $plot,
        public ?int $year,
        public string $duration,
        public string $quality,
        public string $episodeCurrent,
        public string $imdbRating,
        public string $ageRating,
        public array $countries,
        public array $categories,
        public array $directors,
        public array $actors,
        public string $tvType,
        public bool $isSeries,
        public array $servers,
    ) {}

    public function detailUrl(): string
    {
        return '/phim/'.rawurlencode($this->provider).'/'.rawurlencode($this->slug);
    }

    public function watchUrl(?string $epSlug = null, ?int $serverIndex = null): string
    {
        $base = '/xem-phim/'.rawurlencode($this->provider).'/'.rawurlencode($this->slug);
        $query = [];
        if ($epSlug !== null && $epSlug !== '') {
            $query['ep'] = $epSlug;
        }
        if ($serverIndex !== null && $serverIndex >= 0) {
            $query['sv'] = $serverIndex;
        }

        return $query === [] ? $base : $base.'?'.http_build_query($query);
    }

    /**
     * @return array<string, mixed>
     */
    public function toArray(): array
    {
        return [
            'slug' => $this->slug,
            'mediaId' => $this->mediaId,
            'settingsId' => $this->settingsId,
            'provider' => $this->provider,
            'providerId' => $this->providerId,
            'apiName' => $this->apiName,
            'mediaUrl' => $this->mediaUrl,
            'title' => $this->title,
            'originalTitle' => $this->originalTitle,
            'posterUrl' => $this->posterUrl,
            'backdropUrl' => $this->backdropUrl,
            'plot' => $this->plot,
            'year' => $this->year,
            'duration' => $this->duration,
            'quality' => $this->quality,
            'episodeCurrent' => $this->episodeCurrent,
            'imdbRating' => $this->imdbRating,
            'ageRating' => $this->ageRating,
            'countries' => $this->countries,
            'categories' => $this->categories,
            'directors' => $this->directors,
            'actors' => $this->actors,
            'tvType' => $this->tvType,
            'isSeries' => $this->isSeries,
            'servers' => array_map(static fn (ServerGroupDto $sv): array => $sv->toArray(), $this->servers),
            'detailUrl' => $this->detailUrl(),
            'watchUrl' => $this->watchUrl(),
        ];
    }

    /**
     * @param  array<string, mixed>  $data
     */
    public static function fromArray(array $data): self
    {
        $servers = [];
        foreach ((array) ($data['servers'] ?? []) as $sv) {
            if (is_array($sv)) {
                $servers[] = ServerGroupDto::fromArray($sv);
            }
        }

        return new self(
            slug: (string) ($data['slug'] ?? ''),
            mediaId: (string) ($data['mediaId'] ?? ''),
            settingsId: (string) ($data['settingsId'] ?? ''),
            provider: (string) ($data['provider'] ?? 'kkphim'),
            providerId: (string) ($data['providerId'] ?? 'builtin://hs-stream/kkphim'),
            apiName: (string) ($data['apiName'] ?? 'KKPHIM'),
            mediaUrl: (string) ($data['mediaUrl'] ?? ''),
            title: (string) ($data['title'] ?? ''),
            originalTitle: (string) ($data['originalTitle'] ?? ''),
            posterUrl: (string) ($data['posterUrl'] ?? ''),
            backdropUrl: (string) ($data['backdropUrl'] ?? ''),
            plot: (string) ($data['plot'] ?? ''),
            year: isset($data['year']) && is_numeric($data['year']) ? (int) $data['year'] : null,
            duration: (string) ($data['duration'] ?? ''),
            quality: (string) ($data['quality'] ?? 'FHD'),
            episodeCurrent: (string) ($data['episodeCurrent'] ?? ''),
            imdbRating: (string) ($data['imdbRating'] ?? ''),
            ageRating: (string) ($data['ageRating'] ?? ''),
            countries: array_values(array_map('strval', (array) ($data['countries'] ?? []))),
            categories: array_values(array_map('strval', (array) ($data['categories'] ?? []))),
            directors: array_values(array_map('strval', (array) ($data['directors'] ?? []))),
            actors: array_values(array_map('strval', (array) ($data['actors'] ?? []))),
            tvType: (string) ($data['tvType'] ?? 'TvSeries'),
            isSeries: (bool) ($data['isSeries'] ?? true),
            servers: $servers,
        );
    }
}
