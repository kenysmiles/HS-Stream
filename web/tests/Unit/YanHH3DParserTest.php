<?php

declare(strict_types=1);

namespace Tests\Unit;

use App\Services\Providers\YanHH3DHtmlParser;
use App\Services\Providers\YanHH3DPlaybackHelper;
use PHPUnit\Framework\TestCase;

final class YanHH3DParserTest extends TestCase
{
    public function test_parses_catalog_details_and_episodes(): void
    {
        $parser = new YanHH3DHtmlParser;
        $baseUrl = 'https://yanhh3d.ac';

        $catalogHtml = <<<'HTML'
<div class="film_list-wrap">
  <div class="flw-item">
    <a class="film-poster-ahref" href="/thon-phe-tinh-khong" title="Thôn Phệ Tinh Không">
      <img class="film-poster-img" data-src="/storage/movies/thon-phe.jpg">
    </a>
    <span class="tick-rate">Tập 233</span>
  </div>
</div>
<a rel="next" href="/moi-cap-nhat?page=2">Tiếp</a>
HTML;
        $catalog = $parser->parseCatalog($catalogHtml, $baseUrl);
        $this->assertCount(1, $catalog['items']);
        $this->assertSame('Thôn Phệ Tinh Không', $catalog['items'][0]['title']);
        $this->assertSame('https://yanhh3d.ac/thon-phe-tinh-khong', $catalog['items'][0]['url']);
        $this->assertTrue($catalog['hasNext']);

        $episodeHtml = <<<'HTML'
<div id="episodes-content">
  <div id="top-comment">
    <a class="ssl-item ep-item" href="/thon-phe-tinh-khong/tap-233" title="Tập 233">233</a>
  </div>
  <div id="new-comment">
    <a class="ssl-item ep-item" href="/sever2/thon-phe-tinh-khong/tap-233" title="Tập 233">233</a>
  </div>
</div>
<div id="servers-content"><div id="list_sv">
  <a class="btn3dsv" name="LINK6" data-src="https://embed.example/player/4k">4K-</a>
  <a class="btn3dsv" name="LINK5" data-src="https://embed.example/player/4k">4K</a>
</div></div>
HTML;
        $epPage = $parser->parseEpisodePage($episodeHtml, $baseUrl);
        $this->assertCount(2, $epPage['episodes']);
        $this->assertCount(2, $epPage['sources']);
        $this->assertSame(['4K-', '4K'], array_column($epPage['sources'], 'name'));
    }

    public function test_extracts_obfuscated_plain_playlist_and_data_stream(): void
    {
        $parser = new YanHH3DHtmlParser;
        $payload = base64_encode('{"sU":"https://video.example/master.m3u8","pU":"https://video.example/plain.m3u8"}');
        $html = "<div id='player' data-obf='{$payload}' data-stream='/o2/v/stream'></div>";

        $sources = $parser->parsePlayerSources($html, 'https://cdn.example/player');
        $this->assertSame([
            'https://cdn.example/o2/v/stream',
            'https://video.example/plain.m3u8',
        ], $sources);
    }

    public function test_finds_ts_sync_offset_after_fake_png_header_and_rewrites_domain(): void
    {
        $fakeHeader = "\x89PNG".str_repeat("\xFF", 267);
        $tsPackets = str_repeat("\x47".str_repeat("\x00", 187), 4);
        $disguised = $fakeHeader.$tsPackets;

        $this->assertSame(271, YanHH3DPlaybackHelper::findTsSyncOffset($disguised));
        $this->assertSame(
            'https://yanhh3d.love/thon-phe-tinh-khong/tap-233?server=2',
            YanHH3DPlaybackHelper::rewriteToActiveDomain(
                'https://yanhh3d.ac/thon-phe-tinh-khong/tap-233?server=2',
                'https://yanhh3d.love'
            )
        );
    }
}
