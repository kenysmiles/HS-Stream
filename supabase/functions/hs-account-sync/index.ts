const FIREBASE_API_KEY = "AIzaSyAw9oYIOQhytW3blOphipSpSi4IUg7NOsc";
const FIREBASE_PROJECT_ID = "hs-stream";
const MAX_BODY_BYTES = 64 * 1024;

const jsonHeaders = {
  "Content-Type": "application/json; charset=utf-8",
  "Cache-Control": "no-store",
};

function response(status: number, body: Record<string, unknown>): Response {
  return new Response(JSON.stringify(body), { status, headers: jsonHeaders });
}

function decodePayload(token: string): Record<string, unknown> | null {
  try {
    const segment = token.split(".")[1];
    if (!segment) return null;
    const base64 = segment.replace(/-/g, "+").replace(/_/g, "/")
      .padEnd(Math.ceil(segment.length / 4) * 4, "=");
    return JSON.parse(atob(base64));
  } catch {
    return null;
  }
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

async function verifyFirebaseToken(token: string): Promise<string | null> {
  const firebaseResponse = await fetch(
    `https://identitytoolkit.googleapis.com/v1/accounts:lookup?key=${encodeURIComponent(FIREBASE_API_KEY)}`,
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ idToken: token }),
    },
  );
  const firebaseBody = await firebaseResponse.json();
  const user = Array.isArray(firebaseBody?.users) ? firebaseBody.users[0] : null;
  const payload = decodePayload(token);
  const owner = typeof user?.localId === "string" ? user.localId : "";
  const signInProvider = (payload?.firebase as Record<string, unknown> | undefined)
    ?.sign_in_provider;
  if (
    !firebaseResponse.ok || !owner || payload?.sub !== owner ||
    payload?.iss !== `https://securetoken.google.com/${FIREBASE_PROJECT_ID}` ||
    payload?.aud !== FIREBASE_PROJECT_ID || signInProvider === "anonymous"
  ) {
    return null;
  }
  return owner;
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
      const result = await fetch(
        `${supabaseUrl}/rest/v1/hs_watch_history?owner_id=eq.${encodeURIComponent(owner)}&order=watched_at.desc&limit=1000`,
        { headers: serviceHeaders },
      );
      if (!result.ok) {
        return response(502, { message: "Không tải được lịch sử xem" });
      }
      return response(200, { rows: await result.json() });
    }

    if (action === "history_upsert") {
      const row = historyRow(body?.row, owner);
      const result = await fetch(
        `${supabaseUrl}/rest/v1/hs_watch_history?on_conflict=owner_id,stable_key`,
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
        return response(502, { message: "Không lưu được lịch sử xem" });
      }
      return response(200, { success: true });
    }

    if (action === "history_delete") {
      const stableKey = typeof body?.stable_key === "string" ? body.stable_key.trim() : null;
      const parentId = nullableInteger(body?.parent_id);
      const mediaId = typeof body?.media_id === "string" ? body.media_id.trim() : null;
      const clearAll = body?.clear_all === true;

      let query = `${supabaseUrl}/rest/v1/hs_watch_history?owner_id=eq.${encodeURIComponent(owner)}`;
      if (clearAll) {
        // Delete all history rows for this owner
      } else if (stableKey) {
        query += `&stable_key=eq.${encodeURIComponent(stableKey)}`;
      } else if (parentId !== null) {
        query += `&parent_id=eq.${parentId}`;
      } else if (mediaId) {
        query += `&media_id=eq.${encodeURIComponent(mediaId)}`;
      } else {
        return response(400, { message: "Thiếu điều kiện xóa lịch sử xem" });
      }

      const result = await fetch(query, {
        method: "DELETE",
        headers: serviceHeaders,
      });
      if (!result.ok) {
        return response(502, { message: "Không xóa được lịch sử xem" });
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

    return response(400, { message: "Thao tác đồng bộ không hợp lệ" });
  } catch (error) {
    const message = error instanceof Error && error.message
      ? error.message
      : "Yêu cầu đồng bộ không hợp lệ";
    return response(400, { message });
  }
});
