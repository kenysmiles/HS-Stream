<?php

declare(strict_types=1);

namespace App\Http\Controllers;

use App\Services\Sync\HsSupabaseSyncService;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;

final class SyncController extends Controller
{
    public function __construct(
        private readonly HsSupabaseSyncService $syncService,
    ) {}

    public function sync(Request $request): JsonResponse
    {
        $validated = $request->validate([
            'firebase_token' => ['required', 'string', 'min:100', 'max:8192'],
            'action' => ['required', 'string', 'max:64'],
            'payload' => ['sometimes', 'array'],
        ]);

        $result = $this->syncService->syncAccount(
            firebaseToken: (string) $validated['firebase_token'],
            action: (string) $validated['action'],
            payload: (array) ($validated['payload'] ?? []),
        );

        return response()->json($result['body'], $result['status']);
    }

    public function approvePairing(Request $request): JsonResponse
    {
        $validated = $request->validate([
            'firebase_token' => ['required', 'string', 'min:100', 'max:8192'],
            'code' => ['required', 'string', 'regex:/^\d{6}$/'],
        ]);

        $result = $this->syncService->approvePairing(
            firebaseToken: (string) $validated['firebase_token'],
            code: (string) $validated['code'],
        );

        return response()->json($result['body'], $result['status']);
    }

    public function communitySkip(Request $request): JsonResponse
    {
        $movieId = trim((string) $request->query('movie_id', ''));
        if ($movieId === '') {
            return response()->json(['item' => null]);
        }

        return response()->json([
            'item' => $this->syncService->communitySkip($movieId),
        ]);
    }

    public function emailAuth(Request $request): JsonResponse
    {
        $validated = $request->validate([
            'mode' => ['required', 'string', 'in:login,register,reset,refresh'],
            'email' => ['nullable', 'string', 'max:255'],
            'password' => ['nullable', 'string', 'max:255'],
            'refresh_token' => ['nullable', 'string', 'max:4096'],
        ]);

        $result = $this->syncService->firebaseEmailAuth(
            mode: (string) $validated['mode'],
            email: (string) ($validated['email'] ?? ''),
            password: (string) ($validated['password'] ?? ''),
            refreshToken: (string) ($validated['refresh_token'] ?? ''),
        );

        return response()->json($result['body'], $result['status']);
    }
}
