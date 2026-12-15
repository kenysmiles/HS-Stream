<?php

declare(strict_types=1);

namespace App\Http\Controllers\Concerns;

use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;

trait RendersSpaPage
{
    /**
     * @param  array<string, mixed>  $data
     */
    protected function renderPage(
        Request $request,
        string $view,
        array $data,
        string $title,
        string $pageKey = 'page',
    ): Response|JsonResponse {
        $fullTitle = $title.' - HS Stream';

        if ($request->header('X-HS-SPA') === '1') {
            $html = view($view, $data)->render();

            return response()->json([
                'title' => $fullTitle,
                'page' => $pageKey,
                'html' => $html,
            ]);
        }

        return response()->view('layouts.app', [
            'pageTitle' => $fullTitle,
            'pageKey' => $pageKey,
            'contentView' => $view,
            'contentData' => $data,
        ]);
    }
}
