<?php

declare(strict_types=1);

namespace App\Http\Controllers;

use App\DTO\EpisodeDto;
use App\DTO\MovieDetailDto;
use App\DTO\SearchFilterDto;
use App\Services\Providers\KKPhimProviderService;
use App\Services\Providers\YanHH3DPlaybackHelper;
use App\Services\Providers\YanHH3DProviderService;
use App\Services\Stream\HlsUrlSigner;
use App\Services\Stream\KKPhimHlsSanitizer;
use App\Support\HsSyncKeyHelper;
use Illuminate\Http\Client\Pool;
use Illuminate\Http\Client\Response as ClientResponse;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\Http;
use Throwable;

final class AiDubProxyController extends Controller
{
    /**
     * Built-in voice fallbacks synchronized with HsAiDefaultVoices in Android app.
     *
     * @var array<int, array<string, mixed>>
     */
    private const BUILTIN_VOICES = [
        ['id' => 'vieneu_thucdoan', 'label' => 'Thục Đoan (Miền Nam)', 'description' => 'Nữ miền Nam - VieNeu - Kể chuyện truyền cảm (Mặc định)', 'gender' => 'female', 'isBuiltin' => true, 'provider' => 'vieneu_onnx'],
        ['id' => 'piper_ngochuyen', 'label' => 'Ngọc Huyền Pro (Siêu tốc)', 'description' => 'Nữ - Piper - Nhẹ nhàng, review phim & đọc truyện', 'gender' => 'female', 'isBuiltin' => true, 'provider' => 'piper_onnx'],
        ['id' => 'ngochuyen', 'label' => 'Ngọc Huyền', 'description' => 'Nữ dịu dàng, truyền cảm (Edge TTS)', 'gender' => 'female', 'isBuiltin' => true, 'provider' => 'edge_tts'],
        ['id' => 'anhkhoi', 'label' => 'Anh Khôi', 'description' => 'Nam miền Bắc - Sáng rõ, trẻ trung', 'gender' => 'male', 'isBuiltin' => true, 'provider' => 'edge_tts'],
        ['id' => 'piper_ngocngan', 'label' => 'Nguyễn Ngọc Ngạn (Siêu tốc)', 'description' => 'Nam - Piper - Đọc truyện kinh dị, kể chuyện truyền cảm', 'gender' => 'male', 'isBuiltin' => true, 'provider' => 'piper_onnx'],
        ['id' => 'piper_minhkhang', 'label' => 'Minh Khang (Siêu tốc)', 'description' => 'Nam - Piper - Tự nhiên, thuyết minh phim tài liệu', 'gender' => 'male', 'isBuiltin' => true, 'provider' => 'piper_onnx'],
        ['id' => 'piper_manhdung', 'label' => 'Mạnh Dũng (Siêu tốc)', 'description' => 'Nam - Piper - Mạnh mẽ, phim hành động & kiếm hiệp', 'gender' => 'male', 'isBuiltin' => true, 'provider' => 'piper_onnx'],
        ['id' => 'vieneu_thuydung', 'label' => 'Thùy Dung (Miền Nam)', 'description' => 'Nữ miền Nam - VieNeu - Phong cách tin tức', 'gender' => 'female', 'isBuiltin' => true, 'provider' => 'vieneu_onnx'],
        ['id' => 'vieneu_trucly', 'label' => 'Trúc Ly (Miền Bắc)', 'description' => 'Nữ miền Bắc - VieNeu - Phong cách tự nhiên', 'gender' => 'female', 'isBuiltin' => true, 'provider' => 'vieneu_onnx'],
        ['id' => 'clone_c2fbbcdf', 'label' => 'Khang', 'description' => 'Giọng Nam Clone mặc định', 'gender' => 'male', 'isBuiltin' => false, 'provider' => 'local_gpu_f5'],
        ['id' => 'clone_f1de6509', 'label' => 'Miu', 'description' => 'Giọng Nữ Clone mặc định', 'gender' => 'female', 'isBuiltin' => false, 'provider' => 'local_gpu_f5'],
    ];

    public function __construct(
        private readonly HlsUrlSigner $signer,
        private readonly KKPhimHlsSanitizer $sanitizer,
        private readonly KKPhimProviderService $kkphim,
        private readonly YanHH3DProviderService $yanhh3d,
    ) {}

    public function config(Request $request): JsonResponse
    {
        $serverUrl = $this->resolveSafeServerUrl((string) $request->query('server', ''));
        $defaultVoice = (string) config('hsstream.aidub.default_voice', 'vieneu_thucdoan');
        $cacheKey = 'hs:aidub:config:v1:'.md5($serverUrl);

        $cached = Cache::get($cacheKey);
        if (is_array($cached) && ! empty($cached['voices'])) {
            return response()->json($cached);
        }

        $upstreamReachable = false;
        $voices = self::BUILTIN_VOICES;

        try {
            $resp = Http::connectTimeout(5)->timeout(12)->acceptJson()->get("{$serverUrl}/api/config");
            if ($resp->successful()) {
                $json = $resp->json();
                if (is_array($json)) {
                    $upstreamReachable = true;
                    $rawVoices = is_array($json['voices'] ?? null) ? $json['voices'] : [];
                    $parsed = [];
                    foreach ($rawVoices as $v) {
                        if (! is_array($v)) {
                            continue;
                        }
                        $id = trim((string) ($v['id'] ?? ''));
                        if ($id === '' || strcasecmp($id, 'auto_multi') === 0) {
                            continue;
                        }
                        $parsed[] = [
                            'id' => $id,
                            'label' => trim((string) ($v['label'] ?? $id)) ?: $id,
                            'description' => trim((string) ($v['description'] ?? '')),
                            'gender' => trim((string) ($v['gender'] ?? '')),
                            'provider' => trim((string) ($v['provider'] ?? '')),
                            'isBuiltin' => (bool) ($v['isBuiltin'] ?? false),
                        ];
                    }
                    if ($parsed !== []) {
                        $voices = $parsed;
                    }
                    $upDefault = trim((string) ($json['defaults']['selectedVoice'] ?? ''));
                    if ($upDefault !== '' && strcasecmp($upDefault, 'auto_multi') !== 0) {
                        $defaultVoice = $upDefault;
                    }
                }
            }
        } catch (Throwable) {
            // Fall back to built-in voice list
        }

        $payload = [
            'ok' => true,
            'upstreamReachable' => $upstreamReachable,
            'serverUrl' => $serverUrl,
            'defaultVoiceId' => $defaultVoice,
            'voices' => $voices,
        ];

        if ($upstreamReachable) {
            Cache::put($cacheKey, $payload, 300);
        }

        return response()->json($payload);
    }

    public function createSession(Request $request): JsonResponse
    {
        $serverUrl = $this->resolveSafeServerUrl((string) $request->input('serverUrl', ''));
        $rawStreamUrl = trim((string) $request->input('streamUrl', ''));

        $payload = [
            'platform' => trim((string) $request->input('platform', 'kkphim')) ?: 'kkphim',
            'bvid' => trim((string) $request->input('bvid', 'kk_movie')) ?: 'kk_movie',
            'cid' => trim((string) $request->input('cid', 'tap-1')) ?: 'tap-1',
            'page' => max(1, (int) $request->input('page', 1)),
            'title' => trim((string) $request->input('title', 'HS Stream')) ?: 'HS Stream',
            'sourceMode' => trim((string) $request->input('sourceMode', 'auto')) ?: 'auto',
            'voice' => trim((string) $request->input('voice', config('hsstream.aidub.default_voice', 'vieneu_thucdoan'))),
            'emotionMode' => trim((string) $request->input('emotionMode', 'off')) ?: 'off',
            'enableAsr' => (bool) $request->input('enableAsr', true),
            'duration' => max(0.0, (float) $request->input('duration', 0)),
            'initialFrom' => max(0.0, (float) $request->input('initialFrom', 0)),
            'forceRefresh' => (bool) $request->input('forceRefresh', false),
        ];

        $inlineCues = $request->input('inlineCues');
        if (is_array($inlineCues) && $inlineCues !== []) {
            $payload['inlineCues'] = $inlineCues;
        }

        $publicUrl = trim((string) $request->input('publicUrl', ''));
        $hlsResolved = $this->resolveSanitizedPlaylistData($rawStreamUrl);
        if ($hlsResolved !== null) {
            $payload['videoUrl'] = $hlsResolved['playlistUrl'];
            $payload['hlsPlaylistUrl'] = $hlsResolved['playlistUrl'];
            $payload['hlsPlaylistText'] = $hlsResolved['playlistText'];
            if ($hlsResolved['referer'] !== '') {
                $payload['streamReferer'] = $hlsResolved['referer'];
                $payload['url'] = $publicUrl !== '' ? $publicUrl : $hlsResolved['referer'];
            } else {
                $payload['url'] = $publicUrl !== '' ? $publicUrl : $hlsResolved['playlistUrl'];
            }
        } elseif ($rawStreamUrl !== '' && $this->signer->isSafePublicUrl($rawStreamUrl)) {
            $payload['videoUrl'] = $rawStreamUrl;
            $payload['url'] = $publicUrl !== '' ? $publicUrl : $rawStreamUrl;
        } elseif ($publicUrl !== '' && $this->signer->isSafePublicUrl($publicUrl)) {
            $payload['url'] = $publicUrl;
        } else {
            $payload['url'] = 'https://phimapi.com/';
        }

        try {
            $resp = Http::connectTimeout(8)
                ->timeout(35)
                ->retry(2, 600, throw: false)
                ->acceptJson()
                ->post("{$serverUrl}/api/watch/sessions", $payload);

            $data = $resp->json();
            if (! $resp->successful() || ! is_array($data) || empty($data['sessionId'])) {
                $upstreamMsg = is_array($data) ? (string) ($data['error'] ?? $data['message'] ?? $data['detail'] ?? '') : '';

                return response()->json([
                    'message' => $upstreamMsg !== '' ? "Suri AI báo lỗi: {$upstreamMsg}" : "Server Suri AI phản hồi HTTP {$resp->status()}",
                ], $resp->status() >= 400 ? $resp->status() : 502);
            }

            $data['serverUrl'] = $serverUrl;

            return response()->json($data);
        } catch (Throwable $e) {
            return response()->json([
                'message' => 'Không kết nối được server Suri AI trên Hugging Face ('.$e->getMessage().')',
            ], 502);
        }
    }

    public function segments(Request $request): JsonResponse
    {
        $sessionId = trim((string) $request->query('sessionId', ''));
        $token = trim((string) ($request->header('X-Session-Token') ?: $request->query('token', '')));
        if ($sessionId === '' || $token === '') {
            return response()->json(['message' => 'Thiếu sessionId hoặc token'], 400);
        }

        $serverUrl = $this->resolveSafeServerUrl((string) $request->query('server', ''));
        $query = array_filter([
            'from' => $request->query('from', '0'),
            'fromTime' => $request->query('fromTime', '0'),
            'voice' => $request->query('voice', config('hsstream.aidub.default_voice', 'vieneu_thucdoan')),
            'emotionMode' => $request->query('emotionMode', 'off'),
            'targetSeconds' => $request->query('targetSeconds', '120'),
            'includeAudio' => $request->query('includeAudio', 'true'),
            'priority' => $request->query('priority', '1'),
            'progressive' => $request->query('progressive', 'true'),
        ], static fn ($v): bool => $v !== null && $v !== '');

        try {
            $resp = Http::connectTimeout(5)
                ->timeout(20)
                ->acceptJson()
                ->withHeaders(['X-Session-Token' => $token])
                ->get("{$serverUrl}/api/watch/sessions/".rawurlencode($sessionId).'/segments', $query);

            $data = $resp->json();
            if (! $resp->successful() || ! is_array($data)) {
                return response()->json(['message' => 'Lỗi lấy phụ đề/audio từ Suri AI'], $resp->status() >= 400 ? $resp->status() : 502);
            }

            return response()->json($data);
        } catch (Throwable) {
            return response()->json(['message' => 'Kết nối Suri AI gián đoạn'], 502);
        }
    }

    public function heartbeat(Request $request): JsonResponse
    {
        return $this->proxySessionAction($request, 'heartbeat');
    }

    public function cancel(Request $request): JsonResponse
    {
        return $this->proxySessionAction($request, 'asr/cancel');
    }

    public function relayHlsPlaylist(Request $request): JsonResponse
    {
        $sessionId = trim((string) $request->input('sessionId', ''));
        $token = trim((string) ($request->header('X-Session-Token') ?: $request->input('token', '')));
        $m3u8Url = trim((string) $request->input('m3u8Url', ''));
        $referer = trim((string) $request->input('referer', ''));
        if ($sessionId === '' || $token === '' || ! $this->signer->isSafePublicUrl($m3u8Url)) {
            return response()->json(['message' => 'Thông số hls-playlist không hợp lệ'], 400);
        }

        $serverUrl = $this->resolveSafeServerUrl((string) $request->input('serverUrl', ''));

        try {
            $headers = $this->buildUpstreamHeaders($referer);
            $first = Http::connectTimeout(4)->timeout(12)->withHeaders($headers)->get($m3u8Url);
            if (! $first->successful()) {
                return response()->json(['message' => 'Không tải được playlist nguồn'], 502);
            }

            $variantUrl = (string) $first->effectiveUri() ?: $m3u8Url;
            $variantText = $first->body();
            if (str_contains($variantText, '#EXT-X-STREAM-INF')) {
                $best = $this->sanitizer->pickBestAiDubVariantUrl($variantText, $variantUrl);
                if ($best !== null && $this->signer->isSafePublicUrl($best)) {
                    $second = Http::connectTimeout(4)->timeout(12)->withHeaders($headers)->get($best);
                    if ($second->successful()) {
                        $variantUrl = (string) $second->effectiveUri() ?: $best;
                        $variantText = $second->body();
                    }
                }
            }

            $sanitized = $this->sanitizer->sanitizePlaylist($variantText, $variantUrl, $referer, false);
            $resp = Http::connectTimeout(6)
                ->timeout(20)
                ->acceptJson()
                ->withHeaders(['X-Session-Token' => $token])
                ->post("{$serverUrl}/api/watch/sessions/".rawurlencode($sessionId).'/hls-playlist', [
                    'playlistUrl' => $variantUrl,
                    'playlistText' => $sanitized,
                ]);

            $data = $resp->json();

            return response()->json(is_array($data) ? $data : ['ok' => $resp->successful()], $resp->successful() ? 200 : 502);
        } catch (Throwable) {
            return response()->json(['message' => 'Lỗi chuyển tiếp playlist HLS'], 502);
        }
    }

    public function relayHlsBatch(Request $request): JsonResponse
    {
        $sessionId = trim((string) $request->input('sessionId', ''));
        $token = trim((string) ($request->header('X-Session-Token') ?: $request->input('token', '')));
        $batch = $request->input('batch');
        if ($sessionId === '' || $token === '' || ! is_array($batch)) {
            return response()->json(['message' => 'Thiếu dữ liệu relay batch'], 400);
        }

        $batchKey = trim((string) ($batch['batchKey'] ?? ''));
        $rawUrls = is_array($batch['urls'] ?? null) && $batch['urls'] !== []
            ? $batch['urls']
            : array_column(is_array($batch['segments'] ?? null) ? $batch['segments'] : [], 'url');
        $urls = array_values(array_filter(array_map('strval', $rawUrls), static fn (string $u): bool => trim($u) !== ''));

        if ($batchKey === '' || $urls === [] || count($urls) > 15) {
            return response()->json(['message' => 'Batch segment không hợp lệ'], 400);
        }

        $referer = trim((string) ($batch['referer'] ?? ''));
        $initUrl = trim((string) ($batch['initUrl'] ?? ''));
        $initByteRange = trim((string) ($batch['initByteRange'] ?? ''));
        $keyMethod = strtoupper(trim((string) ($batch['key']['method'] ?? '')));
        $keyUri = trim((string) ($batch['key']['uri'] ?? ''));
        $keyIvHex = trim((string) ($batch['key']['iv'] ?? ''));
        $segIndices = is_array($batch['segIndices'] ?? null) ? array_values($batch['segIndices']) : [];

        foreach ($urls as $u) {
            if (! $this->signer->isSafePublicUrl($u)) {
                return response()->json(['message' => 'Segment URL bị chặn'], 403);
            }
        }
        if ($initUrl !== '' && ! $this->signer->isSafePublicUrl($initUrl)) {
            return response()->json(['message' => 'Init URL bị chặn'], 403);
        }
        if ($keyUri !== '' && ! $this->signer->isSafePublicUrl($keyUri)) {
            return response()->json(['message' => 'Key URL bị chặn'], 403);
        }

        $serverUrl = $this->resolveSafeServerUrl((string) $request->input('serverUrl', ''));
        $headers = $this->buildUpstreamHeaders($referer);

        try {
            $initBytes = '';
            if ($initUrl !== '') {
                $initHeaders = $headers;
                if ($initByteRange !== '') {
                    $initHeaders['Range'] = stripos($initByteRange, 'bytes=') === 0 ? $initByteRange : 'bytes='.$initByteRange;
                }
                $initResp = Http::connectTimeout(4)->timeout(15)->withHeaders($initHeaders)->get($initUrl);
                if ($initResp->successful()) {
                    $initBytes = $initResp->body();
                }
            }

            $aesKey = '';
            if ($keyMethod === 'AES-128' && $keyUri !== '') {
                $keyResp = Http::connectTimeout(4)->timeout(12)->withHeaders($headers)->get($keyUri);
                if ($keyResp->successful() && strlen($keyResp->body()) === 16) {
                    $aesKey = $keyResp->body();
                }
            }

            $responses = Http::pool(function (Pool $pool) use ($urls, $headers): void {
                foreach ($urls as $idx => $segUrl) {
                    $pool->as((string) $idx)
                        ->connectTimeout(4)
                        ->timeout(18)
                        ->withHeaders($headers)
                        ->get($segUrl);
                }
            });

            $chunks = [];
            if ($initBytes !== '') {
                $chunks[] = $initBytes;
            }
            $firstSeq = isset($segIndices[0]) ? (int) $segIndices[0] : 0;

            foreach ($urls as $idx => $segUrl) {
                $segResp = $responses[(string) $idx] ?? null;
                if (! $segResp instanceof ClientResponse || ! $segResp->successful() || $segResp->body() === '') {
                    return response()->json(['message' => "Không tải được segment #{$idx}"], 502);
                }
                $segBytes = $segResp->body();
                if ($aesKey !== '') {
                    $seqNo = isset($segIndices[$idx]) ? (int) $segIndices[$idx] : ($firstSeq + $idx);
                    $decrypted = $this->decryptAes128Segment($segBytes, $aesKey, $keyIvHex, $seqNo);
                    if ($decrypted !== null) {
                        $segBytes = $decrypted;
                    }
                }
                $offset = YanHH3DPlaybackHelper::findTsSyncOffset($segBytes);
                if ($offset > 0 && $offset < strlen($segBytes)) {
                    $segBytes = substr($segBytes, $offset);
                }
                $chunks[] = $segBytes;
            }

            $merged = implode('', $chunks);
            if ($merged === '') {
                return response()->json(['message' => 'Dữ liệu segment rỗng'], 502);
            }

            $uploadResp = Http::connectTimeout(8)
                ->timeout(45)
                ->acceptJson()
                ->withHeaders(['X-Session-Token' => $token])
                ->withBody($merged, 'application/octet-stream')
                ->post("{$serverUrl}/api/watch/sessions/".rawurlencode($sessionId).'/hls-relay?batchKey='.rawurlencode($batchKey));

            $data = $uploadResp->json();
            if (! $uploadResp->successful()) {
                return response()->json([
                    'message' => is_array($data) ? (string) ($data['error'] ?? $data['message'] ?? 'Upload hls-relay thất bại') : "Upload hls-relay HTTP {$uploadResp->status()}",
                ], 502);
            }

            return response()->json(is_array($data) ? $data : ['ok' => true, 'batchKey' => $batchKey]);
        } catch (Throwable $e) {
            return response()->json(['message' => 'Lỗi chuyển tiếp segment HLS ('.$e->getMessage().')'], 502);
        }
    }

    public function relayAudioSlice(Request $request): JsonResponse
    {
        $sessionId = trim((string) $request->input('sessionId', ''));
        $token = trim((string) ($request->header('X-Session-Token') ?: $request->input('token', '')));
        $mediaUrl = trim((string) $request->input('mediaUrl', ''));
        $referer = trim((string) $request->input('referer', ''));
        $stage = trim((string) $request->input('stage', '1')) ?: '1';
        $startByte = max(0, (int) $request->input('startByte', 0));
        $endByte = min($startByte + 2_000_000, max($startByte + 1024, (int) $request->input('endByte', 420_000)));

        if ($sessionId === '' || $token === '' || ! $this->signer->isSafePublicUrl($mediaUrl)) {
            return response()->json(['ok' => false, 'message' => 'Thông số audio-relay không hợp lệ'], 400);
        }

        $serverUrl = $this->resolveSafeServerUrl((string) $request->input('serverUrl', ''));
        $headers = $this->buildUpstreamHeaders($referer);
        $headers['Range'] = "bytes={$startByte}-{$endByte}";

        try {
            $sliceResp = Http::connectTimeout(5)->timeout(20)->withHeaders($headers)->get($mediaUrl);
            if (! $sliceResp->successful() || $sliceResp->body() === '') {
                return response()->json(['ok' => false], 502);
            }

            $upResp = Http::connectTimeout(6)
                ->timeout(30)
                ->acceptJson()
                ->withHeaders(['X-Session-Token' => $token])
                ->withBody($sliceResp->body(), 'application/octet-stream')
                ->post("{$serverUrl}/api/watch/sessions/".rawurlencode($sessionId).'/audio-relay?'.http_build_query([
                    'stage' => $stage,
                    'mimeType' => 'audio/mp4',
                    'offsetSec' => '0',
                ]));

            return response()->json(['ok' => $upResp->successful()]);
        } catch (Throwable) {
            return response()->json(['ok' => false], 502);
        }
    }

    private function decryptAes128Segment(string $cipherBytes, string $keyBytes, string $ivHex, int $seqNo): ?string
    {
        $cleanHex = preg_replace('/^0x/i', '', $ivHex) ?? '';
        if ($cleanHex !== '') {
            $padded = str_pad($cleanHex, 32, '0', STR_PAD_LEFT);
            $iv = @hex2bin(substr($padded, 0, 32));
        } else {
            $iv = pack('J2', 0, $seqNo);
        }
        if (! is_string($iv) || strlen($iv) !== 16) {
            return null;
        }

        $plain = openssl_decrypt($cipherBytes, 'aes-128-cbc', $keyBytes, OPENSSL_RAW_DATA, $iv);

        return is_string($plain) ? $plain : null;
    }

    public function audio(Request $request): Response
    {
        $serverUrl = $this->resolveSafeServerUrl((string) $request->query('server', ''));
        $rawPath = trim((string) $request->query('path', ''));
        if ($rawPath === '') {
            return response('Missing audio path', 400);
        }

        if (preg_match('#^https?://#i', $rawPath) === 1) {
            $audioUrl = $rawPath;
        } else {
            $audioUrl = $serverUrl.'/'.ltrim($rawPath, '/');
        }

        $serverHost = strtolower((string) parse_url($serverUrl, PHP_URL_HOST));
        $audioHost = strtolower((string) parse_url($audioUrl, PHP_URL_HOST));
        if ($serverHost === '' || $audioHost !== $serverHost || ! $this->signer->isSafePublicUrl($audioUrl)) {
            return response('Forbidden audio origin', 403);
        }

        try {
            $resp = Http::connectTimeout(5)->timeout(20)->get($audioUrl);
            if (! $resp->successful()) {
                return response('Audio upstream error', 502);
            }
            $contentType = trim((string) $resp->header('Content-Type')) ?: 'audio/mpeg';

            return response($resp->body(), 200, [
                'Content-Type' => $contentType,
                'Cache-Control' => 'public, max-age=3600',
            ]);
        } catch (Throwable) {
            return response('Failed to fetch audio', 502);
        }
    }

    public function findHlsFallback(Request $request): JsonResponse
    {
        $title = trim((string) $request->query('title', ''));
        $orig = trim((string) $request->query('orig', ''));
        $year = ($y = (int) $request->query('year', '0')) > 0 ? $y : null;
        $epParam = trim((string) $request->query('ep', '1'));
        $epNum = max(1, (int) preg_replace('/[^0-9]/', '', $epParam));

        if ($title === '' && $orig === '') {
            return response()->json(['found' => false]);
        }

        // 1. Prefer KKPHIM clean HLS mirror
        try {
            $slug = ($title !== '' ? $this->kkphim->findMatchingSlugByTitle($title, $year) : null)
                ?? ($orig !== '' ? $this->kkphim->findMatchingSlugByTitle($orig, $year) : null);

            if ($slug === null && $title !== '') {
                $searchRes = $this->kkphim->search(new SearchFilterDto(query: $title, provider: 'kkphim', page: 1));
                foreach ($searchRes->items as $card) {
                    if (HsSyncKeyHelper::titlesMatch($title, $card->title)
                        || ($orig !== '' && HsSyncKeyHelper::titlesMatch($orig, $card->originalTitle))) {
                        $slug = $card->slug;
                        break;
                    }
                }
            }

            if ($slug !== null && $slug !== '') {
                $detail = $this->kkphim->getDetail($slug);
                if ($detail !== null) {
                    $matchedEp = $this->matchEpisode($detail, $epNum, $epParam);
                    if ($matchedEp !== null && $matchedEp->streamUrl !== null && $matchedEp->streamUrl !== '') {
                        return response()->json([
                            'found' => true,
                            'provider' => 'kkphim',
                            'streamUrl' => $matchedEp->streamUrl,
                            'embedUrl' => $matchedEp->embedUrl ?? '',
                            'label' => 'HLS Sạch QC (KKPHIM)',
                        ]);
                    }
                }
            }
        } catch (Throwable) {
            // Try YANHH3D fallback below
        }

        // 2. Try YANHH3D mirror if movie exists there
        if ($title !== '') {
            try {
                $yanSearch = $this->yanhh3d->search($title, 1);
                $yanSlug = null;
                foreach ($yanSearch->items as $card) {
                    if (HsSyncKeyHelper::titlesMatch($title, $card->title)) {
                        $yanSlug = $card->slug;
                        break;
                    }
                }
                if ($yanSlug !== null) {
                    $detail = $this->yanhh3d->getDetail($yanSlug);
                    $matchedEp = $detail !== null ? $this->matchEpisode($detail, $epNum, $epParam) : null;
                    if ($matchedEp?->sourceUrl !== null && $matchedEp->sourceUrl !== '') {
                        $sources = $this->yanhh3d->resolveEpisodeSources($matchedEp->sourceUrl);
                        foreach ($sources as $src) {
                            if (($src['type'] ?? '') === 'm3u8' && ! empty($src['url'])) {
                                return response()->json([
                                    'found' => true,
                                    'provider' => 'yanhh3d',
                                    'streamUrl' => (string) $src['url'],
                                    'embedUrl' => (string) ($src['proxyUrl'] ?? ''),
                                    'label' => 'HLS '.($src['name'] ?? 'HD').' (YANHH3D)',
                                ]);
                            }
                        }
                    }
                }
            } catch (Throwable) {
                // Fall through to not found
            }
        }

        return response()->json(['found' => false]);
    }

    private function proxySessionAction(Request $request, string $action): JsonResponse
    {
        $sessionId = trim((string) $request->input('sessionId', ''));
        $token = trim((string) ($request->header('X-Session-Token') ?: $request->input('token', '')));
        if ($sessionId === '' || $token === '') {
            return response()->json(['ok' => false], 400);
        }

        $serverUrl = $this->resolveSafeServerUrl((string) $request->input('serverUrl', ''));

        try {
            $resp = Http::connectTimeout(4)
                ->timeout(10)
                ->withHeaders(['X-Session-Token' => $token])
                ->post("{$serverUrl}/api/watch/sessions/".rawurlencode($sessionId)."/{$action}", []);

            return response()->json(['ok' => $resp->successful()]);
        } catch (Throwable) {
            return response()->json(['ok' => false], 502);
        }
    }

    /**
     * @return ?array{playlistUrl: string, playlistText: string, referer: string}
     */
    private function resolveSanitizedPlaylistData(string $rawStreamUrl): ?array
    {
        if (! str_contains($rawStreamUrl, '/api/stream/hls.m3u8')) {
            return null;
        }

        $queryStr = (string) parse_url($rawStreamUrl, PHP_URL_QUERY);
        parse_str($queryStr, $qp);
        $u = trim((string) ($qp['u'] ?? ''));
        $r = trim((string) ($qp['r'] ?? ''));
        $seg = ((string) ($qp['seg'] ?? '0')) === '1';
        $sig = trim((string) ($qp['sig'] ?? ''));

        if (! $this->signer->verify($u, $r, $sig, $seg) || ! $this->signer->isSafePublicUrl($u)) {
            return null;
        }

        try {
            $headers = $this->buildUpstreamHeaders($r);
            $first = Http::timeout(12)->withHeaders($headers)->get($u);
            if (! $first->successful()) {
                return null;
            }

            $variantUrl = (string) $first->effectiveUri() ?: $u;
            $variantText = $first->body();

            if (str_contains($variantText, '#EXT-X-STREAM-INF')) {
                $best = $this->sanitizer->pickBestAiDubVariantUrl($variantText, $variantUrl);
                if ($best !== null && $this->signer->isSafePublicUrl($best)) {
                    $second = Http::timeout(12)->withHeaders($headers)->get($best);
                    if ($second->successful()) {
                        $variantUrl = (string) $second->effectiveUri() ?: $best;
                        $variantText = $second->body();
                    }
                }
            }

            $sanitized = $this->sanitizer->sanitizePlaylist($variantText, $variantUrl, $r, false);

            return [
                'playlistUrl' => $variantUrl,
                'playlistText' => $sanitized,
                'referer' => $r,
            ];
        } catch (Throwable) {
            return null;
        }
    }

    private function matchEpisode(MovieDetailDto $detail, int $epNum, string $epSlug): ?EpisodeDto
    {
        foreach ($detail->servers as $sv) {
            if ($sv->isDirectHls) {
                foreach ($sv->episodes as $ep) {
                    if ($ep->number === $epNum || ($epSlug !== '' && $ep->slug === $epSlug)) {
                        return $ep;
                    }
                }
            }
        }

        foreach ($detail->servers as $sv) {
            foreach ($sv->episodes as $ep) {
                if ($ep->number === $epNum || ($epSlug !== '' && $ep->slug === $epSlug)) {
                    return $ep;
                }
            }
        }

        return $detail->servers[0]->episodes[0] ?? null;
    }

    private function resolveSafeServerUrl(?string $raw): string
    {
        $default = rtrim((string) config('hsstream.aidub.default_server_url', 'https://kenysmiles-hstranslator-narration.hf.space'), '/');
        $clean = rtrim(trim((string) $raw), '/');
        if ($clean === '' || strcasecmp($clean, 'undefined') === 0 || strcasecmp($clean, 'null') === 0) {
            return $default;
        }
        if (! $this->signer->isSafePublicUrl($clean)) {
            return $default;
        }

        return $clean;
    }

    /**
     * @return array<string, string>
     */
    private function buildUpstreamHeaders(string $referer): array
    {
        $headers = [
            'User-Agent' => 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124 Safari/537.36',
            'Accept' => '*/*',
        ];
        if ($referer !== '') {
            $headers['Referer'] = $referer;
            $scheme = parse_url($referer, PHP_URL_SCHEME);
            $host = parse_url($referer, PHP_URL_HOST);
            if (is_string($scheme) && is_string($host) && $host !== '') {
                $headers['Origin'] = $scheme.'://'.$host;
            }
        }

        return $headers;
    }
}
