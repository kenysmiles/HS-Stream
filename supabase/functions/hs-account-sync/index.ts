const FIREBASE_API_KEY = "AIzaSyAw9oYIOQhytW3blOphipSpSi4IUg7NOsc";
const FIREBASE_PROJECT_ID = "hs-stream";
const FIREBASE_JWKS_URL =
  "https://www.googleapis.com/robot/v1/metadata/jwk/securetoken@system.gserviceaccount.com";
const MAX_BODY_BYTES = 64 * 1024;
const UUID_REGEX = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

const jsonHeaders = {
  "Content-Type": "application/json; charset=utf-8",
  "Cache-Control": "no-store",
};

let jwksCache: { keys: Map<string, CryptoKey>; expiresAtMs: number } | null = null;

function response(status: number, body: Record<string, unknown>): Response {
  return new Response(JSON.stringify(body), { status, headers: jsonHeaders });
}

function base64UrlToBytes(segment: string): Uint8Array {
  const base64 = segment.replace(/-/g, "+").replace(/_/g, "/")
    .padEnd(Math.ceil(segment.length / 4) * 4, "=");
  const binary = atob(base64);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes;
}

function decodeJsonSegment(segment: string): Record<string, unknown> | null {
  try {
    return JSON.parse(new TextDecoder().decode(base64UrlToBytes(segment)));
  } catch {
    return null;
  }
}

async function getFirebasePublicKey(kid: string): Promise<CryptoKey | null> {
  const now = Date.now();
  if (jwksCache && now < jwksCache.expiresAtMs && jwksCache.keys.has(kid)) {
    return jwksCache.keys.get(kid) ?? null;
  }
  const jwksResponse = await fetch(FIREBASE_JWKS_URL);
  if (!jwksResponse.ok) return null;
  const cacheControl = jwksResponse.headers.get("cache-control") ?? "";
  const maxAgeMatch = cacheControl.match(/max-age=(\d+)/i);
  const ttlSec = Math.min(Math.max(Number(maxAgeMatch?.[1] ?? "3600"), 60), 86_400);
  const payload = await jwksResponse.json();
  const keysList = Array.isArray(payload?.keys) ? payload.keys : [];
  const nextKeys = new Map<string, CryptoKey>();
  for (const jwk of keysList) {
    if (typeof jwk?.kid !== "string" || jwk?.kty !== "RSA") continue;
    try {
      const cryptoKey = await crypto.subtle.importKey(
        "jwk",
        jwk,
        { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
        false,
        ["verify"],
      );
      nextKeys.set(jwk.kid, cryptoKey);
    } catch {
      // Skip malformed entry
    }
  }
  jwksCache = { keys: nextKeys, expiresAtMs: now + ttlSec * 1000 };
  return nextKeys.get(kid) ?? null;
}

function validClaims(payload: Record<string, unknown> | null): string | null {
  if (!payload) return null;
  const owner = typeof payload.sub === "string" ? payload.sub.trim() : "";
  const nowSec = Math.floor(Date.now() / 1000);
  const exp = typeof payload.exp === "number" ? payload.exp : 0;
  const iat = typeof payload.iat === "number" ? payload.iat : Number.MAX_SAFE_INTEGER;
  const signInProvider = (payload.firebase as Record<string, unknown> | undefined)
    ?.sign_in_provider;
  if (
    !owner ||
    payload.iss !== `https://securetoken.google.com/${FIREBASE_PROJECT_ID}` ||
    payload.aud !== FIREBASE_PROJECT_ID ||
    exp <= nowSec - 30 ||
    iat > nowSec + 60 ||
    signInProvider === "anonymous"
  ) {
    return null;
  }
  return owner;
}

async function verifyFirebaseTokenWithLookup(token: string): Promise<string | null> {
  const parts = token.split(".");
  if (parts.length !== 3) return null;
  const payload = decodeJsonSegment(parts[1]);
  const expectedOwner = validClaims(payload);
  if (!expectedOwner) return null;

  const firebaseResponse = await fetch(
    `https://identitytoolkit.googleapis.com/v1/accounts:lookup?key=${encodeURIComponent(FIREBASE_API_KEY)}`,
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ idToken: token }),
    },
  );
  if (!firebaseResponse.ok) return null;
  const firebaseBody = await firebaseResponse.json();
  const user = Array.isArray(firebaseBody?.users) ? firebaseBody.users[0] : null;
  const owner = typeof user?.localId === "string" ? user.localId : "";
  return owner && owner === expectedOwner ? owner : null;
}

async function verifyFirebaseToken(token: string): Promise<string | null> {
  const parts = token.split(".");
  if (parts.length !== 3) return null;
  const header = decodeJsonSegment(parts[0]);
  const payload = decodeJsonSegment(parts[1]);
  const owner = validClaims(payload);
  if (!owner || header?.alg !== "RS256" || typeof header?.kid !== "string" || !header.kid) {
    return null;
  }

  try {
    const publicKey = await getFirebasePublicKey(header.kid);
    if (publicKey) {
      const signedData = new TextEncoder().encode(`${parts[0]}.${parts[1]}`);
      const signature = base64UrlToBytes(parts[2]);
      const verified = await crypto.subtle.verify(
        "RSASSA-PKCS1-v1_5",
        publicKey,
        signature,
        signedData,
      );
      return verified ? owner : null;
    }
  } catch {
    // Fall back to Firebase lookup if JWKS verification is temporarily unavailable.
  }
  return await verifyFirebaseTokenWithLookup(token);
}

function requiredString(
  value: unknown,
  name: string,
  maxLength = 2048,
): string {
  if (typeof value !== "string" || !value.trim() || value.length > maxLength) {
    throw new Error(`${name} không hợp lệ`);
  }
  return value;
}

function optionalString(value: unknown, maxLength = 8192): string | null {
  if (value === null || value === undefined || value === "") return null;
  if (typeof value !== "string" || value.length > maxLength) {
    throw new Error("Dữ liệu chữ không hợp lệ");
  }
  return value;
}

function integer(
  value: unknown,
  fallback: number,
  min: number,
  max: number,
): number {
  const resolved = value === null || value === undefined ? fallback : Number(value);
  if (!Number.isSafeInteger(resolved) || resolved < min || resolved > max) {
    throw new Error("Dữ liệu số không hợp lệ");
  }
  return resolved;
}

function nullableInteger(
  value: unknown,
  min = -2_147_483_648,
  max = 2_147_483_647,
): number | null {
  if (value === null || value === undefined) return null;
  return integer(value, 0, min, max);
}

function historyRow(raw: unknown, owner: string): Record<string, unknown> {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) {
    throw new Error("Lịch sử xem không hợp lệ");
  }
  const row = raw as Record<string, unknown>;
  return {
    owner_id: owner,
    stable_key: requiredString(row.stable_key, "Mã lịch sử"),
    schema_version: integer(row.schema_version, 2, 1, 100),
    provider_id: requiredString(row.provider_id, "Nguồn phim", 512),
    media_id: requiredString(row.media_id, "Mã phim"),
    episode_id: requiredString(row.episode_id, "Mã tập"),
    legacy_channel_id: optionalString(row.legacy_channel_id, 2048),
    dub_status: requiredString(row.dub_status ?? "none", "Trạng thái lồng tiếng", 128),
    season: nullableInteger(row.season),
    episode: nullableInteger(row.episode),
    parent_id: nullableInteger(row.parent_id),
    legacy_episode_id: nullableInteger(row.legacy_episode_id),
    title: typeof row.title === "string" ? row.title.slice(0, 2048) : "",
    poster: optionalString(row.poster),
    media_url: optionalString(row.media_url),
    tv_type: requiredString(row.tv_type ?? "TvSeries", "Loại phim", 128),
    stream_url: optionalString(row.stream_url),
    position_ms: integer(row.position_ms, 0, 0, 9_007_199_254_740_991),
    duration_ms: integer(row.duration_ms, 0, 0, 9_007_199_254_740_991),
    watched_at: integer(row.watched_at, 0, 0, 9_007_199_254_740_991),
    is_completed: row.is_completed === true,
    updated_at: new Date().toISOString(),
  };
}

function bookmarkRow(raw: unknown, owner: string): Record<string, unknown> {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) {
    throw new Error("Dữ liệu tủ phim không hợp lệ");
  }
  const row = raw as Record<string, unknown>;
  const tags = Array.isArray(row.tags)
    ? row.tags.filter((item): item is string => typeof item === "string").slice(0, 40)
    : null;
  return {
    owner_id: owner,
    bookmark_key: requiredString(row.bookmark_key, "Khóa tủ phim"),
    local_id: integer(row.local_id, 0, -2_147_483_648, 2_147_483_647),
    provider_id: requiredString(row.provider_id, "Nguồn phim", 512),
    api_name: requiredString(row.api_name, "Tên nguồn", 256),
    media_url: requiredString(row.media_url, "Đường dẫn phim", 8192),
    title: typeof row.title === "string" ? row.title.slice(0, 2048) : "",
    poster: optionalString(row.poster),
    tv_type: requiredString(row.tv_type ?? "TvSeries", "Loại phim", 128),
    year: nullableInteger(row.year, 1800, 3000),
    plot: optionalString(row.plot),
    tags,
    watch_status: integer(row.watch_status, 5, 0, 10),
    is_favorite: row.is_favorite === true,
    bookmarked_at: integer(row.bookmarked_at, 0, 0, 9_007_199_254_740_991),
    favorites_at: integer(row.favorites_at, 0, 0, 9_007_199_254_740_991),
    updated_at_ms: integer(row.updated_at_ms, 0, 0, 9_007_199_254_740_991),
  };
}

function skipRow(raw: unknown, owner: string): Record<string, unknown> {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) {
    throw new Error("Cài đặt bỏ qua không hợp lệ");
  }
  const row = raw as Record<string, unknown>;
  const introStart = integer(row.intro_start_seconds, 0, 0, 86_400);
  const introEnd = integer(row.intro_end_seconds, 0, introStart, 86_400);
  return {
    owner_id: owner,
    movie_id: requiredString(row.movie_id, "Mã phim"),
    movie_name: typeof row.movie_name === "string"
      ? row.movie_name.slice(0, 2048)
      : "",
    intro_start_seconds: introStart,
    intro_end_seconds: introEnd,
    ad_skip_seconds: integer(row.ad_skip_seconds, 0, 0, 86_400),
    auto_skip_intro_enabled: row.auto_skip_intro_enabled !== false,
    updated_at: new Date().toISOString(),
  };
}

Deno.serve(async (request: Request) => {
  if (request.method !== "POST") {
    return response(405, { message: "Chỉ hỗ trợ POST" });
  }
  const contentLength = Number(request.headers.get("content-length") ?? "0");
  if (contentLength > MAX_BODY_BYTES) {
    return response(413, { message: "Dữ liệu đồng bộ quá lớn" });
  }

  try {
    const body = await request.json();
    const action = typeof body?.action === "string" ? body.action : "";
    const firebaseToken = typeof body?.firebase_token === "string"
      ? body.firebase_token.trim()
      : "";
    if (firebaseToken.length < 100 || firebaseToken.length > 8192) {
      return response(401, { message: "Phiên đăng nhập HS Stream không hợp lệ" });
    }
    const owner = await verifyFirebaseToken(firebaseToken);
    if (!owner) {
      return response(401, {
        message: "Phiên đăng nhập HS Stream đã hết hạn hoặc không hợp lệ",
      });
    }
    if (body.expected_owner !== undefined && body.expected_owner !== owner) {
      return response(409, { message: "Tài khoản đồng bộ đã thay đổi" });
    }

    const supabaseUrl = Deno.env.get("SUPABASE_URL");
    const serviceRoleKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
    if (!supabaseUrl || !serviceRoleKey) {
      return response(500, { message: "Máy chủ đồng bộ chưa được cấu hình" });
    }
    const serviceHeaders = {
      "apikey": serviceRoleKey,
      "Authorization": `Bearer ${serviceRoleKey}`,
      "Content-Type": "application/json",
    };

    if (action === "history_fetch") {
      const paged = body.paged === true;
      const pageSize = 200;
      const cursor = optionalString(body.after_key, 2048);
      const params = new URLSearchParams({
        owner_id: `eq.${owner}`,
        order: paged ? "stable_key.asc" : "watched_at.desc",
        limit: String(paged ? pageSize : 1000),
      });
      if (paged && cursor !== null) params.set("stable_key", `gt.${cursor}`);
      const result = await fetch(
        `${supabaseUrl}/rest/v1/hs_watch_history?${params}`,
        { headers: serviceHeaders },
      );
      if (!result.ok) {
        return response(502, { message: "Không tải được lịch sử xem" });
      }
      const rows = await result.json();
      if (!Array.isArray(rows)) return response(502, { message: "Lịch sử xem không hợp lệ" });
      if (!paged) return response(200, { rows });
      return response(200, {
        rows,
        next_cursor: rows.length > 0 ? rows[rows.length - 1].stable_key : null,
      });
    }

    if (action === "history_upsert") {
      const row = historyRow(body?.row, owner);
      const result = await fetch(
        `${supabaseUrl}/rest/v1/rpc/hs_account_upsert_history`,
        {
          method: "POST",
          headers: serviceHeaders,
          body: JSON.stringify({ p_owner: owner, p_row: row }),
        },
      );
      if (!result.ok) {
        return response(502, { message: "Không lưu được lịch sử xem" });
      }
      return response(200, { success: true });
    }

    if (action === "history_delete") {
      const stableKey = typeof body?.stable_key === "string" ? body.stable_key.trim() : null;
      const parentId = nullableInteger(body?.parent_id);
      const mediaId = typeof body?.media_id === "string" ? body.media_id.trim() : null;
      const clearAll = body?.clear_all === true;
      const deletedAt = integer(body?.deleted_at, Date.now(), 0, 9_007_199_254_740_991);
      if (!clearAll && !stableKey && parentId === null && !mediaId) {
        return response(400, { message: "Thiếu điều kiện xóa lịch sử xem" });
      }

      const result = await fetch(`${supabaseUrl}/rest/v1/rpc/hs_account_delete_history`, {
        method: "POST",
        headers: serviceHeaders,
        body: JSON.stringify({
          p_owner: owner,
          p_stable_key: stableKey,
          p_parent_id: parentId,
          p_media_id: mediaId,
          p_clear_all: clearAll,
          p_deleted_at: deletedAt,
        }),
      });
      if (!result.ok) {
        return response(502, { message: "Không xóa được lịch sử xem" });
      }
      return response(200, { success: true });
    }

    if (action === "bookmarks_fetch") {
      const params = new URLSearchParams({
        owner_id: `eq.${owner}`,
        order: "updated_at_ms.desc",
        limit: "1000",
      });
      const result = await fetch(
        `${supabaseUrl}/rest/v1/hs_bookmarks?${params}`,
        { headers: serviceHeaders },
      );
      if (!result.ok) {
        return response(502, { message: "Không tải được tủ phim" });
      }
      const rows = await result.json();
      if (!Array.isArray(rows)) return response(502, { message: "Dữ liệu tủ phim không hợp lệ" });
      return response(200, { rows });
    }

    if (action === "bookmarks_upsert") {
      const row = bookmarkRow(body?.row, owner);
      const result = await fetch(
        `${supabaseUrl}/rest/v1/rpc/hs_account_upsert_bookmark`,
        {
          method: "POST",
          headers: serviceHeaders,
          body: JSON.stringify({ p_owner: owner, p_row: row }),
        },
      );
      if (!result.ok) {
        return response(502, { message: "Không lưu được tủ phim" });
      }
      return response(200, { success: true });
    }

    if (action === "bookmarks_delete") {
      const bookmarkKey = requiredString(body?.bookmark_key, "Khóa tủ phim");
      const deletedAt = integer(body?.deleted_at, Date.now(), 0, 9_007_199_254_740_991);
      const result = await fetch(
        `${supabaseUrl}/rest/v1/rpc/hs_account_delete_bookmark`,
        {
          method: "POST",
          headers: serviceHeaders,
          body: JSON.stringify({
            p_owner: owner,
            p_bookmark_key: bookmarkKey,
            p_deleted_at: deletedAt,
          }),
        },
      );
      if (!result.ok) {
        return response(502, { message: "Không xóa được phim khỏi tủ phim" });
      }
      return response(200, { success: true });
    }

    if (action === "skip_fetch") {
      const movieId = requiredString(body?.movie_id, "Mã phim");
      const result = await fetch(
        `${supabaseUrl}/rest/v1/hs_skip_settings?owner_id=eq.${encodeURIComponent(owner)}&movie_id=eq.${encodeURIComponent(movieId)}&limit=1`,
        { headers: serviceHeaders },
      );
      if (!result.ok) {
        return response(502, { message: "Không tải được cài đặt bỏ qua" });
      }
      return response(200, { rows: await result.json() });
    }

    if (action === "skip_upsert") {
      const row = skipRow(body?.row, owner);
      const result = await fetch(
        `${supabaseUrl}/rest/v1/hs_skip_settings?on_conflict=owner_id,movie_id`,
        {
          method: "POST",
          headers: {
            ...serviceHeaders,
            "Prefer": "resolution=merge-duplicates,return=minimal",
          },
          body: JSON.stringify(row),
        },
      );
      if (!result.ok) {
        return response(502, { message: "Không lưu được cài đặt bỏ qua" });
      }
      return response(200, { success: true });
    }

    if (action === "skip_community_fetch") {
      const movieId = requiredString(body?.movie_id, "Mã phim");
      const result = await fetch(
        `${supabaseUrl}/rest/v1/rpc/hs_get_community_skip_settings`,
        {
          method: "POST",
          headers: serviceHeaders,
          body: JSON.stringify({ p_movie_id: movieId }),
        },
      );
      if (!result.ok) {
        return response(502, { message: "Không tải được mốc mở đầu cộng đồng" });
      }
      return response(200, { item: await result.json() });
    }

    if (action === "devices_list") {
      const params = new URLSearchParams({
        owner_id: `eq.${owner}`,
        authorized: "eq.true",
        select: "device_id,device_name,created_at,authorized_at,last_seen_at",
        order: "last_seen_at.desc",
      });
      const result = await fetch(
        `${supabaseUrl}/rest/v1/hs_linked_devices?${params}`,
        { headers: serviceHeaders },
      );
      if (!result.ok) {
        return response(502, { message: "Không tải được danh sách thiết bị đã liên kết" });
      }
      return response(200, { devices: await result.json() });
    }

    if (action === "devices_revoke") {
      const deviceId = requiredString(body?.device_id, "Mã thiết bị", 128).trim();
      if (!UUID_REGEX.test(deviceId)) {
        return response(400, { message: "Mã thiết bị không hợp lệ" });
      }
      const result = await fetch(
        `${supabaseUrl}/rest/v1/hs_linked_devices?owner_id=eq.${encodeURIComponent(owner)}&device_id=eq.${encodeURIComponent(deviceId)}`,
        {
          method: "DELETE",
          headers: serviceHeaders,
        },
      );
      if (!result.ok) {
        return response(502, { message: "Không gỡ được thiết bị" });
      }
      return response(200, { success: true });
    }

    return response(400, { message: "Thao tác đồng bộ không hợp lệ" });
  } catch (error) {
    const message = error instanceof Error && error.message
      ? error.message
      : "Yêu cầu đồng bộ không hợp lệ";
    return response(400, { message });
  }
});
