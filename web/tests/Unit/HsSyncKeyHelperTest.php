<?php

declare(strict_types=1);

namespace Tests\Unit;

use App\Support\HsSyncKeyHelper;
use PHPUnit\Framework\TestCase;

final class HsSyncKeyHelperTest extends TestCase
{
    public function test_builds_hs_stream_compatible_sync_keys(): void
    {
        $providerId = HsSyncKeyHelper::providerId('kkphim');
        $this->assertSame('builtin://hs-stream/kkphim', $providerId);
        $this->assertSame('builtin://hs-stream/kkphim|abc123|thuyet-minh', HsSyncKeyHelper::historyStableKey($providerId, 'abc123', 'thuyet-minh'));
        $this->assertSame('builtin://hs-stream/kkphim|tien-nghich', HsSyncKeyHelper::bookmarkKey($providerId, 'tien-nghich'));
        $this->assertSame('builtin://hs-stream/kkphim|tien-nghich', HsSyncKeyHelper::skipMovieId($providerId, 'tien-nghich'));
        $this->assertSame('tien nghich', HsSyncKeyHelper::normalizeTitleForMatch('Tiên Nghịch'));
        $this->assertSame('dau pha thuong khung', HsSyncKeyHelper::normalizeTitleForMatch('Đấu Phá Thương Khung'));
    }
}
