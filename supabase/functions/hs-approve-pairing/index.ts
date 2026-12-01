const FIREBASE_API_KEY = "AIzaSyAw9oYIOQhytW3blOphipSpSi4IUg7NOsc";
const FIREBASE_PROJECT_ID = "hs-stream";
const FIREBASE_JWKS_URL =
  "https://www.googleapis.com/robot/v1/metadata/jwk/securetoken@system.gserviceaccount.com";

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

Deno.serve(async (request: Request) => {
  if (request.method !== "POST") {
    return response(405, { message: "Chỉ hỗ trợ POST" });
  }

  try {
    const body = await request.json();
    const code = typeof body?.code === "string" ? body.code.trim() : "";
    const firebaseToken = typeof body?.firebase_token === "string"
      ? body.firebase_token.trim()
      : "";
    if (!/^\d{6}$/.test(code)) {
      return response(400, { message: "Mã ghép phải gồm đúng 6 chữ số" });
    }
    if (firebaseToken.length < 100 || firebaseToken.length > 8192) {
      return response(401, { message: "Phiên đăng nhập HS Stream không hợp lệ" });
    }

    const owner = await verifyFirebaseToken(firebaseToken);
    if (!owner) {
      return response(401, { message: "Phiên đăng nhập HS Stream đã hết hạn hoặc không hợp lệ" });
    }

    const supabaseUrl = Deno.env.get("SUPABASE_URL");
    const serviceRoleKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
    if (!supabaseUrl || !serviceRoleKey) {
      return response(500, { message: "Máy chủ ghép thiết bị chưa được cấu hình" });
    }

    const approveResponse = await fetch(
      `${supabaseUrl}/rest/v1/rpc/hs_approve_pairing_code_for_owner`,
      {
        method: "POST",
        headers: {
          "apikey": serviceRoleKey,
          "Authorization": `Bearer ${serviceRoleKey}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({ p_code: code, p_owner: owner }),
      },
    );
    if (!approveResponse.ok) {
      const errorBody = await approveResponse.json().catch(() => ({}));
      const message = typeof errorBody?.message === "string"
        ? errorBody.message
        : "Không xác nhận được mã ghép";
      return response(400, { message });
    }

    return response(200, { success: true });
  } catch {
    return response(400, { message: "Yêu cầu xác nhận mã không hợp lệ" });
  }
});
