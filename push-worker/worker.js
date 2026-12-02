// Zero-dependency Cloudflare Worker for Farlight free FCM HTTP v1 push notifications.
// Secrets required in Cloudflare Worker Settings -> Variables & Secrets:
//   FIREBASE_SERVICE_ACCOUNT_JSON = <contents of Firebase Service Account JSON key>

const DEFAULT_DATABASE_ID = "ai-studio-android-home-13cccbea-e696-4c4e-ba84-56b8a8398874";

let cachedAccessToken = "";
let cachedTokenExpiresAt = 0;

function sanitizeHandle(value) {
  return String(value || "").trim().replace(/^@+/, "").toLowerCase();
}

function fcmTopicForUser(username) {
  const clean = sanitizeHandle(username).replace(/[^a-zA-Z0-9_.~%-]/g, "_");
  return `moth_user_${clean || "unknown"}`;
}

function base64UrlEncodeBytes(bytes) {
  let binary = "";
  const arr = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  for (let i = 0; i < arr.length; i++) {
    binary += String.fromCharCode(arr[i]);
  }
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

function base64UrlEncodeString(str) {
  return base64UrlEncodeBytes(new TextEncoder().encode(str));
}

function pemToArrayBuffer(pem) {
  const cleaned = String(pem || "")
    .replace(/-----BEGIN PRIVATE KEY-----/g, "")
    .replace(/-----END PRIVATE KEY-----/g, "")
    .replace(/\s+/g, "");
  const binary = atob(cleaned);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes.buffer;
}

async function getGoogleAccessToken(serviceAccount) {
  const nowSec = Math.floor(Date.now() / 1000);
  if (cachedAccessToken && nowSec < cachedTokenExpiresAt - 120) {
    return cachedAccessToken;
  }

  const header = base64UrlEncodeString(JSON.stringify({ alg: "RS256", typ: "JWT" }));
  const payload = base64UrlEncodeString(
    JSON.stringify({
      iss: serviceAccount.client_email,
      sub: serviceAccount.client_email,
      aud: "https://oauth2.googleapis.com/token",
      scope: "https://www.googleapis.com/auth/firebase.messaging https://www.googleapis.com/auth/datastore",
      iat: nowSec,
      exp: nowSec + 3600,
    })
  );

  const signingInput = `${header}.${payload}`;
  const cryptoKey = await crypto.subtle.importKey(
    "pkcs8",
    pemToArrayBuffer(serviceAccount.private_key),
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const signature = await crypto.subtle.sign(
    "RSASSA-PKCS1-v1_5",
    cryptoKey,
    new TextEncoder().encode(signingInput)
  );
  const jwt = `${signingInput}.${base64UrlEncodeBytes(signature)}`;

  const res = await fetch("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion: jwt,
    }),
  });
  const json = await res.json();
  if (!res.ok || !json.access_token) {
    throw new Error(`OAuth token exchange failed: ${JSON.stringify(json)}`);
  }

  cachedAccessToken = json.access_token;
  cachedTokenExpiresAt = nowSec + Number(json.expires_in || 3600);
  return cachedAccessToken;
}

async function fetchFirestoreDoc(projectId, databaseId, accessToken, collection, docId) {
  if (!docId) return null;
  const encodedDoc = encodeURIComponent(docId);
  const url = `https://firestore.googleapis.com/v1/projects/${encodeURIComponent(projectId)}/databases/${encodeURIComponent(databaseId)}/documents/${encodeURIComponent(collection)}/${encodedDoc}`;
  const res = await fetch(url, {
    headers: { Authorization: `Bearer ${accessToken}` },
  });
  if (res.status === 404) return null;
  if (!res.ok) return null;
  return await res.json();
}

function getStringField(doc, fieldName) {
  const f = doc && doc.fields && doc.fields[fieldName];
  return f && typeof f.stringValue === "string" ? f.stringValue.trim() : "";
}

function toStringDataMap(raw) {
  const out = {};
  for (const [k, v] of Object.entries(raw || {})) {
    if (v !== undefined && v !== null) {
      out[k] = String(v);
    }
  }
  return out;
}

async function sendFcmV1Message(projectId, accessToken, messageBody) {
  const url = `https://fcm.googleapis.com/v1/projects/${encodeURIComponent(projectId)}/messages:send`;
  const res = await fetch(url, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${accessToken}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({ message: messageBody }),
  });
  const text = await res.text();
  let parsed = null;
  try {
    parsed = JSON.parse(text);
  } catch (_) {}
  return { ok: res.ok, status: res.status, body: parsed || text };
}

export default {
  async fetch(request, env) {
    if (request.method === "GET") {
      return Response.json({ ok: true, service: "farlight-push-relay" });
    }
    if (request.method !== "POST") {
      return Response.json({ error: "Method not allowed" }, { status: 405 });
    }

    if (!env.FIREBASE_SERVICE_ACCOUNT_JSON) {
      return Response.json(
        { error: "Missing FIREBASE_SERVICE_ACCOUNT_JSON secret" },
        { status: 500 }
      );
    }

    let serviceAccount;
    try {
      serviceAccount =
        typeof env.FIREBASE_SERVICE_ACCOUNT_JSON === "string"
          ? JSON.parse(env.FIREBASE_SERVICE_ACCOUNT_JSON)
          : env.FIREBASE_SERVICE_ACCOUNT_JSON;
    } catch (e) {
      return Response.json({ error: "Invalid FIREBASE_SERVICE_ACCOUNT_JSON" }, { status: 500 });
    }

    let body;
    try {
      body = await request.json();
    } catch (_) {
      return Response.json({ error: "Invalid JSON body" }, { status: 400 });
    }

    const kind = String(body.kind || body.relayKind || "MESSAGE").trim().toUpperCase();
    const recipient = sanitizeHandle(body.recipient || body.recipientUsername);
    const sender = sanitizeHandle(body.sender || body.senderUsername);
    if (!recipient || recipient === "support" || recipient === sender) {
      return Response.json({ ok: true, skipped: true });
    }

    const projectId = serviceAccount.project_id;
    const databaseId = env.FIRESTORE_DATABASE_ID || DEFAULT_DATABASE_ID;
    const accessToken = await getGoogleAccessToken(serviceAccount);

    // Verify backing Firestore document exists before dispatching push (prevents spoofed pings)
    if (kind === "MESSAGE" || kind === "MISSED_CALL") {
      const docId = String(body.docId || "").trim();
      const relayDoc = await fetchFirestoreDoc(projectId, databaseId, accessToken, "relay_messages", docId);
      if (!relayDoc) {
        return Response.json({ ok: false, error: "Relay document not found" }, { status: 404 });
      }
      if (sanitizeHandle(getStringField(relayDoc, "recipientUsername")) !== recipient) {
        return Response.json({ ok: false, error: "Recipient mismatch" }, { status: 403 });
      }
    } else if (kind === "CALL") {
      const callId = String(body.callId || "").trim();
      const callDoc = await fetchFirestoreDoc(projectId, databaseId, accessToken, "call_sessions", callId);
      if (!callDoc || sanitizeHandle(getStringField(callDoc, "callee")) !== recipient) {
        return Response.json({ ok: false, error: "Call session mismatch" }, { status: 403 });
      }
      if (getStringField(callDoc, "status") !== "RINGING") {
        return Response.json({ ok: true, skipped: true });
      }
    } else if (kind === "WISH" && String(body.status || "ACTIVE").toUpperCase() === "ACTIVE") {
      const pairId = String(body.pairId || "").trim();
      const pairDoc = await fetchFirestoreDoc(projectId, databaseId, accessToken, "wish_pairs", pairId);
      if (!pairDoc || getStringField(pairDoc, "status") !== "ACTIVE") {
        return Response.json({ ok: false, error: "Wish pair not active" }, { status: 403 });
      }
    }

    const userDoc = await fetchFirestoreDoc(projectId, databaseId, accessToken, "users", recipient);
    const token = getStringField(userDoc, "fcmToken");
    const topic = getStringField(userDoc, "fcmTopic") || fcmTopicForUser(recipient);

    const groupId = String(body.groupId || "").trim();
    const openTarget = groupId || sender;
    const chatId = openTarget ? `${recipient}::${openTarget}` : "";

    let ttl = "3600s";
    let collapseKey = `farlight_${recipient}`;
    let dataPayload;

    if (kind === "CALL") {
      ttl = "45s";
      collapseKey = `call_${body.callId || sender}`;
      dataPayload = {
        relayKind: "CALL",
        callId: body.callId || "",
        caller: sender,
        callType: body.callType || "VOICE",
      };
    } else if (kind === "WISH") {
      ttl = "3600s";
      collapseKey = `wish_${body.pairId || recipient}`;
      dataPayload = {
        relayKind: "WISH",
        pairId: body.pairId || "",
        partnerUsername: sender,
        partnerText: body.partnerText || "",
        status: String(body.status || "ACTIVE").toUpperCase(),
      };
    } else {
      ttl = "86400s";
      collapseKey = `relay_${openTarget || recipient}`;
      dataPayload = {
        relayKind: kind,
        docId: body.docId || "",
        senderUsername: sender,
        recipientUsername: recipient,
        groupId,
        chatId,
        callId: body.callId || "",
        callType: body.callType || "",
        body: kind === "MISSED_CALL" ? "missed voice call" : "new encrypted message",
      };
    }

    const android = {
      priority: "HIGH",
      ttl,
      collapse_key: collapseKey,
    };
    const stringData = toStringDataMap(dataPayload);

    if (token) {
      const tokenRes = await sendFcmV1Message(projectId, accessToken, {
        token,
        data: stringData,
        android,
      });
      if (tokenRes.ok) {
        return Response.json({ ok: true, via: "token" });
      }
    }

    if (topic) {
      const topicRes = await sendFcmV1Message(projectId, accessToken, {
        topic,
        data: stringData,
        android,
      });
      if (topicRes.ok) {
        return Response.json({ ok: true, via: "topic" });
      }
      return Response.json({ ok: false, error: topicRes.body }, { status: 502 });
    }

    return Response.json({ ok: false, error: "No FCM token or topic for recipient" }, { status: 404 });
  },
};
