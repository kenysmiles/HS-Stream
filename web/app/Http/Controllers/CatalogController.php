<?php

declare(strict_types=1);

namespace App\Http\Controllers;

use App\DTO\SearchFilterDto;
use App\Http\Controllers\Concerns\RendersSpaPage;
use App\Services\Providers\MovieAggregatorService;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;

final class CatalogController extends Controller
{
    use RendersSpaPage;

    public function __construct(
        private readonly MovieAggregatorService $aggregator,
    ) {}

    public function list(Request $request, string $type): Response|JsonResponse
    {
        $page = max(1, (int) $request->query('page', '1'));
        $catalog = $this->aggregator->getCatalog($type, $page);

        return $this->renderPage(
            request: $request,
            view: 'pages.catalog',
            data: [
                'catalog' => $catalog,
                'groupedResults' => null,
                'filter' => new SearchFilterDto(type: $type, page: $page),
                'basePath' => '/danh-sach/'.rawurlencode($type),
                'showFilterBar' => false,
            ],
            title: $catalog->title,
            pageKey: 'catalog',
        );
    }

    public function category(Request $request, string $slug): Response|JsonResponse
    {
        $page = max(1, (int) $request->query('page', '1'));
        $label = $this->findLabel((array) config('hsstream.categories', []), $slug, 'Thể loại');
        $catalog = $this->aggregator->getByTaxonomy('category', $slug, $page, "Phim Thể Loại {$label}");

        return $this->renderPage(
            request: $request,
            view: 'pages.catalog',
            data: [
                'catalog' => $catalog,
                'groupedResults' => null,
                'filter' => new SearchFilterDto(category: $slug, page: $page),
                'basePath' => '/the-loai/'.rawurlencode($slug),
                'showFilterBar' => true,
            ],
            title: $catalog->title,
            pageKey: 'catalog',
        );
    }

    public function country(Request $request, string $slug): Response|JsonResponse
    {
        $page = max(1, (int) $request->query('page', '1'));
        $label = $this->findLabel((array) config('hsstream.countries', []), $slug, 'Quốc gia');
        $catalog = $this->aggregator->getByTaxonomy('country', $slug, $page, "Phim {$label}");

        return $this->renderPage(
            request: $request,
            view: 'pages.catalog',
            data: [
                'catalog' => $catalog,
                'groupedResults' => null,
                'filter' => new SearchFilterDto(country: $slug, page: $page),
                'basePath' => '/quoc-gia/'.rawurlencode($slug),
                'showFilterBar' => true,
            ],
            title: $catalog->title,
            pageKey: 'catalog',
        );
    }

    public function year(Request $request, string $year): Response|JsonResponse
    {
        $page = max(1, (int) $request->query('page', '1'));
        $cleanYear = preg_replace('/[^0-9]/', '', $year) ?: '2026';
        $catalog = $this->aggregator->getByTaxonomy('year', $cleanYear, $page, "Phim Năm {$cleanYear}");

        return $this->renderPage(
            request: $request,
            view: 'pages.catalog',
            data: [
                'catalog' => $catalog,
                'groupedResults' => null,
                'filter' => new SearchFilterDto(year: $cleanYear, page: $page),
                'basePath' => '/nam/'.rawurlencode($cleanYear),
                'showFilterBar' => true,
            ],
            title: $catalog->title,
            pageKey: 'catalog',
        );
    }

    public function filter(Request $request): Response|JsonResponse
    {
        $filter = new SearchFilterDto(
            query: trim((string) $request->query('q', '')),
            provider: trim((string) $request->query('provider', 'all')) ?: 'all',
            type: trim((string) $request->query('type', '')),
            category: trim((string) $request->query('category', '')),
            country: trim((string) $request->query('country', '')),
            year: trim((string) $request->query('year', '')),
            language: trim((string) $request->query('language', '')),
            sortField: trim((string) $request->query('sort_field', 'modified.time')) ?: 'modified.time',
            sortType: trim((string) $request->query('sort_type', 'desc')) ?: 'desc',
            page: max(1, (int) $request->query('page', '1')),
        );

        $isGroupedSearch = $filter->query !== '' && $filter->provider === 'all';
        $groupedResults = $isGroupedSearch ? $this->aggregator->searchGrouped($filter) : null;
        $catalog = $isGroupedSearch
            ? $groupedResults['kkphim']
            : $this->aggregator->search($filter);

        return $this->renderPage(
            request: $request,
            view: 'pages.catalog',
            data: [
                'catalog' => $catalog,
                'groupedResults' => $groupedResults,
                'filter' => $filter,
                'basePath' => $request->path() === 'tim-kiem' ? '/tim-kiem' : '/loc-phim',
                'showFilterBar' => true,
            ],
            title: $filter->query !== '' ? "Tìm kiếm: {$filter->query}" : 'Lọc phim nâng cao',
            pageKey: 'catalog',
        );
    }

    public function suggest(Request $request): JsonResponse
    {
        $q = trim((string) $request->query('q', ''));
        $result = $this->aggregator->quickSuggestGrouped($q);

        return response()->json([
            'groups' => $result['groups'],
            'items' => array_map(static fn ($card): array => $card->toArray(), $result['items']),
        ]);
    }

    /**
     * @param  array<int, array{slug: string, name: string}>  $entries
     */
    private function findLabel(array $entries, string $slug, string $fallback): string
    {
        foreach ($entries as $entry) {
            if (($entry['slug'] ?? '') === $slug) {
                return (string) $entry['name'];
            }
        }

        return $fallback.' '.$slug;
    }
}
