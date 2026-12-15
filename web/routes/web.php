<?php

declare(strict_types=1);

use App\Http\Controllers\AiDubProxyController;
use App\Http\Controllers\CatalogController;
use App\Http\Controllers\HomeController;
use App\Http\Controllers\LibraryController;
use App\Http\Controllers\MovieController;
use App\Http\Controllers\StreamProxyController;
use App\Http\Controllers\SyncController;
use App\Http\Controllers\WatchController;
use Illuminate\Support\Facades\Route;

Route::get('/', [HomeController::class, 'index'])->name('home');
Route::get('/phimhay', [HomeController::class, 'index'])->name('phimhay');

Route::get('/danh-sach/{type}', [CatalogController::class, 'list'])->name('catalog.list');
Route::get('/the-loai/{slug}', [CatalogController::class, 'category'])->name('catalog.category');
Route::get('/quoc-gia/{slug}', [CatalogController::class, 'country'])->name('catalog.country');
Route::get('/nam/{year}', [CatalogController::class, 'year'])->name('catalog.year');
Route::get('/loc-phim', [CatalogController::class, 'filter'])->name('catalog.filter');
Route::get('/tim-kiem', [CatalogController::class, 'filter'])->name('catalog.search');

Route::get('/phim/{provider}/{slug}', [MovieController::class, 'show'])->name('movie.detail');
Route::get('/xem-phim/{provider}/{slug}', [WatchController::class, 'show'])->name('movie.watch');
Route::get('/tu-phim', [LibraryController::class, 'index'])->name('library');

Route::prefix('api')->group(function (): void {
    Route::get('/search/suggest', [CatalogController::class, 'suggest'])->name('api.search.suggest');
    Route::get('/watch/{provider}/{slug}/sources', [WatchController::class, 'sources'])->name('api.watch.sources');
    Route::get('/stream/hls.m3u8', [StreamProxyController::class, 'hlsPlaylist'])->name('api.stream.hls');
    Route::get('/stream/seg.ts', [StreamProxyController::class, 'hlsSegment'])->name('api.stream.seg');
    Route::get('/stream/yanhh3d/resolve', [StreamProxyController::class, 'resolveYanHH3D'])->name('api.stream.yanhh3d');
    Route::get('/aidub/resolve-playlist', [StreamProxyController::class, 'resolveAiPlaylist'])->name('api.aidub.playlist');
    Route::get('/aidub/config', [AiDubProxyController::class, 'config'])->name('api.aidub.config');
    Route::post('/aidub/session', [AiDubProxyController::class, 'createSession'])->name('api.aidub.session');
    Route::get('/aidub/segments', [AiDubProxyController::class, 'segments'])->name('api.aidub.segments');
    Route::post('/aidub/heartbeat', [AiDubProxyController::class, 'heartbeat'])->name('api.aidub.heartbeat');
    Route::post('/aidub/cancel', [AiDubProxyController::class, 'cancel'])->name('api.aidub.cancel');
    Route::post('/aidub/hls-playlist', [AiDubProxyController::class, 'relayHlsPlaylist'])->name('api.aidub.hls_playlist');
    Route::post('/aidub/hls-relay', [AiDubProxyController::class, 'relayHlsBatch'])->name('api.aidub.hls_relay');
    Route::post('/aidub/audio-relay', [AiDubProxyController::class, 'relayAudioSlice'])->name('api.aidub.audio_relay');
    Route::get('/aidub/audio', [AiDubProxyController::class, 'audio'])->name('api.aidub.audio');
    Route::get('/aidub/find-hls-fallback', [AiDubProxyController::class, 'findHlsFallback'])->name('api.aidub.fallback');

    Route::post('/hs-sync', [SyncController::class, 'sync'])->name('api.hs.sync');
    Route::post('/hs-pairing/approve', [SyncController::class, 'approvePairing'])->name('api.hs.pairing');
    Route::post('/hs-auth/email', [SyncController::class, 'emailAuth'])->name('api.hs.auth.email');
    Route::get('/hs-skip/community', [SyncController::class, 'communitySkip'])->name('api.hs.skip.community');
});
