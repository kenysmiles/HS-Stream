<?php

declare(strict_types=1);

namespace App\Http\Controllers;

use App\Http\Controllers\Concerns\RendersSpaPage;
use App\Services\Providers\MovieAggregatorService;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;

final class HomeController extends Controller
{
    use RendersSpaPage;

    public function __construct(
        private readonly MovieAggregatorService $aggregator,
    ) {}

    public function index(Request $request): Response|JsonResponse
    {
        $home = $this->aggregator->getHomeData();

        return $this->renderPage(
            request: $request,
            view: 'pages.home',
            data: $home,
            title: 'Phim Hay - Xem Phim Online 4K Vietsub & Thuyết Minh',
            pageKey: 'home',
        );
    }
}
