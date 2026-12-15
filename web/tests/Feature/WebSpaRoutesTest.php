<?php

declare(strict_types=1);

namespace Tests\Feature;

use App\Services\Stream\HlsUrlSigner;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\Http;
use Tests\TestCase;

final class WebSpaRoutesTest extends TestCase
{
    protected function setUp(): void
    {
        parent::setUp();
        config(['cache.default' => 'file']);
        Cache::flush();
    }

    public function test_home_route_renders_full_html_and_spa_json_without_vite(): void
    {
        Http::fake([
            '*phimapi.com/danh-sach*' => Http::response([
                'items' => [[
                    'name' => 'Tiên Nghịch',
                    'origin_name' => 'Renegade Immortal',
                    'slug' => 'tien-nghich',
                    'poster_url' => 'sample.jpg',
                    'thumb_url' => 'sample-thumb.jpg',
                    'year' => 2025,
                    'quality' => '4K',
                    'episode_current' => 'Tập 100',
                    'lang' => 'Vietsub',
                    'type' => 'hoathinh',
                ]],
                'pagination' => ['currentPage' => 1, 'totalPages' => 1],
            ], 200),
            '*phimapi.com/v1/api/danh-sach*' => Http::response([
                'data' => [
                    'items' => [[
                        'name' => 'Tiên Nghịch',
                        'origin_name' => 'Renegade Immortal',
                        'slug' => 'tien-nghich',
                        'poster_url' => 'sample.jpg',
                        'thumb_url' => 'sample-thumb.jpg',
                        'year' => 2025,
                        'quality' => '4K',
                        'episode_current' => 'Tập 100',
                        'lang' => 'Vietsub',
                        'type' => 'hoathinh',
                    ]],
                    'params' => ['pagination' => ['currentPage' => 1, 'totalPages' => 1]],
                ],
            ], 200),
            '*phimapi.com/v1/api/phim/*' => Http::response([
                'movie' => [
                    '_id' => 'tien-nghich-id',
                    'name' => 'Tiên Nghịch',
                    'origin_name' => 'Renegade Immortal',
                    'slug' => 'tien-nghich',
                    'content' => 'Hành trình tu tiên.',
                    'poster_url' => 'https://phimimg.com/sample.jpg',
                    'thumb_url' => 'https://phimimg.com/sample-thumb.jpg',
                    'year' => 2025,
                    'quality' => '4K',
                    'episode_current' => 'Tập 100',
                    'type' => 'hoathinh',
                    'episodes' => [[
                        'server_name' => 'Vietsub #1',
                        'server_data' => [[
                            'name' => 'Tập 1',
                            'slug' => 'tap-1',
                            'link_m3u8' => 'https://cdn.example/index.m3u8',
                            'link_embed' => 'https://embed.example/1',
                        ]],
                    ]],
                ],
            ], 200),
            '*' => Http::response([], 200),
        ]);

        $full = $this->get('/phimhay');
        $full->assertOk();
        $full->assertSee('HS Stream');
        $full->assertSee('Tiên Nghịch');
        $full->assertDontSee('@vite');

        // Second hit must rehydrate plain-array file cache cleanly even with serializable_classes=false
        $warmSpaHome = $this->get('/phimhay', ['X-HS-SPA' => '1']);
        $warmSpaHome->assertOk();
        $warmSpaHome->assertJsonStructure(['title', 'page', 'html']);
        $warmSpaHome->assertJsonPath('page', 'home');

        $spa = $this->get('/danh-sach/phim-bo', ['X-HS-SPA' => '1']);
        $spa->assertOk();
        $spa->assertJsonStructure(['title', 'page', 'html']);
        $spa->assertJsonPath('page', 'catalog');
    }

    public function test_hls_proxy_rejects_unsigned_or_private_urls(): void
    {
        $resUnsigned = $this->get('/api/stream/hls.m3u8?u=https://example.com/a.m3u8&sig=bad');
        $resUnsigned->assertStatus(403);

        $resPrivate = $this->get('/api/stream/hls.m3u8?u=http://127.0.0.1/secret.m3u8&sig=bad');
        $resPrivate->assertStatus(403);

        $segUnsigned = $this->get('/api/stream/seg.ts?u=https://example.com/seg1.png&sig=bad');
        $segUnsigned->assertStatus(403);

        $aiUnsigned = $this->get('/api/aidub/resolve-playlist?stream=https://example.com/a.m3u8');
        $aiUnsigned->assertStatus(403);
    }

    public function test_library_page_loads_with_tab_containers_and_hs_logo_assets(): void
    {
        $res = $this->get('/tu-phim');
        $res->assertOk();
        $res->assertSee('Tủ Phim');
        $res->assertSee('data-tab-container', false);
        $res->assertSee('id="lib-history" class="hs-tab-pane is-active"', false);
        $res->assertSee('assets/images/hs-logo.png', false);
        $res->assertSee('assets/images/favicon.png', false);

        $this->assertFileExists(public_path('assets/images/hs-logo.png'));
        $this->assertFileExists(public_path('assets/images/favicon.png'));
        $this->assertFileExists(public_path('favicon.ico'));
    }

    public function test_catalog_pagination_uses_28_items_per_page(): void
    {
        $makeItems = static function (int $start, int $count): array {
            $out = [];
            for ($i = 0; $i < $count; $i++) {
                $idx = $start + $i;
                $out[] = [
                    'name' => "Phim {$idx}",
                    'origin_name' => "Movie {$idx}",
                    'slug' => "phim-{$idx}",
                    'poster_url' => "poster-{$idx}.jpg",
                    'thumb_url' => "thumb-{$idx}.jpg",
                    'year' => 2026,
                    'quality' => 'HD',
                    'episode_current' => 'Tập 1',
                    'lang' => 'Vietsub',
                    'type' => 'series',
                ];
            }

            return $out;
        };

        Http::fake([
            '*phimapi.com/v1/api/danh-sach*' => Http::response([
                'data' => [
                    'items' => $makeItems(1, 28),
                    'params' => ['pagination' => ['currentPage' => 1, 'totalPages' => 10]],
                ],
            ], 200),
            '*' => Http::response([], 200),
        ]);

        $res = $this->get('/danh-sach/phim-bo');
        $res->assertOk();
        $res->assertSee('Phim 28');
        $this->assertSame(28, substr_count($res->getContent(), 'class="hs-movie-card"'));
    }

    public function test_grouped_search_and_suggest_return_all_provider_groups(): void
    {
        Http::fake([
            '*phimapi.com/v1/api/tim-kiem*' => Http::response([
                'data' => [
                    'items' => [[
                        'name' => 'Tiên Nghịch KK',
                        'origin_name' => 'Renegade KK',
                        'slug' => 'tien-nghich-kk',
                        'poster_url' => 'a.jpg',
                        'thumb_url' => 'a.jpg',
                        'year' => 2025,
                    ]],
                    'params' => ['pagination' => ['currentPage' => 1, 'totalPages' => 1]],
                ],
            ], 200),
            '*phim.nguonc.com/api/films/search*' => Http::response([
                'items' => [[
                    'name' => 'Tiên Nghịch NguonC',
                    'original_name' => 'Renegade NC',
                    'slug' => 'tien-nghich-nc',
                    'thumb_url' => 'b.jpg',
                    'poster_url' => 'b.jpg',
                    'year' => 2025,
                ]],
                'paginate' => ['current_page' => 1, 'total_page' => 1],
            ], 200),
            '*yanhh3d*' => Http::response('<html><body></body></html>', 200),
            '*' => Http::response([], 200),
        ]);

        $suggest = $this->get('/api/search/suggest?q=tien');
        $suggest->assertOk();
        $suggest->assertJsonStructure([
            'groups' => [
                ['provider', 'label', 'searchUrl', 'items'],
            ],
            'items',
        ]);
        $suggest->assertJsonPath('groups.0.provider', 'kkphim');
        $suggest->assertJsonPath('groups.0.items.0.slug', 'tien-nghich-kk');
        $suggest->assertJsonPath('groups.1.provider', 'nguonc');
        $suggest->assertJsonPath('groups.1.items.0.slug', 'tien-nghich-nc');

        $searchPage = $this->get('/tim-kiem?q=tien');
        $searchPage->assertOk();
        $searchPage->assertSee('Tất cả nguồn (2)');
        $searchPage->assertSee('Kho KKPHIM (HLS Sạch QC)');
        $searchPage->assertSee('Kho NGUỒN C (Gộp HLS)');
        $searchPage->assertSee('Tiên Nghịch KK');
        $searchPage->assertSee('Tiên Nghịch NguonC');
    }

    public function test_hls_js_loads_before_player_js_and_aidub_proxy_endpoints_work(): void
    {
        $page = $this->get('/tu-phim');
        $page->assertOk();
        $html = $page->getContent();
        $hlsPos = strpos($html, 'hls.min.js');
        $playerPos = strpos($html, 'assets/js/player.js');
        $this->assertNotFalse($hlsPos);
        $this->assertNotFalse($playerPos);
        $this->assertLessThan($playerPos, $hlsPos, 'hls.min.js must load before player.js');

        Http::fake([
            '*hf.space/api/config*' => Http::response([
                'voices' => [
                    ['id' => 'vieneu_thucdoan', 'label' => 'Thục Đoan', 'description' => 'Miền Nam', 'gender' => 'female', 'provider' => 'vieneu_onnx', 'isBuiltin' => true],
                    ['id' => 'piper_ngochuyen', 'label' => 'Ngọc Huyền Pro', 'description' => 'Piper', 'gender' => 'female', 'provider' => 'piper_onnx', 'isBuiltin' => true],
                ],
                'defaults' => ['selectedVoice' => 'vieneu_thucdoan'],
            ], 200),
            '*cdn.example.com/master.m3u8' => Http::response("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720\n720p/index.m3u8\n", 200),
            '*cdn.example.com/720p/index.m3u8' => Http::response("#EXTM3U\n#EXTINF:5.0,\nseg0.ts\n#EXT-X-ENDLIST\n", 200),
            '*hf.space/api/watch/sessions' => Http::response([
                'sessionId' => 's_mock_123',
                'token' => 'tok_abc',
            ], 200),
            '*hf.space/api/watch/sessions/s_mock_123/segments*' => Http::response([
                'preparing' => false,
                'subtitles' => [
                    ['start' => 0.0, 'end' => 2.5, 'textVi' => 'Xin chào Anh Sơn', 'audioReady' => true, 'audioUrl' => '/api/audio/sample.mp3'],
                ],
            ], 200),
            '*phimapi.com/v1/api/tim-kiem*' => Http::response([
                'data' => [
                    'items' => [[
                        'name' => 'Tiên Nghịch',
                        'origin_name' => 'Renegade Immortal',
                        'slug' => 'tien-nghich',
                        'year' => 2025,
                    ]],
                ],
            ], 200),
            '*phimapi.com/v1/api/phim/tien-nghich*' => Http::response([
                'movie' => [
                    '_id' => 'tn1',
                    'name' => 'Tiên Nghịch',
                    'origin_name' => 'Renegade Immortal',
                    'slug' => 'tien-nghich',
                    'year' => 2025,
                    'type' => 'hoathinh',
                    'episodes' => [[
                        'server_name' => 'Vietsub #1',
                        'server_data' => [[
                            'name' => 'Tập 1',
                            'slug' => 'tap-1',
                            'link_m3u8' => 'https://cdn.example.com/master.m3u8',
                            'link_embed' => 'https://embed.example/1',
                        ]],
                    ]],
                ],
            ], 200),
            '*' => Http::response([], 200),
        ]);

        $cfg = $this->get('/api/aidub/config');
        $cfg->assertOk()
            ->assertJsonPath('ok', true)
            ->assertJsonPath('upstreamReachable', true)
            ->assertJsonPath('voices.0.id', 'vieneu_thucdoan');

        $signer = app(HlsUrlSigner::class);
        $signedStream = $signer->signUrl('https://cdn.example.com/master.m3u8', 'https://www.kkphim.com/', false);

        $sess = $this->postJson('/api/aidub/session', [
            'platform' => 'kkphim',
            'bvid' => 'kk_tien-nghich',
            'cid' => 'tap-1',
            'page' => 1,
            'title' => 'Tiên Nghịch - Tập 1',
            'streamUrl' => $signedStream,
            'sourceMode' => 'auto',
            'voice' => 'vieneu_thucdoan',
        ]);
        $sess->assertOk()
            ->assertJsonPath('sessionId', 's_mock_123')
            ->assertJsonPath('token', 'tok_abc');

        $segs = $this->withHeaders(['X-Session-Token' => 'tok_abc'])
            ->get('/api/aidub/segments?sessionId=s_mock_123&from=0');
        $segs->assertOk()
            ->assertJsonPath('subtitles.0.textVi', 'Xin chào Anh Sơn');

        $fallback = $this->get('/api/aidub/find-hls-fallback?title='.urlencode('Tiên Nghịch').'&year=2025&ep=1');
        $fallback->assertOk()
            ->assertJsonPath('found', true)
            ->assertJsonPath('provider', 'kkphim');
    }

    public function test_aidub_hls_relay_strips_disguised_png_header_and_forwards_batch(): void
    {
        $tsPacket = 'G'.str_repeat("\x11", 187);
        $validTsStream = $tsPacket.$tsPacket.$tsPacket;
        $disguisedPng = "\x89PNG\r\n\x1a\n".str_repeat("\x00", 120).$validTsStream;

        Http::fake([
            '*cdn.example.com/seg0.png' => Http::response($disguisedPng, 200),
            '*hf.space/api/watch/sessions/s_relay_1/hls-relay*' => Http::response([
                'ok' => true,
                'batchKey' => '0:0',
                'hlsRelay' => ['mode' => 'segments', 'batches' => []],
            ], 200),
            '*' => Http::response([], 200),
        ]);

        $res = $this->withHeaders(['X-Session-Token' => 'tok_relay'])
            ->postJson('/api/aidub/hls-relay', [
                'sessionId' => 's_relay_1',
                'batch' => [
                    'batchKey' => '0:0',
                    'urls' => ['https://cdn.example.com/seg0.png'],
                    'referer' => 'https://yanhh3d.you/',
                ],
            ]);

        $res->assertOk()
            ->assertJsonPath('ok', true)
            ->assertJsonPath('batchKey', '0:0');

        Http::assertSent(static function ($request) use ($validTsStream): bool {
            return str_contains($request->url(), '/hls-relay')
                && $request->body() === $validTsStream;
        });
    }

    public function test_firebase_sdk_loads_before_auth_sync_and_email_auth_fallback_works(): void
    {
        $page = $this->get('/tu-phim');
        $page->assertOk();
        $html = $page->getContent();
        $fbAppPos = strpos($html, 'firebase-app-compat.js');
        $fbAuthPos = strpos($html, 'firebase-auth-compat.js');
        $authSyncPos = strpos($html, 'assets/js/auth-sync.js');
        $this->assertNotFalse($fbAppPos);
        $this->assertNotFalse($fbAuthPos);
        $this->assertNotFalse($authSyncPos);
        $this->assertLessThan($authSyncPos, $fbAppPos, 'firebase-app-compat.js must load before auth-sync.js');
        $this->assertLessThan($authSyncPos, $fbAuthPos, 'firebase-auth-compat.js must load before auth-sync.js');
        $page->assertSee('id="hs-forgot-pass-btn"', false);

        Http::fake([
            '*identitytoolkit.googleapis.com/v1/accounts:signInWithPassword*' => Http::sequence()
                ->push([
                    'localId' => 'uid_son_123',
                    'email' => 'anhson@example.com',
                    'displayName' => 'Anh Sơn',
                    'idToken' => str_repeat('a', 120),
                    'refreshToken' => 'ref_123',
                    'expiresIn' => '3600',
                ], 200)
                ->push([
                    'error' => ['code' => 400, 'message' => 'INVALID_LOGIN_CREDENTIALS'],
                ], 400),
            '*identitytoolkit.googleapis.com/v1/accounts:sendOobCode*' => Http::response([
                'email' => 'anhson@example.com',
            ], 200),
            '*' => Http::response([], 200),
        ]);

        $okLogin = $this->postJson('/api/hs-auth/email', [
            'mode' => 'login',
            'email' => 'anhson@example.com',
            'password' => 'secret123',
        ]);
        $okLogin->assertOk()
            ->assertJsonPath('uid', 'uid_son_123')
            ->assertJsonPath('email', 'anhson@example.com');

        $badLogin = $this->postJson('/api/hs-auth/email', [
            'mode' => 'login',
            'email' => 'anhson@example.com',
            'password' => 'wrongpass',
        ]);
        $badLogin->assertStatus(400)
            ->assertJsonPath('message', 'Email hoặc mật khẩu không đúng');

        $reset = $this->postJson('/api/hs-auth/email', [
            'mode' => 'reset',
            'email' => 'anhson@example.com',
        ]);
        $reset->assertOk()
            ->assertJsonPath('ok', true);
    }
}
