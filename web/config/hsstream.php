<?php

declare(strict_types=1);

return [
    'supabase' => [
        'url' => rtrim((string) env('HS_SUPABASE_URL', 'https://ktbfpgkxqiabisqtsgbl.supabase.co'), '/'),
        'publishable_key' => (string) env('HS_SUPABASE_PUBLISHABLE_KEY', 'sb_publishable_oTP-3e6Tys0YAqAbpmKt2g_ahFT80w-'),
    ],

    'firebase' => [
        'api_key' => (string) env('HS_FIREBASE_API_KEY', 'AIzaSyAw9oYIOQhytW3blOphipSpSi4IUg7NOsc'),
        'project_id' => (string) env('HS_FIREBASE_PROJECT_ID', 'hs-stream'),
        'auth_domain' => (string) env('HS_FIREBASE_AUTH_DOMAIN', 'hs-stream.firebaseapp.com'),
    ],

    'providers' => [
        'kkphim' => [
            'origin' => rtrim((string) env('HS_KKPHIM_ORIGIN', 'https://phimapi.com'), '/'),
            'image_base' => 'https://phimimg.com',
            'playback_referer' => 'https://www.kkphim.com/',
        ],
        'nguonc' => [
            'origin' => rtrim((string) env('HS_NGUONC_ORIGIN', 'https://phim.nguonc.com'), '/'),
        ],
        'yanhh3d' => [
            'default_origin' => rtrim((string) env('HS_YANHH3D_ORIGIN', 'https://yanhh3d.you'), '/'),
            'proxy_endpoint' => (string) env('HS_YANHH3D_PROXY_ENDPOINT', 'https://demo41v2.nasanivietnam.info/NguonPhim/YANHH3D/play.php'),
            'short_link' => 'https://bit.ly/yanhh3d',
            'fallback_domains' => [
                'https://yanhh3d.you',
                'https://yanhh3d.now',
                'https://yanhh3d.pw',
                'https://yanhh3d.love',
                'https://yanhh3d.ac',
                'https://yanhh3d.me',
                'https://yanhh3d.de',
            ],
        ],
    ],

    'aidub' => [
        'default_server_url' => rtrim((string) env('HS_AIDUB_SERVER_URL', 'https://kenysmiles-hstranslator-narration.hf.space'), '/'),
        'default_voice' => 'vieneu_thucdoan',
    ],

    'per_page' => 28,

    'cache_ttl' => [
        'catalog' => 300,
        'detail' => 900,
        'search' => 180,
        'domains' => 21600,
        'yanhh3d_badges' => 900,
        'community_skip' => 1800,
    ],

    'categories' => [
        ['slug' => 'hanh-dong', 'name' => 'Hành Động'],
        ['slug' => 'tinh-cam', 'name' => 'Tình Cảm'],
        ['slug' => 'hai-huoc', 'name' => 'Hài Hước'],
        ['slug' => 'co-trang', 'name' => 'Cổ Trang'],
        ['slug' => 'tam-ly', 'name' => 'Tâm Lý'],
        ['slug' => 'hinh-su', 'name' => 'Hình Sự'],
        ['slug' => 'chien-tranh', 'name' => 'Chiến Tranh'],
        ['slug' => 'the-thao', 'name' => 'Thể Thao'],
        ['slug' => 'vo-thuat', 'name' => 'Võ Thuật'],
        ['slug' => 'vien-tuong', 'name' => 'Viễn Tưởng'],
        ['slug' => 'phieu-luu', 'name' => 'Phiêu Lưu'],
        ['slug' => 'khoa-hoc', 'name' => 'Khoa Học'],
        ['slug' => 'kinh-di', 'name' => 'Kinh Dị'],
        ['slug' => 'am-nhac', 'name' => 'Âm Nhạc'],
        ['slug' => 'than-thoai', 'name' => 'Thần Thoại'],
        ['slug' => 'tai-lieu', 'name' => 'Tài Liệu'],
        ['slug' => 'gia-dinh', 'name' => 'Gia Đình'],
        ['slug' => 'chinh-kich', 'name' => 'Chính Kịch'],
        ['slug' => 'bi-an', 'name' => 'Bí Ẩn'],
        ['slug' => 'hoc-duong', 'name' => 'Học Đường'],
        ['slug' => 'kinh-dien', 'name' => 'Kinh Điển'],
    ],

    'countries' => [
        ['slug' => 'trung-quoc', 'name' => 'Trung Quốc'],
        ['slug' => 'han-quoc', 'name' => 'Hàn Quốc'],
        ['slug' => 'nhat-ban', 'name' => 'Nhật Bản'],
        ['slug' => 'au-my', 'name' => 'Âu Mỹ'],
        ['slug' => 'thai-lan', 'name' => 'Thái Lan'],
        ['slug' => 'dai-loan', 'name' => 'Đài Loan'],
        ['slug' => 'hong-kong', 'name' => 'Hồng Kông'],
        ['slug' => 'an-do', 'name' => 'Ấn Độ'],
        ['slug' => 'viet-nam', 'name' => 'Việt Nam'],
        ['slug' => 'anh', 'name' => 'Anh'],
        ['slug' => 'phap', 'name' => 'Pháp'],
        ['slug' => 'duc', 'name' => 'Đức'],
        ['slug' => 'nga', 'name' => 'Nga'],
        ['slug' => 'uc', 'name' => 'Úc'],
        ['slug' => 'canada', 'name' => 'Canada'],
    ],

    'years' => range(2026, 2010),

    'languages' => [
        ['slug' => '', 'name' => 'Tất cả ngôn ngữ'],
        ['slug' => 'vietsub', 'name' => 'Phụ đề (Vietsub)'],
        ['slug' => 'thuyet-minh', 'name' => 'Thuyết minh'],
        ['slug' => 'long-tieng', 'name' => 'Lồng tiếng'],
    ],
];
