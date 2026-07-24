const FIREBASE_API_KEY = "AIzaSyAw9oYIOQhytW3blOphipSpSi4IUg7NOsc";
const FIREBASE_PROJECT_ID = "hs-stream";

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

    // Firebase validates the token, expiry, revocation boundary, disabled user and project.
    const firebaseResponse = await fetch(
      `https://identitytoolkit.googleapis.com/v1/accounts:lookup?key=${encodeURIComponent(FIREBASE_API_KEY)}`,
      {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ idToken: firebaseToken }),
      },
    );
    const firebaseBody = await firebaseResponse.json();
    const user = Array.isArray(firebaseBody?.users) ? firebaseBody.users[0] : null;
    const payload = decodePayload(firebaseToken);
    const owner = typeof user?.localId === "string" ? user.localId : "";
    const issuer = payload?.iss;
    const audience = payload?.aud;
    const subject = payload?.sub;
    const signInProvider = (payload?.firebase as Record<string, unknown> | undefined)
      ?.sign_in_provider;
    if (
      !firebaseResponse.ok || !owner || subject !== owner ||
      issuer !== `https://securetoken.google.com/${FIREBASE_PROJECT_ID}` ||
      audience !== FIREBASE_PROJECT_ID || signInProvider === "anonymous"
    ) {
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
