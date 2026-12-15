<?php

declare(strict_types=1);

namespace App\DTO;

final readonly class CatalogPageDto
{
    /**
     * @param  array<int, MovieCardDto>  $items
     */
    public function __construct(
        public string $title,
        public array $items,
        public int $currentPage = 1,
        public int $totalPages = 1,
        public bool $hasNext = false,
        public int $totalItems = 0,
    ) {}

    /**
     * @return array<string, mixed>
     */
    public function toArray(): array
    {
        return [
            'title' => $this->title,
            'items' => array_map(static fn (MovieCardDto $card): array => $card->toArray(), $this->items),
            'currentPage' => $this->currentPage,
            'totalPages' => $this->totalPages,
            'hasNext' => $this->hasNext,
            'totalItems' => $this->totalItems,
        ];
    }

    /**
     * @param  array<string, mixed>  $data
     */
    public static function fromArray(array $data): self
    {
        $items = [];
        foreach ((array) ($data['items'] ?? []) as $item) {
            if (is_array($item)) {
                $items[] = MovieCardDto::fromArray($item);
            }
        }

        return new self(
            title: (string) ($data['title'] ?? ''),
            items: $items,
            currentPage: (int) ($data['currentPage'] ?? 1),
            totalPages: (int) ($data['totalPages'] ?? 1),
            hasNext: (bool) ($data['hasNext'] ?? false),
            totalItems: (int) ($data['totalItems'] ?? count($items)),
        );
    }
}
