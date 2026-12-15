<?php

declare(strict_types=1);

namespace App\Http\Controllers;

use App\Http\Controllers\Concerns\RendersSpaPage;
use App\Services\Providers\MovieAggregatorService;
use App\Support\HsSyncKeyHelper;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;

final class MovieController extends Controller
{
    use RendersSpaPage;

    public function __construct(
        private readonly MovieAggregatorService $aggregator,
    ) {}

    public function show(Request $request, string $provider, string $slug): Response|JsonResponse
    {
        $detail = $this->aggregator->getDetailWithMergedServers($provider, $slug);
        if ($detail === null) {
            abort(404, 'Không tìm thấy phim yêu cầu.');
        }

        $recommendations = $this->aggregator->getRecommendations($detail);
        $bookmarkKey = HsSyncKeyHelper::bookmarkKey($detail->providerId, $detail->settingsId);
        $skipMovieId = HsSyncKeyHelper::skipMovieId($detail->providerId, $detail->settingsId);

        return $this->renderPage(
            request: $request,
            view: 'pages.detail',
            data: [
                'movie' => $detail,
                'recommendations' => $recommendations,
                'bookmarkKey' => $bookmarkKey,
                'skipMovieId' => $skipMovieId,
            ],
            title: $detail->title,
            pageKey: 'detail',
        );
    }
}
