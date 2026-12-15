<?php

declare(strict_types=1);

namespace App\DTO;

final readonly class SearchFilterDto
{
    public function __construct(
        public string $query = '',
        public string $provider = 'all',
        public string $type = '',
        public string $category = '',
        public string $country = '',
        public string $year = '',
        public string $language = '',
        public string $sortField = 'modified.time',
        public string $sortType = 'desc',
        public int $page = 1,
    ) {}
}
