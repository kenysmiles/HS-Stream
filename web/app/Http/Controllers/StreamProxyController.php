<?php

declare(strict_types=1);

namespace App\Http\Controllers;

use App\Services\Providers\YanHH3DPlaybackHelper;
use App\Services\Providers\YanHH3DProviderService;
use App\Services\Stream\HlsUrlSigner;
use App\Services\Stream\KKPhimHlsSanitizer;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;
use Illuminate\Support\Facades\Http;
use Symfony\Component\HttpFoundation\StreamedResponse;
use Throwable;

final class StreamProxyController extends Controller
{
    public function __construct(
        private readonly HlsUrlSigner $signer,
        private readonly KKPhimHlsSanitizer $sanitizer,
        private readonly YanHH3DProviderService $yanhh3d,
    ) {}

    public function hlsPlaylist(Request $request): Response
    {
        $targetUrl = trim((string) $request->query('u', ''));
        $referer = trim((string) $request->query('r', ''));
        $proxySegments = $request->query('seg', '0') === '1';
        $sig = trim((string) $request->query('sig', ''));

        if (! $this->signer->verify($targetUrl, $referer, $sig, $proxySegments) || ! $this->signer->isSafePublicUrl($targetUrl)) {
            return response('Invalid or unauthorized HLS stream signature', 403)
                ->header('Content-Type', 'text/plain; charset=utf-8');
        }

        try {
            $resp = Http::timeout(10)->withHeaders($this->buildUpstreamHeaders($referer))->get($targetUrl);
            if (! $resp->successful()) {
                return response('Upstream HLS playlist error: HTTP '.$resp->status(), 502)
                    ->header('Content-Type', 'text/plain; charset=utf-8');
            }

            $effectiveUrl = (string) $resp->effectiveUri();
            $playlistUrl = $effectiveUrl !== '' ? $effectiveUrl : $targetUrl;
            $sanitized = $this->sanitizer->sanitizePlaylist($resp->body(), $playlistUrl, $referer, $proxySegments);

            return response($sanitized, 200, [
                'Content-Type' => 'application/vnd.apple.mpegurl; charset=utf-8',
                'Cache-Control' => 'public, max-age=120',
                'Access-Control-Allow-Origin' => '*',
            ]);
        } catch (Throwable) {
            return response('Failed to fetch upstream HLS playlist', 502)
                ->header('Content-Type', 'text/plain; charset=utf-8');
        }
    }

    public function hlsSegment(Request $request): Response|StreamedResponse
    {
        $targetUrl = trim((string) $request->query('u', ''));
        $referer = trim((string) $request->query('r', ''));
        $sig = trim((string) $request->query('sig', ''));

        if (! $this->signer->verifySegment($targetUrl, $referer, $sig) || ! $this->signer->isSafePublicUrl($targetUrl)) {
            return response('Invalid or unauthorized segment signature', 403)
                ->header('Content-Type', 'text/plain; charset=utf-8');
        }

        $headers = [
            'User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124 Safari/537.36',
            'Accept: */*',
        ];
        if ($referer !== '') {
            $headers[] = 'Referer: '.$referer;
            $scheme = parse_url($referer, PHP_URL_SCHEME);
            $host = parse_url($referer, PHP_URL_HOST);
            if (is_string($scheme) && is_string($host) && $host !== '') {
                $headers[] = 'Origin: '.$scheme.'://'.$host;
            }
        }

        return response()->stream(function () use ($targetUrl, $headers): void {
            $buffer = '';
            $headerResolved = false;

            $ch = curl_init($targetUrl);
            if ($ch === false) {
                return;
            }

            curl_setopt_array($ch, [
                CURLOPT_FOLLOWLOCATION => true,
                CURLOPT_MAXREDIRS => 4,
                CURLOPT_CONNECTTIMEOUT => 5,
                CURLOPT_TIMEOUT => 30,
                CURLOPT_HTTPHEADER => $headers,
                CURLOPT_RETURNTRANSFER => false,
                CURLOPT_WRITEFUNCTION => static function ($ch, string $chunk) use (&$buffer, &$headerResolved): int {
                    $len = strlen($chunk);
                    if ($headerResolved) {
                        echo $chunk;
                        if (function_exists('ob_flush') && ob_get_level() > 0) {
                            @ob_flush();
                        }
                        flush();

                        return $len;
                    }

                    $buffer .= $chunk;
                    if (strlen($buffer) < 2048) {
                        return $len;
                    }

                    $offset = YanHH3DPlaybackHelper::findTsSyncOffset($buffer);
                    echo $offset > 0 ? substr($buffer, $offset) : $buffer;
                    $buffer = '';
                    $headerResolved = true;
                    if (function_exists('ob_flush') && ob_get_level() > 0) {
                        @ob_flush();
                    }
                    flush();

                    return $len;
                },
            ]);

            curl_exec($ch);
            curl_close($ch);

            if (! $headerResolved && $buffer !== '') {
                $offset = YanHH3DPlaybackHelper::findTsSyncOffset($buffer);
                echo $offset > 0 ? substr($buffer, $offset) : $buffer;
                if (function_exists('ob_flush') && ob_get_level() > 0) {
                    @ob_flush();
                }
                flush();
            }
        }, 200, [
            'Content-Type' => 'video/mp2t',
            'Cache-Control' => 'public, max-age=3600',
            'Access-Control-Allow-Origin' => '*',
        ]);
    }

    public function resolveAiPlaylist(Request $request): JsonResponse
    {
        $rawStream = trim((string) $request->query('stream', ''));
        if ($rawStream === '') {
            return response()->json(['message' => 'Thiếu đường dẫn stream'], 400);
        }

        $targetUrl = '';
        $referer = '';

        if (str_contains($rawStream, '/api/stream/hls.m3u8')) {
            $queryStr = (string) parse_url($rawStream, PHP_URL_QUERY);
            parse_str($queryStr, $qp);
            $u = trim((string) ($qp['u'] ?? ''));
            $r = trim((string) ($qp['r'] ?? ''));
            $seg = ((string) ($qp['seg'] ?? '0')) === '1';
            $sig = trim((string) ($qp['sig'] ?? ''));
            if (! $this->signer->verify($u, $r, $sig, $seg) || ! $this->signer->isSafePublicUrl($u)) {
                return response()->json(['message' => 'Chữ ký stream không hợp lệ'], 403);
            }
            $targetUrl = $u;
            $referer = $r;
        } else {
            return response()->json(['message' => 'Chỉ hỗ trợ playlist HLS đã ký của HS Stream'], 403);
        }

        try {
            $headers = $this->buildUpstreamHeaders($referer);
            $first = Http::timeout(10)->withHeaders($headers)->get($targetUrl);
            if (! $first->successful()) {
                return response()->json(['message' => 'Không tải được playlist gốc'], 502);
            }

            $variantUrl = (string) $first->effectiveUri() ?: $targetUrl;
            $variantText = $first->body();

            if (str_contains($variantText, '#EXT-X-STREAM-INF')) {
                $best = $this->sanitizer->pickBestAiDubVariantUrl($variantText, $variantUrl);
                if ($best !== null && $this->signer->isSafePublicUrl($best)) {
                    $second = Http::timeout(10)->withHeaders($headers)->get($best);
                    if ($second->successful()) {
                        $variantUrl = (string) $second->effectiveUri() ?: $best;
                        $variantText = $second->body();
                    }
                }
            }

            // Always return absolute CDN segment URLs (proxySegments=false) so HF Space downloads segments directly
            $sanitized = $this->sanitizer->sanitizePlaylist($variantText, $variantUrl, $referer, false);

            return response()->json([
                'playlistUrl' => $variantUrl,
                'playlistText' => $sanitized,
                'referer' => $referer,
            ]);
        } catch (Throwable) {
            return response()->json(['message' => 'Lỗi phân giải playlist AI'], 502);
        }
    }

    public function resolveYanHH3D(Request $request): JsonResponse
    {
        $episodeUrl = trim((string) $request->query('url', ''));
        if ($episodeUrl === '' || ! $this->signer->isSafePublicUrl($episodeUrl)) {
            return response()->json(['sources' => []], 400);
        }

        $sources = $this->yanhh3d->resolveEpisodeSources($episodeUrl);

        return response()->json(['sources' => $sources]);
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
