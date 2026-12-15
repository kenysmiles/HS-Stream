<?php

declare(strict_types=1);

namespace Tests\Unit;

use App\Services\Stream\HlsUrlSigner;
use App\Services\Stream\KKPhimHlsSanitizer;
use Tests\TestCase;

final class KKPhimHlsSanitizerTest extends TestCase
{
    public function test_strips_spliced_v9_ad_pod_while_preserving_convertv9_and_absolutizing_urls(): void
    {
        $playlistUrl = 'https://a.kvp726.com/20261022/Rqe5nHAL/3500kb/hls/index.m3u8';
        $lines = [
            '#EXTM3U',
            '#EXT-X-VERSION:3',
            '#EXT-X-PLAYLIST-TYPE:vod',
            '#EXT-X-TARGETDURATION:7',
            '#EXT-X-MEDIA-SEQUENCE:0',
        ];

        for ($i = 1; $i <= 30; $i++) {
            $lines[] = '#EXTINF:5.0,';
            $lines[] = "main_open_{$i}.ts";
        }

        foreach (['Fh5hcwU5.ts', 'krpGe7z1.ts'] as $seg) {
            $lines[] = '#EXT-X-DISCONTINUITY';
            $lines[] = '#EXTINF:4.0,';
            $lines[] = "convertv9/{$seg}";
            $lines[] = '#EXT-X-DISCONTINUITY';
        }

        for ($i = 1; $i <= 30; $i++) {
            $lines[] = '#EXTINF:5.0,';
            $lines[] = "main_mid_{$i}.ts";
        }

        $lines[] = '#EXT-X-DISCONTINUITY';
        $lines[] = '#EXT-X-KEY:METHOD=NONE';
        $lines[] = '#EXTINF:5.833,';
        $lines[] = '/v9/d3b54219ece57fa7c8af6d2076384ce0/segment_0001.ts';
        $lines[] = '#EXTINF:4.7,';
        $lines[] = '/v9/d3b54219ece57fa7c8af6d2076384ce0/segment_0002.ts';
        $lines[] = '#EXT-X-DISCONTINUITY';

        for ($i = 1; $i <= 15; $i++) {
            $lines[] = '#EXTINF:5.0,';
            $lines[] = "main_end_{$i}.ts";
        }
        $lines[] = '#EXT-X-ENDLIST';

        $sanitizer = new KKPhimHlsSanitizer(new HlsUrlSigner);
        $cleaned = $sanitizer->sanitizePlaylist(implode("\n", $lines), $playlistUrl);

        $this->assertStringNotContainsString('/v9/d3b54219ece57fa7c8af6d2076384ce0/', $cleaned);
        $this->assertStringNotContainsString('#EXT-X-KEY:METHOD=NONE', $cleaned);
        $this->assertStringContainsString('https://a.kvp726.com/20261022/Rqe5nHAL/3500kb/hls/convertv9/Fh5hcwU5.ts', $cleaned);
        $this->assertStringContainsString("https://a.kvp726.com/20261022/Rqe5nHAL/3500kb/hls/main_mid_30.ts\n#EXTINF:5.0,\nhttps://a.kvp726.com/20261022/Rqe5nHAL/3500kb/hls/main_end_1.ts", $cleaned);
        $this->assertStringEndsWith("#EXT-X-ENDLIST\n", $cleaned);
    }

    public function test_rewrites_master_playlist_child_urls_to_signed_proxy(): void
    {
        $masterUrl = 'https://a.kvp726.com/20261022/Rqe5nHAL/index.m3u8';
        $master = "#EXTM3U\n#EXT-X-STREAM-INF:PROGRAM-ID=1,BANDWIDTH=3500000\n3500kb/hls/index.m3u8\n";

        $sanitizer = new KKPhimHlsSanitizer(new HlsUrlSigner);
        $rewritten = $sanitizer->sanitizePlaylist($master, $masterUrl, 'https://www.kkphim.com/');

        $this->assertStringContainsString('/api/stream/hls.m3u8?', $rewritten);
        $this->assertStringContainsString('3500kb%2Fhls%2Findex.m3u8', $rewritten);
        $this->assertStringContainsString('sig=', $rewritten);
    }

    public function test_rewrites_segments_to_signed_proxy_when_proxy_segments_enabled(): void
    {
        $playlistUrl = 'https://streamrpt2.site/hls/abc/index.m3u8';
        $playlist = "#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:5.0,\nseg1.png\n#EXT-X-ENDLIST\n";

        $sanitizer = new KKPhimHlsSanitizer(new HlsUrlSigner);
        $rewritten = $sanitizer->sanitizePlaylist($playlist, $playlistUrl, 'https://yanhh3d.you/', true);

        $this->assertStringContainsString('/api/stream/seg.ts?', $rewritten);
        $this->assertStringContainsString('seg1.png', $rewritten);
        $this->assertStringContainsString('sig=', $rewritten);
    }

    public function test_picks_best_ai_dub_variant_at_or_below_720p(): void
    {
        $masterUrl = 'https://cdn.example.com/master.m3u8';
        $master = <<<'M3U'
#EXTM3U
#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
360p/index.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720
720p/index.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080
1080p/index.m3u8
M3U;

        $sanitizer = new KKPhimHlsSanitizer(new HlsUrlSigner);
        $picked = $sanitizer->pickBestAiDubVariantUrl($master, $masterUrl);

        $this->assertSame('https://cdn.example.com/720p/index.m3u8', $picked);
    }
}
