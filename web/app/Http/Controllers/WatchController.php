<?php

declare(strict_types=1);

namespace App\Http\Controllers;

use App\DTO\EpisodeDto;
use App\DTO\ServerGroupDto;
use App\Http\Controllers\Concerns\RendersSpaPage;
use App\Services\Providers\MovieAggregatorService;
use App\Services\Providers\YanHH3DProviderService;
use App\Support\HsSyncKeyHelper;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;

final class WatchController extends Controller
{
    use RendersSpaPage;

    public function __construct(
        private readonly MovieAggregatorService $aggregator,
        private readonly YanHH3DProviderService $yanhh3d,
    ) {}

    public function show(Request $request, string $provider, string $slug): Response|JsonResponse
    {
        $detail = $this->aggregator->getDetailWithMergedServers($provider, $slug);
        if ($detail === null) {
            abort(404, 'Không tìm thấy tập phim yêu cầu.');
        }

        $servers = $detail->servers;
        $requestedServer = (int) $request->query('sv', '0');
        $activeServerIndex = ($requestedServer >= 0 && $requestedServer < count($servers)) ? $requestedServer : 0;
        $activeServer = $servers[$activeServerIndex] ?? null;

        $requestedEp = trim((string) $request->query('ep', ''));
        $activeEpisode = $this->findEpisode($activeServer, $requestedEp);

        // Non-blocking: only attach YANHH3D sources immediately if already warm in cache;
        // otherwise player.js resolves them asynchronously via /api/stream/yanhh3d/resolve.
        $yanhh3dSources = [];
        if ($detail->provider === 'yanhh3d' && $activeEpisode?->sourceUrl !== null) {
            $yanhh3dSources = $this->yanhh3d->getCachedEpisodeSources($activeEpisode->sourceUrl) ?? [];
        }

        $recommendations = $this->aggregator->getRecommendations($detail);
        $skipMovieId = HsSyncKeyHelper::skipMovieId($detail->providerId, $detail->settingsId);
        $bookmarkKey = HsSyncKeyHelper::bookmarkKey($detail->providerId, $detail->settingsId);
        $dubStatus = $activeEpisode?->dubStatus ?? ($activeServer?->dubStatus ?? 'vietsub');
        $historyStableKey = HsSyncKeyHelper::historyStableKey($detail->providerId, $detail->mediaId, $dubStatus);

        $watchContext = [
            'movie' => $detail->toArray(),
            'activeServerIndex' => $activeServerIndex,
            'activeEpisode' => $activeEpisode?->toArray(),
            'yanhh3dSources' => $yanhh3dSources,
            'skipMovieId' => $skipMovieId,
            'bookmarkKey' => $bookmarkKey,
            'historyStableKey' => $historyStableKey,
        ];

        return $this->renderPage(
            request: $request,
            view: 'pages.watch',
            data: [
                'movie' => $detail,
                'activeServerIndex' => $activeServerIndex,
                'activeServer' => $activeServer,
                'activeEpisode' => $activeEpisode,
                'yanhh3dSources' => $yanhh3dSources,
                'recommendations' => $recommendations,
                'watchContext' => $watchContext,
            ],
            title: 'Xem phim '.$detail->title.($activeEpisode !== null ? ' - '.$activeEpisode->name : ''),
            pageKey: 'watch',
        );
    }

    public function sources(Request $request, string $provider, string $slug): JsonResponse
    {
        $detail = $this->aggregator->getDetailWithMergedServers($provider, $slug);
        if ($detail === null) {
            return response()->json(['message' => 'Không tìm thấy phim'], 404);
        }

        $serverIdx = max(0, (int) $request->query('sv', '0'));
        $server = $detail->servers[$serverIdx] ?? ($detail->servers[0] ?? null);
        $epSlug = trim((string) $request->query('ep', ''));
        $ep = $this->findEpisode($server, $epSlug);

        $yanhh3dSources = [];
        if ($detail->provider === 'yanhh3d' && $ep?->sourceUrl !== null) {
            $yanhh3dSources = $this->yanhh3d->resolveEpisodeSources($ep->sourceUrl);
        }

        return response()->json([
            'episode' => $ep?->toArray(),
            'serverIndex' => $serverIdx,
            'yanhh3dSources' => $yanhh3dSources,
        ]);
    }

    private function findEpisode(?ServerGroupDto $server, string $epSlug): ?EpisodeDto
    {
        if ($server === null || $server->episodes === []) {
            return null;
        }
        if ($epSlug !== '') {
            foreach ($server->episodes as $ep) {
                if ($ep->slug === $epSlug || $ep->id === $epSlug) {
                    return $ep;
                }
            }
        }

        return $server->episodes[0];
    }
}
