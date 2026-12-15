<?php

declare(strict_types=1);

namespace App\Services\Sync;

use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\Http;
use Throwable;

final class HsSupabaseSyncService
{
    public const ALLOWED_ACTIONS = [
        'history_fetch',
        'history_upsert',
        'history_delete',
        'bookmarks_fetch',
        'bookmarks_upsert',
        'bookmarks_delete',
        'skip_fetch',
        'skip_upsert',
        'skip_community_fetch',
        'devices_list',
        'devices_revoke',
    ];

    /**
     * @param  array<string, mixed>  $payload
     * @return array{status: int, body: array<string, mixed>}
     */
    public function syncAccount(string $firebaseToken, string $action, array $payload = []): array
    {
        if (! in_array($action, self::ALLOWED_ACTIONS, true)) {
            return ['status' => 400, 'body' => ['message' => 'Thao tác đồng bộ không hợp lệ']];
        }

        $supabaseUrl = (string) config('hsstream.supabase.url');
        $publishableKey = (string) config('hsstream.supabase.publishable_key');
        if ($supabaseUrl === '' || $publishableKey === '') {
            return ['status' => 500, 'body' => ['message' => 'Chưa cấu hình Supabase']];
        }

        $body = array_merge($payload, [
            'action' => $action,
            'firebase_token' => $firebaseToken,
        ]);

        try {
            $resp = Http::timeout(12)
                ->withHeaders([
                    'apikey' => $publishableKey,
                    'Content-Type' => 'application/json',
                    'Accept' => 'application/json',
                ])
                ->post($supabaseUrl.'/functions/v1/hs-account-sync', $body);

            $decoded = $resp->json();

            return [
                'status' => $resp->status(),
                'body' => is_array($decoded) ? $decoded : ['message' => 'Phản hồi đồng bộ không hợp lệ'],
            ];
        } catch (Throwable) {
            return ['status' => 502, 'body' => ['message' => 'Không kết nối được máy chủ đồng bộ HS Stream']];
        }
    }

    /**
     * @return array{status: int, body: array<string, mixed>}
     */
    public function approvePairing(string $firebaseToken, string $code): array
    {
        if (preg_match('/^\d{6}$/', $code) !== 1) {
            return ['status' => 400, 'body' => ['message' => 'Mã ghép phải gồm đúng 6 chữ số']];
        }

        $supabaseUrl = (string) config('hsstream.supabase.url');
        $publishableKey = (string) config('hsstream.supabase.publishable_key');
        if ($supabaseUrl === '' || $publishableKey === '') {
            return ['status' => 500, 'body' => ['message' => 'Chưa cấu hình Supabase']];
        }

        try {
            $resp = Http::timeout(10)
                ->withHeaders([
                    'apikey' => $publishableKey,
                    'Content-Type' => 'application/json',
                    'Accept' => 'application/json',
                ])
                ->post($supabaseUrl.'/functions/v1/hs-approve-pairing', [
                    'code' => $code,
                    'firebase_token' => $firebaseToken,
                ]);

            $decoded = $resp->json();

            return [
                'status' => $resp->status(),
                'body' => is_array($decoded) ? $decoded : ['message' => 'Không xác nhận được mã ghép'],
            ];
        } catch (Throwable) {
            return ['status' => 502, 'body' => ['message' => 'Không kết nối được máy chủ ghép thiết bị']];
        }
    }

    /**
     * Same-origin fallback for Firebase Email/Password auth & token refresh
     * when client-side Firebase JS SDK CDN is blocked or slow.
     *
     * @return array{status: int, body: array<string, mixed>}
     */
    public function firebaseEmailAuth(string $mode, string $email = '', string $password = '', string $refreshToken = ''): array
    {
        $apiKey = (string) config('hsstream.firebase.api_key');
        if ($apiKey === '') {
            return ['status' => 500, 'body' => ['message' => 'Chưa cấu hình Firebase API Key']];
        }

        try {
            if ($mode === 'refresh') {
                if (trim($refreshToken) === '') {
                    return ['status' => 400, 'body' => ['message' => 'Thiếu refresh token']];
                }
                $resp = Http::timeout(10)
                    ->asForm()
                    ->acceptJson()
                    ->post("https://securetoken.googleapis.com/v1/token?key={$apiKey}", [
                        'grant_type' => 'refresh_token',
                        'refresh_token' => trim($refreshToken),
                    ]);

                $data = $resp->json();
                if (! $resp->successful() || ! is_array($data) || empty($data['id_token'])) {
                    return ['status' => 401, 'body' => ['message' => 'Phiên đăng nhập đã hết hạn, vui lòng đăng nhập lại']];
                }

                return [
                    'status' => 200,
                    'body' => [
                        'uid' => (string) ($data['user_id'] ?? ''),
                        'idToken' => (string) $data['id_token'],
                        'refreshToken' => (string) ($data['refresh_token'] ?? $refreshToken),
                        'expiresIn' => (int) ($data['expires_in'] ?? 3600),
                    ],
                ];
            }

            $cleanEmail = trim($email);
            if ($cleanEmail === '' || filter_var($cleanEmail, FILTER_VALIDATE_EMAIL) === false) {
                return ['status' => 400, 'body' => ['message' => 'Địa chỉ email không hợp lệ']];
            }

            if ($mode === 'reset') {
                $resp = Http::timeout(10)
                    ->acceptJson()
                    ->post("https://identitytoolkit.googleapis.com/v1/accounts:sendOobCode?key={$apiKey}", [
                        'requestType' => 'PASSWORD_RESET',
                        'email' => $cleanEmail,
                    ]);
                $data = $resp->json();
                if (! $resp->successful()) {
                    $code = is_array($data) ? (string) ($data['error']['message'] ?? '') : '';

                    return ['status' => 400, 'body' => ['message' => $this->friendlyFirebaseRestError($code, 'reset')]];
                }

                return ['status' => 200, 'body' => ['ok' => true, 'email' => $cleanEmail]];
            }

            if ($password === '' || ($mode === 'register' && mb_strlen($password) < 6)) {
                return ['status' => 400, 'body' => ['message' => 'Mật khẩu phải có ít nhất 6 ký tự']];
            }

            $endpoint = $mode === 'register' ? 'accounts:signUp' : 'accounts:signInWithPassword';
            $resp = Http::timeout(10)
                ->acceptJson()
                ->post("https://identitytoolkit.googleapis.com/v1/{$endpoint}?key={$apiKey}", [
                    'email' => $cleanEmail,
                    'password' => $password,
                    'returnSecureToken' => true,
                ]);

            $data = $resp->json();
            if (! $resp->successful() || ! is_array($data) || empty($data['idToken'])) {
                $code = is_array($data) ? (string) ($data['error']['message'] ?? '') : '';

                return ['status' => 400, 'body' => ['message' => $this->friendlyFirebaseRestError($code, $mode)]];
            }

            return [
                'status' => 200,
                'body' => [
                    'uid' => (string) ($data['localId'] ?? ''),
                    'email' => (string) ($data['email'] ?? $cleanEmail),
                    'displayName' => (string) ($data['displayName'] ?? ''),
                    'idToken' => (string) $data['idToken'],
                    'refreshToken' => (string) ($data['refreshToken'] ?? ''),
                    'expiresIn' => (int) ($data['expiresIn'] ?? 3600),
                ],
            ];
        } catch (Throwable) {
            return ['status' => 502, 'body' => ['message' => 'Không kết nối được Firebase Authentication. Hãy kiểm tra mạng và thử lại.']];
        }
    }

    private function friendlyFirebaseRestError(string $rawCode, string $mode): string
    {
        $code = strtoupper(trim(explode(':', $rawCode)[0] ?? $rawCode));

        return match (true) {
            str_contains($code, 'INVALID_LOGIN_CREDENTIALS'),
            str_contains($code, 'EMAIL_NOT_FOUND'),
            str_contains($code, 'INVALID_PASSWORD') => 'Email hoặc mật khẩu không đúng',
            str_contains($code, 'EMAIL_EXISTS') => 'Email này đã có tài khoản. Hãy chuyển sang tab Đăng nhập.',
            str_contains($code, 'WEAK_PASSWORD') => 'Mật khẩu quá yếu; hãy dùng ít nhất 6 ký tự',
            str_contains($code, 'INVALID_EMAIL') => 'Địa chỉ email không hợp lệ',
            str_contains($code, 'USER_DISABLED') => 'Tài khoản này đã bị vô hiệu hóa',
            str_contains($code, 'TOO_MANY_ATTEMPTS_TRY_LATER') => 'Thử quá nhiều lần. Vui lòng đợi một lúc rồi thử lại.',
            str_contains($code, 'OPERATION_NOT_ALLOWED') => 'Đăng nhập Email/Mật khẩu chưa được bật trên Firebase',
            $mode === 'register' => 'Không tạo được tài khoản email ('.($code !== '' ? $code : 'Firebase').')',
            $mode === 'reset' => 'Không gửi được email đặt lại mật khẩu ('.($code !== '' ? $code : 'Firebase').')',
            default => 'Không đăng nhập được ('.($code !== '' ? $code : 'Firebase').')',
        };
    }

    /**
     * @return ?array<string, mixed>
     */
    public function communitySkip(string $movieId): ?array
    {
        $cleanId = trim($movieId);
        if ($cleanId === '') {
            return null;
        }
        $ttl = (int) config('hsstream.cache_ttl.community_skip', 1800);

        return Cache::remember('hs:community_skip:'.md5($cleanId), $ttl, function () use ($cleanId): ?array {
            $supabaseUrl = (string) config('hsstream.supabase.url');
            $publishableKey = (string) config('hsstream.supabase.publishable_key');
            if ($supabaseUrl === '' || $publishableKey === '') {
                return null;
            }

            try {
                $resp = Http::timeout(5)
                    ->withHeaders([
                        'apikey' => $publishableKey,
                        'Content-Type' => 'application/json',
                        'Accept' => 'application/json',
                    ])
                    ->post($supabaseUrl.'/rest/v1/rpc/hs_get_community_skip_settings', [
                        'p_movie_id' => $cleanId,
                    ]);

                if (! $resp->successful()) {
                    return null;
                }
                $data = $resp->json();

                return is_array($data) && ! empty($data['intro_end_seconds']) ? $data : null;
            } catch (Throwable) {
                return null;
            }
        });
    }
}
