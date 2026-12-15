<?php

declare(strict_types=1);

namespace App\DTO;

final readonly class ServerGroupDto
{
    /**
     * @param  array<int, EpisodeDto>  $episodes
     */
    public function __construct(
        public string $id,
        public string $name,
        public string $provider,
        public string $dubStatus,
        public string $audioLabel,
        public bool $isDirectHls,
        public array $episodes,
    ) {}

    /**
     * @return array<string, mixed>
     */
    public function toArray(): array
    {
        return [
            'id' => $this->id,
            'name' => $this->name,
            'provider' => $this->provider,
            'dubStatus' => $this->dubStatus,
            'audioLabel' => $this->audioLabel,
            'isDirectHls' => $this->isDirectHls,
            'episodes' => array_map(static fn (EpisodeDto $ep): array => $ep->toArray(), $this->episodes),
        ];
    }

    /**
     * @param  array<string, mixed>  $data
     */
    public static function fromArray(array $data): self
    {
        $episodes = [];
        foreach ((array) ($data['episodes'] ?? []) as $ep) {
            if (is_array($ep)) {
                $episodes[] = EpisodeDto::fromArray($ep);
            }
        }

        return new self(
            id: (string) ($data['id'] ?? ''),
            name: (string) ($data['name'] ?? ''),
            provider: (string) ($data['provider'] ?? 'kkphim'),
            dubStatus: (string) ($data['dubStatus'] ?? 'vietsub'),
            audioLabel: (string) ($data['audioLabel'] ?? 'Phụ đề'),
            isDirectHls: (bool) ($data['isDirectHls'] ?? false),
            episodes: $episodes,
        );
    }
}
