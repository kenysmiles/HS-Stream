<?php

declare(strict_types=1);

namespace App\DTO;

final readonly class EpisodeDto
{
    public function __construct(
        public string $id,
        public string $slug,
        public string $name,
        public int $number,
        public ?string $streamUrl,
        public ?string $embedUrl,
        public ?string $sourceUrl,
        public string $serverName,
        public string $dubStatus,
    ) {}

    /**
     * @return array<string, mixed>
     */
    public function toArray(): array
    {
        return [
            'id' => $this->id,
            'slug' => $this->slug,
            'name' => $this->name,
            'number' => $this->number,
            'streamUrl' => $this->streamUrl,
            'embedUrl' => $this->embedUrl,
            'sourceUrl' => $this->sourceUrl,
            'serverName' => $this->serverName,
            'dubStatus' => $this->dubStatus,
        ];
    }

    /**
     * @param  array<string, mixed>  $data
     */
    public static function fromArray(array $data): self
    {
        return new self(
            id: (string) ($data['id'] ?? ''),
            slug: (string) ($data['slug'] ?? ''),
            name: (string) ($data['name'] ?? ''),
            number: (int) ($data['number'] ?? 1),
            streamUrl: isset($data['streamUrl']) && is_string($data['streamUrl']) ? $data['streamUrl'] : null,
            embedUrl: isset($data['embedUrl']) && is_string($data['embedUrl']) ? $data['embedUrl'] : null,
            sourceUrl: isset($data['sourceUrl']) && is_string($data['sourceUrl']) ? $data['sourceUrl'] : null,
            serverName: (string) ($data['serverName'] ?? ''),
            dubStatus: (string) ($data['dubStatus'] ?? 'vietsub'),
        );
    }
}
