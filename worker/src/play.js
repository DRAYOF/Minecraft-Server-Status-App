// Google Play subscription checks for the tracker.
//
// The app never decides by itself that someone paid: it sends the purchase token here, and the tracker asks
// Google (Play Developer API, purchases.subscriptionsv2.get) with a service account. Setup, once:
//   1. Play Console > Users and permissions: invite a Google Cloud service account with "View financial data".
//   2. Put that service account's JSON key in the GitHub secret PLAY_SERVICE_ACCOUNT (the deploy copies it here).
// Without the secret, subscribing answers "not set up yet" and nothing else changes.

export const PACKAGE = "com.drayof.blockpulse"; // must match applicationId in app/app.gradle.kts
export const PRODUCT = "blockpulse_cloud";       // the subscription's product ID in the Play Console

// Counts as paid up until the end of the paid time. A cancelled subscription keeps working until it runs out.
const GOOD = new Set(["SUBSCRIPTION_STATE_ACTIVE", "SUBSCRIPTION_STATE_IN_GRACE_PERIOD", "SUBSCRIPTION_STATE_CANCELED"]);

const b64url = (bytes) => {
  let s = "";
  for (const b of bytes) s += String.fromCharCode(b);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
};
const b64urlText = (t) => b64url(new TextEncoder().encode(t));

let cached = null; // { token, until } — Google access tokens last an hour

/** A Google OAuth access token for the service account (signed JWT, RS256). */
async function accessToken(sa, now) {
  if (cached && cached.until - 60_000 > now && cached.email === sa.client_email) return cached.token;
  const pem = String(sa.private_key || "").replace(/-----[^-]+-----/g, "").replace(/\s+/g, "");
  const der = Uint8Array.from(atob(pem), (c) => c.charCodeAt(0));
  const key = await crypto.subtle.importKey("pkcs8", der, { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"]);
  const iat = Math.floor(now / 1000);
  const head = b64urlText(JSON.stringify({ alg: "RS256", typ: "JWT" }));
  const claims = b64urlText(JSON.stringify({
    iss: sa.client_email, scope: "https://www.googleapis.com/auth/androidpublisher",
    aud: sa.token_uri || "https://oauth2.googleapis.com/token", iat, exp: iat + 3600,
  }));
  const sig = new Uint8Array(await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, new TextEncoder().encode(`${head}.${claims}`)));
  const res = await fetch(sa.token_uri || "https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "content-type": "application/x-www-form-urlencoded" },
    body: "grant_type=" + encodeURIComponent("urn:ietf:params:oauth:grant-type:jwt-bearer") + "&assertion=" + `${head}.${claims}.${b64url(sig)}`,
  });
  const j = await res.json().catch(() => ({}));
  if (!res.ok || !j.access_token) throw new Error("Google sign-in failed: " + (j.error_description || j.error || res.status));
  cached = { token: j.access_token, until: now + (Number(j.expires_in) || 3600) * 1000, email: sa.client_email };
  return cached.token;
}

/** Reads the service account secret, or null if it isn't set. */
export function serviceAccount(env) {
  try {
    const sa = JSON.parse(env.PLAY_SERVICE_ACCOUNT || "");
    return sa && sa.client_email && sa.private_key ? sa : null;
  } catch { return null; }
}

/**
 * Pure part, testable without Google: turns Google's answer into what the tracker needs.
 * -> { active, until (ms, end of paid time), linked (older token this one replaces, or null), test, account }
 */
export function judge(sub, now) {
  const item = (sub.lineItems || []).find((i) => i.productId === PRODUCT);
  const until = item && item.expiryTime ? Date.parse(item.expiryTime) : 0;
  return {
    active: !!item && GOOD.has(sub.subscriptionState) && until > now,
    until: until || 0,
    state: sub.subscriptionState || "",
    linked: sub.linkedPurchaseToken || null,
    test: !!sub.testPurchase,
    account: (sub.externalAccountIdentifiers && sub.externalAccountIdentifiers.obfuscatedExternalAccountId) || null,
  };
}

/** Asks Google about one purchase token. Throws a plain-English error if Google can't be asked. */
export async function checkPurchase(env, purchaseToken, now = Date.now(), fetchImpl = fetch) {
  const sa = serviceAccount(env);
  if (!sa) throw Object.assign(new Error("Subscriptions aren't set up on the tracker yet."), { status: 503 });
  const token = await accessToken(sa, now);
  const url = `https://androidpublisher.googleapis.com/androidpublisher/v3/applications/${PACKAGE}` +
    `/purchases/subscriptionsv2/tokens/${encodeURIComponent(purchaseToken)}`;
  const res = await fetchImpl(url, { headers: { authorization: `Bearer ${token}` } });
  if (res.status === 404 || res.status === 410 || res.status === 400)
    return { active: false, until: 0, state: "UNKNOWN_TOKEN", linked: null, test: false, account: null };
  if (!res.ok) throw Object.assign(new Error("Couldn't check the subscription with Google. Try again in a minute."), { status: 502 });
  return judge(await res.json(), now);
}
