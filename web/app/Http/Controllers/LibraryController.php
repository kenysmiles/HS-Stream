<?php

declare(strict_types=1);

namespace App\Http\Controllers;

use App\Http\Controllers\Concerns\RendersSpaPage;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;

final class LibraryController extends Controller
{
    use RendersSpaPage;

    public function index(Request $request): Response|JsonResponse
    {
        return $this->renderPage(
            request: $request,
            view: 'pages.library',
            data: [],
            title: 'Tủ Phim & Lịch Sử Xem',
            pageKey: 'library',
        );
    }
}
